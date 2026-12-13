#include <gio/gio.h>
#include <fcntl.h>

typedef struct {
    gatomicrefcount refs;
    GMainContext *context;
    GDBusConnection *bus;
    GQueue events;
    GMutex poll_entry;
    GMutex context_lock;
    gboolean stopped;
} ScBus;

/*
 * Keep new polls out until the current iteration has woken and yielded the
 * context. Callers release context_lock after using the context.
 */
static void lock_context(ScBus *bus) {
    g_mutex_lock(&bus->poll_entry);
    g_main_context_wakeup(bus->context);
    g_mutex_lock(&bus->context_lock);
    g_mutex_unlock(&bus->poll_entry);
}

typedef struct {
    guint subscription;
    gboolean name_watch;
    char *sender;
    char *path;
    char *interface;
    char *member;
    GVariant *body;
    GDBusMethodInvocation *invocation;
} ScEvent;

typedef struct {
    ScBus *owner;
    guint id;
} ScSubscription;

void scbus_event_free(ScEvent *event) {
    g_free(event->sender);
    g_free(event->path);
    g_free(event->interface);
    g_free(event->member);
    g_clear_pointer(&event->body, g_variant_unref);
    g_clear_object(&event->invocation);
    g_free(event);
}

static void report(GError *error, char **message, char **name) {
    if (!error) return;
    if (message) *message = g_strdup(error->message);
    if (name) *name = g_dbus_error_get_remote_error(error);
    g_error_free(error);
}

ScBus *scbus_open(int system, char **message) {
    GError *error = NULL;
    char *address = g_dbus_address_get_for_bus_sync(
        system ? G_BUS_TYPE_SYSTEM : G_BUS_TYPE_SESSION, NULL, &error);
    if (!address) {
        report(error, message, NULL);
        return NULL;
    }
    /* Deliver the closed signal on the same context as the poller, even
     * when an idle connection has no subscriptions or exported objects. */
    GMainContext *context = g_main_context_new();
    g_main_context_push_thread_default(context);
    GDBusConnection *connection = g_dbus_connection_new_for_address_sync(
        address, G_DBUS_CONNECTION_FLAGS_AUTHENTICATION_CLIENT |
                 G_DBUS_CONNECTION_FLAGS_MESSAGE_BUS_CONNECTION,
        NULL, NULL, &error);
    g_main_context_pop_thread_default(context);
    g_free(address);
    if (!connection) {
        g_main_context_unref(context);
        report(error, message, NULL);
        return NULL;
    }
    g_dbus_connection_set_exit_on_close(connection, FALSE);
    ScBus *bus = g_new0(ScBus, 1);
    g_atomic_ref_count_init(&bus->refs);
    bus->context = context;
    bus->bus = connection;
    g_mutex_init(&bus->poll_entry);
    g_mutex_init(&bus->context_lock);
    return bus;
}

int scbus_closed(ScBus *bus) {
    return g_dbus_connection_is_closed(bus->bus);
}

void scbus_ref(ScBus *bus) { g_atomic_ref_count_inc(&bus->refs); }

void scbus_unref(ScBus *bus) {
    if (!g_atomic_ref_count_dec(&bus->refs)) return;
    while (!g_queue_is_empty(&bus->events))
        scbus_event_free(g_queue_pop_head(&bus->events));
    g_object_unref(bus->bus);
    g_main_context_unref(bus->context);
    g_mutex_clear(&bus->context_lock);
    g_mutex_clear(&bus->poll_entry);
    g_free(bus);
}

void scbus_wake(ScBus *bus) {
    g_main_context_wakeup(bus->context);
}

void scbus_close(ScBus *bus) {
    lock_context(bus);
    bus->stopped = TRUE;
    g_mutex_unlock(&bus->context_lock);
    if (!scbus_closed(bus))
        g_dbus_connection_close_sync(bus->bus, NULL, NULL);
    /* Release queued close notifications and watch destroy callbacks before
     * dropping the private context. No new polls enter a stopped bus. */
    while (g_main_context_iteration(bus->context, FALSE)) {}
    scbus_unref(bus);
}

