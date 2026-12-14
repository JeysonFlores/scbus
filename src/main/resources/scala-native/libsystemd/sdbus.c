#define _GNU_SOURCE
#include <systemd/sd-bus.h>
#include <errno.h>
#include <fcntl.h>
#include <limits.h>
#include <pthread.h>
#include <stdatomic.h>
#include <stdbool.h>
#include <stdio.h>
#include <stdlib.h>
#include <string.h>
#include <time.h>
#include <poll.h>
#include <sys/eventfd.h>
#include <unistd.h>

/* The worker owns dispatch. The mutex protects connection operations and
 * message reference changes. Each Scala decoder has a private cursor. */
typedef struct ScEvent ScEvent;
typedef struct Registration Registration;
typedef struct {
    atomic_uint refs;
    sd_bus *bus;
    pthread_mutex_t lock;
    pthread_cond_t changed;
    pthread_t worker;
    int wake;
    bool closed, interrupted;
    ScEvent *head, *tail;
    Registration *registrations;
    unsigned next_id;
} ScBus;

struct Registration {
    ScBus *owner;
    unsigned id;
    sd_bus_slot *slot, *initial;
    char *path, *interface, *xml;
    bool initialized;
    Registration *next;
};

typedef struct {
    ScBus *owner;
    sd_bus_message *message;
} ScBody;

struct ScEvent {
    ScBody body;
    unsigned subscription;
    bool watch;
    ScEvent *next;
};

static void free_registration(Registration *reg) {
    sd_bus_slot_unref(reg->initial);
    sd_bus_slot_unref(reg->slot);
    free(reg->path);
    free(reg->interface);
    free(reg->xml);
    free(reg);
}

static void unlock_bus(ScBus **b) { pthread_mutex_unlock(&(*b)->lock); }
#define LOCK_BUS(b) ScBus *guard __attribute__((cleanup(unlock_bus))) = (b); \
                    pthread_mutex_lock(&guard->lock)

int scbus_dup_fd(int fd) { return fcntl(fd, F_DUPFD_CLOEXEC, 0); }

static void notify_worker(ScBus *b) {
    while (eventfd_write(b->wake, 1) < 0 && errno == EINTR) {}
}

static void *process_bus(void *data) {
    ScBus *b = data;
    pthread_mutex_lock(&b->lock);
    while (!b->closed) {
        int r = sd_bus_process(b->bus, NULL);
        if (r < 0 || !sd_bus_is_open(b->bus)) break;
        if (r > 0) continue;

        int events = sd_bus_get_events(b->bus);
        uint64_t deadline;
        if (events < 0 || sd_bus_get_timeout(b->bus, &deadline) < 0) break;
        int timeout = -1;
        if (deadline != UINT64_MAX) {
            struct timespec now;
            clock_gettime(CLOCK_MONOTONIC, &now);
            int64_t left = (int64_t)deadline - (now.tv_sec * 1000000 + now.tv_nsec / 1000);
            timeout = left <= 0 ? 0 : left / 1000 >= INT_MAX ? INT_MAX : (int)((left + 999) / 1000);
        }
        struct pollfd fds[] = {
            {sd_bus_get_fd(b->bus), events, 0}, {b->wake, POLLIN, 0}
        };
        pthread_mutex_unlock(&b->lock);
        r = poll(fds, 2, timeout);
        int error = errno;
        pthread_mutex_lock(&b->lock);
        if (r < 0 && error != EINTR) break;
        if (fds[1].revents & POLLIN) {
            eventfd_t count;
            eventfd_read(b->wake, &count);
        }
    }
    b->closed = true;
    pthread_cond_broadcast(&b->changed);
    pthread_mutex_unlock(&b->lock);
    return NULL;
}

void scbus_ref(ScBus *b) { atomic_fetch_add(&b->refs, 1); }

