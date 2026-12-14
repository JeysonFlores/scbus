#ifdef SCBUS_SDBUS
#include "sdbus-values.h"
#include <poll.h>
#include <sys/eventfd.h>
#include <unistd.h>

/* Serialize all sd-bus access, including message unref. The worker only
 * holds the mutex while processing messages. Scala callbacks run on the
 * existing dispatch fibers, so a handler can make a nested call. */
typedef struct {
    gatomicrefcount refs;
    sd_bus *bus;
    GMutex lock;
    GCond changed;
    GThread *worker;
    int wake;
    gboolean closed, interrupted;
    GQueue events;
    GHashTable *registrations;
    guint next_id;
} ScBus;

typedef struct {
    ScBus *owner;
    guint id;
    sd_bus_slot *slot, *initial;
    char *path;
    GDBusNodeInfo *node;
    gboolean initialized;
} Registration;

typedef struct {
    ScBus *owner;
    sd_bus_message *call;
    guint subscription;
    gboolean watch;
    GVariant *body;
    GUnixFDList *fds;
} ScEvent;

static void free_registration(gpointer data) {
    Registration *reg = data;
    sd_bus_slot_unref(reg->initial);
    sd_bus_slot_unref(reg->slot);
    g_clear_pointer(&reg->node, g_dbus_node_info_unref);
    g_free(reg->path);
    g_free(reg);
}

static void notify_worker(ScBus *b) {
    while (eventfd_write(b->wake, 1) < 0 && errno == EINTR) {}
}

static gpointer process_bus(gpointer data) {
    ScBus *b = data;
    g_mutex_lock(&b->lock);
    while (!b->closed) {
        int r = sd_bus_process(b->bus, NULL);
        if (r < 0 || !sd_bus_is_open(b->bus)) break;
        if (r > 0) continue;

        int events = sd_bus_get_events(b->bus);
        uint64_t deadline;
        if (events < 0 || sd_bus_get_timeout(b->bus, &deadline) < 0) break;
        int timeout = -1;
        if (deadline != UINT64_MAX) {
            gint64 left = (gint64)deadline - g_get_monotonic_time();
            timeout = CLAMP((left + 999) / 1000, 0, G_MAXINT);
        }
        struct pollfd fds[] = {
            {sd_bus_get_fd(b->bus), events, 0}, {b->wake, POLLIN, 0}
        };
        g_mutex_unlock(&b->lock);
        r = poll(fds, 2, timeout);
        int error = errno;
        g_mutex_lock(&b->lock);
        if (r < 0 && error != EINTR) break;
        if (fds[1].revents & POLLIN) {
            eventfd_t count;
            eventfd_read(b->wake, &count);
        }
    }
    b->closed = TRUE;
    g_cond_broadcast(&b->changed);
    g_mutex_unlock(&b->lock);
    return NULL;
}

void scbus_ref(ScBus *b) { g_atomic_ref_count_inc(&b->refs); }

void scbus_unref(ScBus *b) {
    if (!g_atomic_ref_count_dec(&b->refs)) return;
    g_hash_table_unref(b->registrations);
    sd_bus_unref(b->bus);
    if (b->wake >= 0) close(b->wake);
    g_cond_clear(&b->changed);
    g_mutex_clear(&b->lock);
    g_free(b);
}

static int route_method(sd_bus_message *, void *, sd_bus_error *);

/* Takes ownership of the connection on both success and failure. */
ScBus *scbus_attach(sd_bus *connection, char **message) {
    ScBus *b = g_new0(ScBus, 1);
    g_atomic_ref_count_init(&b->refs);
    g_mutex_init(&b->lock);
    g_cond_init(&b->changed);
    b->registrations = g_hash_table_new_full(NULL, NULL, NULL, free_registration);
    b->wake = eventfd(0, EFD_CLOEXEC | EFD_NONBLOCK);
    b->bus = connection;
    int r = b->wake < 0 ? -errno : 0;
    const char *unique;
    if (r >= 0) r = sd_bus_get_unique_name(b->bus, &unique);
    if (r >= 0) r = sd_bus_add_filter(b->bus, NULL, route_method, b);
    if (r < 0) {
        *message = g_strdup(g_strerror(-r));
        scbus_unref(b);
        return NULL;
    }
    b->worker = g_thread_new("scbus-sd", process_bus, b);
    return b;
}

int scbus_closed(ScBus *b) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    return b->closed;
}

int scbus_supports_fds(ScBus *b) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    return !b->closed && sd_bus_can_send(b->bus, 'h') > 0;
}

void scbus_wake(ScBus *b) {
    g_mutex_lock(&b->lock);
    b->interrupted = TRUE;
    g_cond_broadcast(&b->changed);
    g_mutex_unlock(&b->lock);
}

ScEvent *scbus_poll(ScBus *b) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    while (!b->closed && !b->interrupted && g_queue_is_empty(&b->events))
        g_cond_wait(&b->changed, &b->lock);
    b->interrupted = FALSE;
    return b->closed ? NULL : g_queue_pop_head(&b->events);
}