static void method_called(GDBusConnection *connection, const char *sender,
        const char *path, const char *interface, const char *method,
        GVariant *body, GDBusMethodInvocation *invocation, gpointer data) {
    ScBus *bus = data;
    ScEvent *event = g_new0(ScEvent, 1);
    event->sender = g_strdup(sender);
    event->path = g_strdup(path);
    event->interface = g_strdup(interface);
    event->member = g_strdup(method);
    event->body = g_variant_ref(body);
    /* The invocation belongs to the event until a reply consumes it. */
    event->invocation = invocation;
    g_queue_push_tail(&bus->events, event);
}

static const GDBusInterfaceVTable vtable = { .method_call = method_called };

guint scbus_register(ScBus *bus, const char *path, const char *xml, char **message) {
    GError *error = NULL;
    GDBusNodeInfo *node = g_dbus_node_info_new_for_xml(xml, &error);
    if (!node) {
        report(error, message, NULL);
        return 0;
    }
    /* GDBus captures the thread-default context for the registered callback. */
    lock_context(bus);
    g_main_context_push_thread_default(bus->context);
    guint id = g_dbus_connection_register_object(bus->bus, path, node->interfaces[0],
        &vtable, bus, NULL, &error);
    g_main_context_pop_thread_default(bus->context);
    g_mutex_unlock(&bus->context_lock);
    g_dbus_node_info_unref(node);
    report(error, message, NULL);
    return id;
}

void scbus_unregister(ScBus *bus, guint id) {
    g_dbus_connection_unregister_object(bus->bus, id);
}

static void signal_received(GDBusConnection *connection, const char *sender,
        const char *path, const char *interface, const char *member,
        GVariant *body, gpointer data) {
    ScSubscription *subscription = data;
    ScEvent *event = g_new0(ScEvent, 1);
    event->subscription = subscription->id;
    event->body = g_variant_ref(body);
    g_queue_push_tail(&subscription->owner->events, event);
}

guint scbus_subscribe(ScBus *bus, const char *sender, const char *path,
        const char *interface, const char *member) {
    ScSubscription *subscription = g_new0(ScSubscription, 1);
    subscription->owner = bus;
    lock_context(bus);
    g_main_context_push_thread_default(bus->context);
    subscription->id = g_dbus_connection_signal_subscribe(bus->bus, sender,
        interface, member, path, NULL, G_DBUS_SIGNAL_FLAGS_NONE,
        signal_received, subscription, g_free);
    g_main_context_pop_thread_default(bus->context);
    g_mutex_unlock(&bus->context_lock);
    return subscription->id;
}

void scbus_unsubscribe(ScBus *bus, guint id) {
    g_dbus_connection_signal_unsubscribe(bus->bus, id);
}

/* GLib orders the initial result and changes on the thread-default context.
 * Watch IDs and signal subscription IDs have independent namespaces. */
static void owner_event(ScSubscription *watch, const char *owner) {
    ScEvent *event = g_new0(ScEvent, 1);
    event->name_watch = TRUE;
    event->subscription = watch->id;
    event->body = g_variant_ref_sink(g_variant_new("(s)", owner));
    g_queue_push_tail(&watch->owner->events, event);
}

static void appeared(GDBusConnection *bus, const char *name,
                     const char *owner, gpointer data) {
    owner_event(data, owner);
}

static void vanished(GDBusConnection *bus, const char *name, gpointer data) {
    owner_event(data, "");
}

guint scbus_watch(ScBus *bus, const char *name) {
    ScSubscription *watch = g_new0(ScSubscription, 1);
    watch->owner = bus;
    lock_context(bus);
    g_main_context_push_thread_default(bus->context);
    guint id = g_bus_watch_name_on_connection(bus->bus, name,
        G_BUS_NAME_WATCHER_FLAGS_NONE, appeared, vanished, watch, g_free);
    watch->id = id;
    g_main_context_pop_thread_default(bus->context);
    g_mutex_unlock(&bus->context_lock);
    return id;
}