void scbus_unref(ScBus *b) {
    if (atomic_fetch_sub(&b->refs, 1) != 1) return;
    sd_bus_unref(b->bus);
    if (b->wake >= 0) close(b->wake);
    pthread_cond_destroy(&b->changed);
    pthread_mutex_destroy(&b->lock);
    free(b);
}

static int route_method(sd_bus_message *, void *, sd_bus_error *);

/* Takes ownership of the connection on both success and failure. */
ScBus *scbus_attach(sd_bus *connection, char **message) {
    ScBus *b = calloc(1, sizeof(*b));
    if (!b) {
        sd_bus_unref(connection);
        *message = strdup("Cannot allocate connection");
        return NULL;
    }
    atomic_init(&b->refs, 1);
    pthread_mutex_init(&b->lock, NULL);
    pthread_cond_init(&b->changed, NULL);
    b->wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    b->bus = connection;
    int r = b->wake < 0 ? -errno : 0;
    const char *unique;
    if (r >= 0) r = sd_bus_get_unique_name(b->bus, &unique);
    if (r >= 0) r = sd_bus_add_filter(b->bus, NULL, route_method, b);
    if (r >= 0) r = -pthread_create(&b->worker, NULL, process_bus, b);
    if (r < 0) {
        *message = strdup(strerror(-r));
        scbus_unref(b);
        return NULL;
    }
    return b;
}

int scbus_closed(ScBus *b) {
    LOCK_BUS(b);
    return b->closed;
}

int scbus_supports_fds(ScBus *b) {
    LOCK_BUS(b);
    return !b->closed && sd_bus_can_send(b->bus, 'h') > 0;
}

void scbus_wake(ScBus *b) {
    pthread_mutex_lock(&b->lock);
    b->interrupted = true;
    pthread_cond_broadcast(&b->changed);
    pthread_mutex_unlock(&b->lock);
}

static ScEvent *dequeue(ScBus *b) {
    ScEvent *e = b->head;
    if (e && !(b->head = e->next)) b->tail = NULL;
    return e;
}

ScEvent *scbus_poll(ScBus *b) {
    LOCK_BUS(b);
    while (!b->closed && !b->interrupted && !b->head)
        pthread_cond_wait(&b->changed, &b->lock);
    b->interrupted = false;
    return b->closed ? NULL : dequeue(b);
}

static int enqueue(ScBus *b, sd_bus_message *m, unsigned id, bool watch) {
    ScEvent *e = calloc(1, sizeof(*e));
    if (!e) return -ENOMEM;
    scbus_ref(b);
    e->body = (ScBody){b, sd_bus_message_ref(m)};
    e->subscription = id;
    e->watch = watch;
    if (b->tail) b->tail->next = e;
    else b->head = e;
    b->tail = e;
    pthread_cond_broadcast(&b->changed);
    return 1;
}

static void release_body(ScBody *body) {
    ScBus *b = body->owner;
    pthread_mutex_lock(&b->lock);
    sd_bus_message_unref(body->message);
    pthread_mutex_unlock(&b->lock);
    scbus_unref(b);
}

void scbus_body_free(ScBody *body) {
    release_body(body);
    free(body);
}

void scbus_event_free(ScEvent *e) {
    release_body(&e->body);
    free(e);
}

void scbus_close(ScBus *b) {
    pthread_mutex_lock(&b->lock);
    b->closed = true;
    notify_worker(b);
    pthread_cond_broadcast(&b->changed);
    pthread_mutex_unlock(&b->lock);
    pthread_join(b->worker, NULL);
    pthread_mutex_lock(&b->lock);
    while (b->registrations) {
        Registration *reg = b->registrations;
        b->registrations = reg->next;
        free_registration(reg);
    }
    sd_bus_close(b->bus);
    pthread_mutex_unlock(&b->lock);
    while (b->head) scbus_event_free(dequeue(b));
    scbus_unref(b);
}