static void enqueue(ScBus *b, ScEvent *e) {
    scbus_ref(b);
    e->owner = b;
    g_queue_push_tail(&b->events, e);
    g_cond_broadcast(&b->changed);
}

void scbus_event_free(ScEvent *e) {
    ScBus *b = e->owner;
    if (e->call) {
        g_mutex_lock(&b->lock);
        sd_bus_message_unref(e->call);
        g_mutex_unlock(&b->lock);
    }
    g_variant_unref(e->body);
    g_clear_object(&e->fds);
    g_free(e);
    scbus_unref(b);
}

void scbus_close(ScBus *b) {
    g_mutex_lock(&b->lock);
    b->closed = TRUE;
    notify_worker(b);
    g_cond_broadcast(&b->changed);
    g_mutex_unlock(&b->lock);
    g_thread_join(b->worker);
    g_mutex_lock(&b->lock);
    g_hash_table_remove_all(b->registrations);
    sd_bus_close(b->bus);
    g_mutex_unlock(&b->lock);
    while (!g_queue_is_empty(&b->events))
        scbus_event_free(g_queue_pop_head(&b->events));
    scbus_unref(b);
}

guint scbus_event_subscription(ScEvent *e) { return e->subscription; }
int scbus_event_is_watch(ScEvent *e) { return e->watch; }
const char *scbus_event_sender(ScEvent *e) { return sd_bus_message_get_sender(e->call); }
const char *scbus_event_path(ScEvent *e) { return sd_bus_message_get_path(e->call); }
const char *scbus_event_interface(ScEvent *e) { return sd_bus_message_get_interface(e->call); }
const char *scbus_event_member(ScEvent *e) { return sd_bus_message_get_member(e->call); }
GVariant *scbus_event_body(ScEvent *e) { return e->body; }
GUnixFDList *scbus_event_fds(ScEvent *e) { return e->fds ? g_object_ref(e->fds) : NULL; }

typedef struct {
    ScBus *owner;
    sd_bus_message *reply;
} Pending;

static int complete(sd_bus_message *m, void *data, sd_bus_error *error) {
    Pending *p = data;
    p->reply = sd_bus_message_ref(m);
    g_cond_broadcast(&p->owner->changed);
    return 1;
}

GVariant *scbus_call(ScBus *b, const char *destination, const char *path,
        const char *interface, const char *member, GVariant *body, int timeout,
        char **message, char **name, GUnixFDList *outgoing, GUnixFDList **incoming) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    sd_bus_message *m = NULL;
    sd_bus_slot *slot = NULL;
    Pending pending = {.owner = b};
    int r = b->closed ? -ENOTCONN :
        sd_bus_message_new_method_call(b->bus, &m, destination, path, interface, member);
    if (r >= 0) r = write_children(m, body, outgoing);
    if (r >= 0) r = sd_bus_call_async(b->bus, &slot, m, complete, &pending, timeout * 1000ULL);
    sd_bus_message_unref(m);
    if (r >= 0) {
        notify_worker(b);
        while (!pending.reply && !b->closed) g_cond_wait(&b->changed, &b->lock);
        sd_bus_slot_unref(slot);
        if (!pending.reply) r = -ENOTCONN;
    }
    GVariant *result = NULL;
    if (r < 0) {
        *message = g_strdup(g_strerror(-r));
    } else {
        const sd_bus_error *error = sd_bus_message_get_error(pending.reply);
        if (error) {
            *name = g_strdup(error->name);
            *message = g_strdup(error->message);
        } else {
            result = read_body(pending.reply, incoming);
            if (!result) *message = g_strdup("Cannot decode sd-bus reply");
        }
    }
    sd_bus_message_unref(pending.reply);
    return result;
}

static int send_message(ScBus *b, sd_bus_message *m, GVariant *body, GUnixFDList *fds) {
    int r = write_children(m, body, fds);
    if (r >= 0) r = sd_bus_send(b->bus, m, NULL);
    sd_bus_message_unref(m);
    notify_worker(b);
    return r;
}

int scbus_emit(ScBus *b, const char *path, const char *interface,
        const char *member, GVariant *body, GUnixFDList *fds, char **message) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    sd_bus_message *m;
    int r = sd_bus_message_new_signal(b->bus, &m, path, interface, member);
    if (r >= 0) r = send_message(b, m, body, fds);
    if (r < 0) *message = g_strdup(g_strerror(-r));
    return r >= 0;
}

void scbus_error(ScEvent *e, const char *name, const char *message) {
    ScBus *b = e->owner;
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    sd_bus_reply_method_errorf(e->call, name, "%s", message);
    notify_worker(b);
}

void scbus_reply(ScEvent *e, GVariant *body, GUnixFDList *fds) {
    ScBus *b = e->owner;
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    sd_bus_message *m;
    int r = sd_bus_message_new_method_return(e->call, &m);
    if (r >= 0) r = send_message(b, m, body, fds);
    if (r < 0) {
        sd_bus_reply_method_errno(e->call, -r, NULL);
        notify_worker(b);
    }
}

static guint install(ScBus *b, Registration *reg) {
    reg->owner = b;
    reg->id = ++b->next_id;
    g_hash_table_insert(b->registrations, GUINT_TO_POINTER(reg->id), reg);
    notify_worker(b);
    return reg->id;
}