int scbus_event_is_watch(ScEvent *event) { return event->name_watch; }

/* An explicit wakeup can return NULL even while the bus is open. */
ScEvent *scbus_poll(ScBus *bus) {
    g_mutex_lock(&bus->poll_entry);
    g_mutex_lock(&bus->context_lock);
    g_mutex_unlock(&bus->poll_entry);
    ScEvent *event = NULL;
    if (!bus->stopped) {
        if (g_queue_is_empty(&bus->events) && !scbus_closed(bus))
            g_main_context_iteration(bus->context, TRUE);
        event = g_queue_pop_head(&bus->events);
    }
    g_mutex_unlock(&bus->context_lock);
    return event;
}

guint scbus_event_subscription(ScEvent *event) { return event->subscription; }
const char *scbus_event_sender(ScEvent *event) { return event->sender; }
const char *scbus_event_path(ScEvent *event) { return event->path; }
const char *scbus_event_interface(ScEvent *event) { return event->interface; }
const char *scbus_event_member(ScEvent *event) { return event->member; }
GVariant *scbus_event_body(ScEvent *event) { return event->body; }

int scbus_dup_fd(int fd) { return fcntl(fd, F_DUPFD_CLOEXEC, 0); }

int scbus_supports_fds(ScBus *bus) {
    return (g_dbus_connection_get_capabilities(bus->bus) &
            G_DBUS_CAPABILITY_FLAGS_UNIX_FD_PASSING) != 0;
}

GUnixFDList *scbus_event_fds(ScEvent *event) {
    GDBusMessage *message = g_dbus_method_invocation_get_message(event->invocation);
    GUnixFDList *fds = g_dbus_message_get_unix_fd_list(message);
    return fds ? g_object_ref(fds) : NULL;
}

void scbus_reply(ScEvent *event, GVariant *body, GUnixFDList *fds) {
    g_dbus_method_invocation_return_value_with_unix_fd_list(
        g_steal_pointer(&event->invocation), body, fds);
}

void scbus_error(ScEvent *event, const char *name, const char *message) {
    g_dbus_method_invocation_return_dbus_error(
        g_steal_pointer(&event->invocation), name, message);
}

GVariant *scbus_call(ScBus *bus, const char *destination, const char *path,
        const char *interface, const char *member, GVariant *body, int timeout,
        char **message, char **name, GUnixFDList *outgoing, GUnixFDList **incoming) {
    GError *error = NULL;
    GVariant *reply = g_dbus_connection_call_with_unix_fd_list_sync(
        bus->bus, destination, path, interface, member, body, NULL,
        G_DBUS_CALL_FLAGS_NONE, timeout, outgoing, incoming, NULL, &error);
    report(error, message, name);
    return reply;
}

int scbus_emit(ScBus *bus, const char *path, const char *interface,
        const char *member, GVariant *body, char **message) {
    GError *error = NULL;
    gboolean sent = g_dbus_connection_emit_signal(bus->bus, NULL,
        path, interface, member, body, &error);
    report(error, message, NULL);
    return sent;
}

GVariant *scbus_parse(const char *signature, const char *value, char **message) {
    GError *error = NULL;
    GVariantType *type = g_variant_type_new(signature);
    GVariant *variant = g_variant_parse(type, value, NULL, NULL, &error);
    g_variant_type_free(type);
    report(error, message, NULL);
    return variant;
}

/* GBytes copies the Scala buffer so the returned variant can outlive it. */
GVariant *scbus_restore(const char *signature, const guint8 *data, gsize size) {
    GBytes *bytes = g_bytes_new(data, size);
    GVariant *value = g_variant_new_from_bytes(G_VARIANT_TYPE(signature), bytes, FALSE);
    g_bytes_unref(bytes);
    return value;
}

GVariantBuilder *scbus_dict_new(void) {
    return g_variant_builder_new(G_VARIANT_TYPE_VARDICT);
}

void scbus_dict_add(GVariantBuilder *builder, const char *key, GVariant *value) {
    g_variant_builder_add(builder, "{sv}", key, value);
}