unsigned scbus_event_subscription(ScEvent *e) { return e->subscription; }
int scbus_event_is_watch(ScEvent *e) { return e->watch; }
const char *scbus_event_sender(ScEvent *e) { return sd_bus_message_get_sender(e->body.message); }
const char *scbus_event_path(ScEvent *e) { return sd_bus_message_get_path(e->body.message); }
const char *scbus_event_interface(ScEvent *e) { return sd_bus_message_get_interface(e->body.message); }
const char *scbus_event_member(ScEvent *e) { return sd_bus_message_get_member(e->body.message); }
ScBody *scbus_event_body(ScEvent *e) { return &e->body; }
sd_bus_message *scbus_cursor(ScBody *body) { return body->message; }
/* sd-bus owns received descriptors. A non-null marker requests a Scala
 * cleanup scope for signal callbacks that may borrow descriptors. */
void *scbus_event_fds(ScEvent *e) {
    const char *sig = sd_bus_message_get_signature(e->body.message, true);
    return sig && strpbrk(sig, "hv") ? e : NULL;
}

static ScBody *wrap(ScBus *b, sd_bus_message *m) {
    ScBody *body = malloc(sizeof(*body));
    if (!body) {
        sd_bus_message_unref(m);
        return NULL;
    }
    scbus_ref(b);
    *body = (ScBody){b, m};
    return body;
}

ScBody *scbus_new_message(ScBus *b, const char *destination, const char *path,
        const char *interface, const char *member) {
    LOCK_BUS(b);
    sd_bus_message *m;
    int r = destination ?
        sd_bus_message_new_method_call(b->bus, &m, destination, path, interface, member) :
        sd_bus_message_new_signal(b->bus, &m, path, interface, member);
    return r < 0 ? NULL : wrap(b, m);
}

ScBody *scbus_new_reply(ScEvent *e) {
    ScBus *b = e->body.owner;
    LOCK_BUS(b);
    sd_bus_message *m;
    return sd_bus_message_new_method_return(e->body.message, &m) < 0 ? NULL : wrap(b, m);
}

typedef struct {
    ScBus *owner;
    sd_bus_message *reply;
} Pending;

static int complete(sd_bus_message *m, void *data, sd_bus_error *error) {
    Pending *p = data;
    p->reply = sd_bus_message_ref(m);
    pthread_cond_broadcast(&p->owner->changed);
    return 1;
}

ScBody *scbus_call(ScBus *b, const char *destination, const char *path,
        const char *interface, const char *member, ScBody *body, int timeout,
        char **message, char **name, void *outgoing, void **incoming) {
    LOCK_BUS(b);
    sd_bus_slot *slot = NULL;
    Pending pending = {.owner = b};
    int r = b->closed ? -ENOTCONN :
        sd_bus_call_async(b->bus, &slot, body->message, complete, &pending, timeout * 1000ULL);
    if (r >= 0) {
        notify_worker(b);
        while (!pending.reply && !b->closed) pthread_cond_wait(&b->changed, &b->lock);
        sd_bus_slot_unref(slot);
        if (!pending.reply) r = -ENOTCONN;
    }
    ScBody *result = NULL;
    if (r < 0) {
        *message = strdup(strerror(-r));
    } else {
        const sd_bus_error *error = sd_bus_message_get_error(pending.reply);
        if (error) {
            *name = strdup(error->name);
            *message = strdup(error->message);
        } else {
            result = wrap(b, pending.reply);
            pending.reply = NULL;
            if (!result) *message = strdup("Cannot decode sd-bus reply");
        }
    }
    sd_bus_message_unref(pending.reply);
    return result;
}

int scbus_emit(ScBus *b, const char *path, const char *interface,
        const char *member, ScBody *body, void *fds, char **message) {
    LOCK_BUS(b);
    int r = sd_bus_send(b->bus, body->message, NULL);
    notify_worker(b);
    if (r < 0) *message = strdup(strerror(-r));
    return r >= 0;
}

