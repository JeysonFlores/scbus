/* Adapt the current codec representation to the sd-bus message cursor.
 * A top-level tuple is an argument list. Nested tuples are D-Bus structs. */
#pragma once
#include <gio/gio.h>
#include <systemd/sd-bus.h>
#include <errno.h>

static int write_children(sd_bus_message *m, GVariant *value, GUnixFDList *fds);

static int write_value(sd_bus_message *m, GVariant *v, GUnixFDList *fds) {
    const char *sig = g_variant_get_type_string(v);
    char type = sig[0];
    switch (type) {
    case 's': case 'g': case 'o':
        return sd_bus_message_append_basic(m, type, g_variant_get_string(v, NULL));
    case 'b': {
        int b = g_variant_get_boolean(v);
        return sd_bus_message_append_basic(m, type, &b);
    }
    case 'h': {
        int i = g_variant_get_handle(v);
        if (!fds || i < 0 || i >= g_unix_fd_list_get_length(fds)) return -EBADF;
        return sd_bus_message_append_basic(m, type, g_unix_fd_list_peek_fds(fds, NULL) + i);
    }
    case 'a': case '(': case '{': case 'v': {
        g_autofree char *inner = NULL;
        if (type == 'v') {
            g_autoptr(GVariant) child = g_variant_get_variant(v);
            inner = g_strdup(g_variant_get_type_string(child));
        } else if (type == 'a') {
            inner = g_strdup(sig + 1);
        } else {
            type = type == '(' ? 'r' : 'e';
            inner = g_strndup(sig + 1, strlen(sig) - 2);
        }
        int r = sd_bus_message_open_container(m, type, inner);
        if (r >= 0) r = write_children(m, v, fds);
        return r < 0 ? r : sd_bus_message_close_container(m);
    }
    default:
        return sd_bus_message_append_basic(m, type, g_variant_get_data(v));
    }
}

static int write_children(sd_bus_message *m, GVariant *value, GUnixFDList *fds) {
    gsize n = g_variant_n_children(value);
    for (gsize i = 0; i < n; i++) {
        g_autoptr(GVariant) child = g_variant_get_child_value(value, i);
        int r = write_value(m, child, fds);
        if (r < 0) return r;
    }
    return 0;
}

/* Returned values float until inserted into the parent builder. */
static GVariant *read_children(sd_bus_message *m, const GVariantType *type, GUnixFDList **fds);

static GVariant *read_value(sd_bus_message *m, char t, const char *contents, GUnixFDList **fds) {
    if (t == 'a' || t == 'r' || t == 'e' || t == 'v') {
        g_autofree char *sig = t == 'a' ? g_strconcat("a", contents, NULL) :
            t == 'r' ? g_strconcat("(", contents, ")", NULL) :
            t == 'e' ? g_strconcat("{", contents, "}", NULL) : g_strdup("v");
        if (sd_bus_message_enter_container(m, t, contents) <= 0) return NULL;
        GVariant *v = read_children(m, G_VARIANT_TYPE(sig), fds);
        if (v && sd_bus_message_exit_container(m) < 0) {
            g_variant_unref(v);
            return NULL;
        }
        return v;
    }
    union {
        const char *s;
        int i;
        guint64 bits;
    } data;
    if (sd_bus_message_read_basic(m, t, &data) <= 0) return NULL;
    switch (t) {
    case 's': return g_variant_new_string(data.s);
    case 'o': return g_variant_new_object_path(data.s);
    case 'g': return g_variant_new_signature(data.s);
    case 'b': return g_variant_new_boolean(data.i);
    case 'h': {
        if (!*fds) *fds = g_unix_fd_list_new();
        int index = g_unix_fd_list_append(*fds, data.i, NULL);
        return index < 0 ? NULL : g_variant_new_handle(index);
    }
    default: {
        char sig[] = {t, 0};
        gsize size = t == 'y' ? 1 : t == 'n' || t == 'q' ? 2 : t == 'i' || t == 'u' ? 4 : 8;
        g_autoptr(GBytes) bytes = g_bytes_new(&data, size);
        return g_variant_new_from_bytes(G_VARIANT_TYPE(sig), bytes, TRUE);
    }
    }
}

static GVariant *read_children(sd_bus_message *m, const GVariantType *type, GUnixFDList **fds) {
    GVariantBuilder builder;
    g_variant_builder_init(&builder, type);
    for (;;) {
        char t;
        const char *contents;
        int r = sd_bus_message_peek_type(m, &t, &contents);
        if (r == 0) return g_variant_builder_end(&builder);
        GVariant *v = r < 0 ? NULL : read_value(m, t, contents, fds);
        if (!v) {
            g_variant_builder_clear(&builder);
            return NULL;
        }
        g_variant_builder_add_value(&builder, v);
    }
}

static GVariant *read_body(sd_bus_message *m, GUnixFDList **incoming) {
    g_autoptr(GUnixFDList) fds = NULL;
    if (sd_bus_message_rewind(m, TRUE) < 0) return NULL;
    GVariant *v = read_children(m, G_VARIANT_TYPE_TUPLE, &fds);
    if (!v) return NULL;
    if (incoming) *incoming = g_steal_pointer(&fds);
    return g_variant_ref_sink(v);
}
