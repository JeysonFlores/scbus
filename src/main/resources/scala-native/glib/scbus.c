#include <string.h>
#include <gio/gio.h>
#include <fcntl.h>

int scbus_dup_fd(int fd) { return fcntl(fd, F_DUPFD_CLOEXEC, 0); }

static void report(GError *error, char **message, char **name) {
    if (!error) return;
    if (message) *message = g_strdup(error->message);
    if (name) *name = g_dbus_error_get_remote_error(error);
    g_error_free(error);
}

#ifndef SCBUS_SDBUS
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
    GUnixFDList *signal_fds;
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
    g_clear_object(&event->signal_fds);
    g_clear_object(&event->invocation);
    g_free(event);
}

/* GDBus matches signals by sender, path, interface and member, but passes
 * only the body to subscribed callbacks. Associate the ancillary list with
 * that specific body for the lifetime of the incoming signal message. The
 * filter runs on a worker thread, callbacks run on the connection context. */
G_LOCK_DEFINE_STATIC(signal_lists);
static GHashTable *signal_lists;

static void forget_signal(gpointer body) {
    G_LOCK(signal_lists);
    g_hash_table_remove(signal_lists, body);
    if (!g_hash_table_size(signal_lists))
        g_clear_pointer(&signal_lists, g_hash_table_unref);
    G_UNLOCK(signal_lists);
}

static GDBusMessage *capture_signal(GDBusConnection *connection,
        GDBusMessage *message, gboolean incoming, gpointer data) {
    if (!incoming || g_dbus_message_get_message_type(message) != G_DBUS_MESSAGE_TYPE_SIGNAL)
        return message;
    GUnixFDList *fds = g_dbus_message_get_unix_fd_list(message);
    GVariant *body = g_dbus_message_get_body(message);
    if (body && fds && g_unix_fd_list_get_length(fds)) {
        G_LOCK(signal_lists);
        if (!signal_lists)
            signal_lists = g_hash_table_new_full(NULL, NULL, (GDestroyNotify)g_variant_unref, g_object_unref);
        g_hash_table_insert(signal_lists, g_variant_ref(body), g_object_ref(fds));
        G_UNLOCK(signal_lists);
        g_object_set_data_full(G_OBJECT(message), "scbus-signal-body", body, forget_signal);
    }
    return message;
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
    g_dbus_connection_add_filter(connection, capture_signal, NULL, NULL);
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
    G_LOCK(signal_lists);
    if (signal_lists) {
        GUnixFDList *fds = g_hash_table_lookup(signal_lists, body);
        if (fds) event->signal_fds = g_object_ref(fds);
    }
    G_UNLOCK(signal_lists);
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

int scbus_supports_fds(ScBus *bus) {
    return (g_dbus_connection_get_capabilities(bus->bus) &
            G_DBUS_CAPABILITY_FLAGS_UNIX_FD_PASSING) != 0;
}

GUnixFDList *scbus_event_fds(ScEvent *event) {
    if (event->subscription)
        return event->signal_fds ? g_object_ref(event->signal_fds) : NULL;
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
        const char *member, GVariant *body, GUnixFDList *fds, char **message) {
    GError *error = NULL;
    GDBusMessage *signal = g_dbus_message_new_signal(path, interface, member);
    g_dbus_message_set_body(signal, body);
    if (fds) g_dbus_message_set_unix_fd_list(signal, fds);
    gboolean sent = g_dbus_connection_send_message(bus->bus, signal,
        G_DBUS_SEND_MESSAGE_FLAGS_NONE, NULL, &error);
    g_object_unref(signal);
    report(error, message, NULL);
    return sent;
}

void scbus_unwatch(ScBus *bus, guint id) { g_bus_unwatch_name(id); }
#endif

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

/* A handle is an index into one message's FD list. Rebuild only branches
 * that could contain handles, including handles hidden inside variants.
 * Repeated references to an index share one entry in the destination. */
static GVariant *remap_handles(GVariant *value, GUnixFDList *source,
        GUnixFDList *target, GHashTable *indices) {
    if (g_variant_is_of_type(value, G_VARIANT_TYPE_HANDLE)) {
        gint index = g_variant_get_handle(value);
        if (!source || index < 0 || index >= g_unix_fd_list_get_length(source))
            return NULL;
        gpointer key = GINT_TO_POINTER(index);
        gpointer mapped = g_hash_table_lookup(indices, key);
        if (!mapped) {
            const gint *fds = g_unix_fd_list_peek_fds(source, NULL);
            gint dest = g_unix_fd_list_append(target, fds[index], NULL);
            if (dest < 0) return NULL;
            mapped = GINT_TO_POINTER(dest + 1);
            g_hash_table_insert(indices, key, mapped);
        }
        return g_variant_ref_sink(g_variant_new_handle(GPOINTER_TO_INT(mapped) - 1));
    }
    if (!strpbrk(g_variant_get_type_string(value), "hv"))
        return g_variant_ref(value);
    GVariantBuilder builder;
    g_variant_builder_init(&builder, g_variant_get_type(value));
    gsize size = g_variant_n_children(value);
    for (gsize i = 0; i < size; i++) {
        GVariant *child = g_variant_get_child_value(value, i);
        GVariant *copy = remap_handles(child, source, target, indices);
        g_variant_unref(child);
        if (!copy) {
            g_variant_builder_clear(&builder);
            return NULL;
        }
        g_variant_builder_add_value(&builder, copy);
        g_variant_unref(copy);
    }
    return g_variant_ref_sink(g_variant_builder_end(&builder));
}

GVariant *scbus_remap_handles(GVariant *value, GUnixFDList *source, GUnixFDList *target) {
    GHashTable *indices = g_hash_table_new(NULL, NULL);
    GVariant *result = remap_handles(value, source, target, indices);
    g_hash_table_unref(indices);
    return result;
}