void scbus_error(ScEvent *e, const char *name, const char *message) {
    ScBus *b = e->body.owner;
    LOCK_BUS(b);
    sd_bus_reply_method_errorf(e->body.message, name, "%s", message);
    notify_worker(b);
}

void scbus_reply(ScEvent *e, ScBody *body, void *fds) {
    ScBus *b = e->body.owner;
    LOCK_BUS(b);
    int r = sd_bus_send(b->bus, body->message, NULL);
    notify_worker(b);
    if (r < 0) {
        sd_bus_reply_method_errno(e->body.message, -r, NULL);
        notify_worker(b);
    }
}

static unsigned install(ScBus *b, Registration *reg) {
    reg->owner = b;
    reg->id = ++b->next_id;
    reg->next = b->registrations;
    b->registrations = reg;
    notify_worker(b);
    return reg->id;
}

void scbus_unregister(ScBus *b, unsigned id) {
    LOCK_BUS(b);
    Registration **link = &b->registrations;
    while (*link && (*link)->id != id) link = &(*link)->next;
    if (*link) {
        Registration *reg = *link;
        *link = reg->next;
        free_registration(reg);
    }
    notify_worker(b);
}

void scbus_unwatch(ScBus *b, unsigned id) { scbus_unregister(b, id); }
void scbus_unsubscribe(ScBus *b, unsigned id) { scbus_unregister(b, id); }

unsigned scbus_register(ScBus *b, const char *path, const char *xml, char **message) {
    /* The shared contract emits one validated interface per node. */
    const char *prefix = "<node><interface name=\"";
    size_t len = strlen(xml);
    const char *start = xml + strlen(prefix);
    const char *end = strncmp(xml, prefix, strlen(prefix)) ? NULL : strchr(start, '"');
    if (!end || len < 13 || strcmp(xml + len - 7, "</node>")) {
        *message = strdup("Invalid interface XML");
        return 0;
    }
    Registration *reg = calloc(1, sizeof(*reg));
    if (reg) {
        reg->path = strdup(path);
        reg->interface = strndup(start, end - start);
        reg->xml = strndup(xml + 6, len - 13);
    }
    if (!reg || !reg->path || !reg->interface || !reg->xml) {
        if (reg) free_registration(reg);
        *message = strdup("Cannot allocate interface");
        return 0;
    }
    LOCK_BUS(b);
    return install(b, reg);
}

/* Keep the derived XML as the source of truth. Properties are asynchronous
 * Scala handlers too, so route them through the same queue as methods. */
static int route_method(sd_bus_message *m, void *data, sd_bus_error *error) {
    ScBus *b = data;
    uint8_t type;
    if (sd_bus_message_get_type(m, &type) < 0 || type != SD_BUS_MESSAGE_METHOD_CALL) return 0;
    const char *path = sd_bus_message_get_path(m);
    const char *iface = sd_bus_message_get_interface(m);
    if (!iface) return 0;
    bool introspect = sd_bus_message_is_method_call(m,
        "org.freedesktop.DBus.Introspectable", "Introspect") > 0;
    bool properties = !strcmp(iface, "org.freedesktop.DBus.Properties");
    size_t length = 14;
    bool found = false;
    for (Registration *reg = b->registrations; reg; reg = reg->next) {
        if (!reg->path || strcmp(reg->path, path)) continue;
        if (!introspect && !properties && strcmp(iface, reg->interface)) continue;
        length += strlen(reg->xml);
        found = true;
    }
    if (!found) return 0;
    if (introspect) {
        char *xml = malloc(length);
        if (!xml) return -ENOMEM;
        char *pos = stpcpy(xml, "<node>");
        for (Registration *reg = b->registrations; reg; reg = reg->next)
            if (reg->path && !strcmp(reg->path, path)) pos = stpcpy(pos, reg->xml);
        strcpy(pos, "</node>");
        int r = sd_bus_reply_method_return(m, "s", xml);
        free(xml);
        return r;
    }
    if (properties) {
        const char *member = sd_bus_message_get_member(m);
        const char *sig = !strcmp(member, "Get") ? "ss" :
            !strcmp(member, "Set") ? "ssv" : !strcmp(member, "GetAll") ? "s" : NULL;
        if (!sig) return 0;
        if (sd_bus_message_has_signature(m, sig) <= 0)
            return sd_bus_reply_method_errorf(m, SD_BUS_ERROR_INVALID_ARGS, "Invalid property arguments");
    }
    return enqueue(b, m, 0, false);
}