void scbus_unregister(ScBus *b, guint id) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    g_hash_table_remove(b->registrations, GUINT_TO_POINTER(id));
    notify_worker(b);
}

void scbus_unwatch(ScBus *b, guint id) { scbus_unregister(b, id); }
void scbus_unsubscribe(ScBus *b, guint id) { scbus_unregister(b, id); }

guint scbus_register(ScBus *b, const char *path, const char *xml, char **message) {
    g_autoptr(GError) error = NULL;
    GDBusNodeInfo *node = g_dbus_node_info_new_for_xml(xml, &error);
    if (!node) {
        *message = g_strdup(error->message);
        return 0;
    }
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    Registration *reg = g_new0(Registration, 1);
    reg->node = node;
    reg->path = g_strdup(path);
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
    gboolean introspect = sd_bus_message_is_method_call(m,
        "org.freedesktop.DBus.Introspectable", "Introspect") > 0;
    gboolean properties = g_str_equal(iface, "org.freedesktop.DBus.Properties");
    g_autoptr(GString) xml = introspect ? g_string_new("<node>") : NULL;
    GHashTableIter iter;
    gpointer value;
    gboolean found = FALSE;
    g_hash_table_iter_init(&iter, b->registrations);
    while (g_hash_table_iter_next(&iter, NULL, &value)) {
        Registration *reg = value;
        if (!reg->node || !g_str_equal(path, reg->path)) continue;
        GDBusInterfaceInfo *info = reg->node->interfaces[0];
        if (introspect) g_dbus_interface_info_generate_xml(info, 0, xml);
        else if (!properties && !g_str_equal(iface, info->name)) continue;
        found = TRUE;
    }
    if (!found) return 0;
    if (introspect) {
        g_string_append(xml, "</node>");
        return sd_bus_reply_method_return(m, "s", xml->str);
    }
    if (properties) {
        const char *member = sd_bus_message_get_member(m);
        const char *sig = g_str_equal(member, "Get") ? "ss" :
            g_str_equal(member, "Set") ? "ssv" : g_str_equal(member, "GetAll") ? "s" : NULL;
        if (!sig) return 0;
        if (sd_bus_message_has_signature(m, sig) <= 0)
            return sd_bus_reply_method_errorf(m, SD_BUS_ERROR_INVALID_ARGS, "Invalid property arguments");
    }
    ScEvent *e = g_new0(ScEvent, 1);
    e->body = read_body(m, &e->fds);
    if (!e->body) {
        g_free(e);
        return sd_bus_reply_method_errorf(m, SD_BUS_ERROR_INVALID_ARGS, "Invalid arguments");
    }
    e->call = sd_bus_message_ref(m);
    enqueue(b, e);
    return 1;
}

static int signal_received(sd_bus_message *m, void *data, sd_bus_error *error) {
    Registration *reg = data;
    ScEvent *e = g_new0(ScEvent, 1);
    e->subscription = reg->id;
    e->body = read_body(m, &e->fds);
    if (e->body) enqueue(reg->owner, e);
    else g_free(e);
    return 0;
}

guint scbus_subscribe(ScBus *b, const char *sender, const char *path,
        const char *interface, const char *member) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    Registration *reg = g_new0(Registration, 1);
    if (sd_bus_match_signal(b->bus, &reg->slot, sender, path, interface, member,
                            signal_received, reg) < 0) {
        free_registration(reg);
        return 0;
    }
    return install(b, reg);
}

static void owner_event(Registration *reg, const char *owner) {
    ScEvent *e = g_new0(ScEvent, 1);
    e->subscription = reg->id;
    e->watch = TRUE;
    e->body = g_variant_ref_sink(g_variant_new("(s)", owner));
    enqueue(reg->owner, e);
}

static int initial_owner(sd_bus_message *m, void *data, sd_bus_error *error) {
    Registration *reg = data;
    const char *owner = NULL;
    if (!sd_bus_message_is_method_error(m, NULL)) sd_bus_message_read(m, "s", &owner);
    owner_event(reg, owner ? owner : "");
    reg->initialized = TRUE;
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

guint scbus_watch(ScBus *b, const char *name) {
    g_autoptr(GMutexLocker) lock = g_mutex_locker_new(&b->lock);
    Registration *reg = g_new0(Registration, 1);
    g_autofree char *match = g_strdup_printf("type='signal',sender='org.freedesktop.DBus',"
        "path='/org/freedesktop/DBus',interface='org.freedesktop.DBus',"
        "member='NameOwnerChanged',arg0='%s'", name);
    int r = sd_bus_add_match(b->bus, &reg->slot, match, changed_owner, reg);
    if (r >= 0) r = sd_bus_call_method_async(b->bus, &reg->initial, "org.freedesktop.DBus",
        "/org/freedesktop/DBus", "org.freedesktop.DBus", "GetNameOwner",
        initial_owner, reg, "s", name);
    if (r < 0) {
        free_registration(reg);
        return 0;
    }
    return install(b, reg);
}
#endif