/* Several matches can share an incoming signal. Give each subscriber
 * an independent cursor before returning control to sd_bus_process. */
static int signal_received(sd_bus_message *m, void *data, sd_bus_error *error) {
    Registration *reg = data;
    sd_bus_message *copy = NULL;
    int r = sd_bus_message_new_signal(reg->owner->bus, &copy, "/", "scbus.Internal", "Signal");
    if (r >= 0) r = sd_bus_message_rewind(m, true);
    if (r >= 0) r = sd_bus_message_copy(copy, m, true);
    if (r >= 0) r = sd_bus_message_seal(copy, 1, 0);
    if (r >= 0) enqueue(reg->owner, copy, reg->id, false);
    sd_bus_message_unref(copy);
    return 0;
}

unsigned scbus_subscribe(ScBus *b, const char *sender, const char *path,
        const char *interface, const char *member) {
    LOCK_BUS(b);
    Registration *reg = calloc(1, sizeof(*reg));
    if (!reg) return 0;
    if (sd_bus_match_signal(b->bus, &reg->slot, sender, path, interface, member,
                            signal_received, reg) < 0) {
        free_registration(reg);
        return 0;
    }
    return install(b, reg);
}

static void owner_event(Registration *reg, const char *owner) {
    sd_bus_message *m = NULL;
    int r = sd_bus_message_new_signal(reg->owner->bus, &m, "/", "scbus.Internal", "Owner");
    if (r >= 0) r = sd_bus_message_append(m, "s", owner);
    if (r >= 0) r = sd_bus_message_seal(m, 1, 0);
    if (r >= 0) enqueue(reg->owner, m, reg->id, true);
    sd_bus_message_unref(m);
}

static int initial_owner(sd_bus_message *m, void *data, sd_bus_error *error) {
    Registration *reg = data;
    const char *owner = NULL;
    if (!sd_bus_message_is_method_error(m, NULL)) sd_bus_message_read(m, "s", &owner);
    owner_event(reg, owner ? owner : "");
    reg->initialized = true;
    return 1;
}

static int changed_owner(sd_bus_message *m, void *data, sd_bus_error *error) {
    Registration *reg = data;
    const char *name, *old, *owner;
    /* The daemon's GetNameOwner reply covers changes before that reply. */
    if (reg->initialized && sd_bus_message_read(m, "sss", &name, &old, &owner) > 0) {
        if (*old) owner_event(reg, "");
        if (*owner) owner_event(reg, owner);
    }
    return 0;
}

unsigned scbus_watch(ScBus *b, const char *name) {
    LOCK_BUS(b);
    Registration *reg = calloc(1, sizeof(*reg));
    if (!reg) return 0;
    char *match;
    if (asprintf(&match, "type='signal',sender='org.freedesktop.DBus',"
        "path='/org/freedesktop/DBus',interface='org.freedesktop.DBus',"
        "member='NameOwnerChanged',arg0='%s'", name) < 0) {
        free(reg);
        return 0;
    }
    int r = sd_bus_add_match(b->bus, &reg->slot, match, changed_owner, reg);
    free(match);
    if (r >= 0) r = sd_bus_call_method_async(b->bus, &reg->initial, "org.freedesktop.DBus",
        "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetNameOwner",
        initial_owner, reg, "s", name);
    if (r < 0) {
        free_registration(reg);
        return 0;
    }
    return install(b, reg);
}
