// libahl_dbusbridge (desktop bridge, AHL draft 7.1 §3, §5): the desktop's D-Bus for the device-ART broker, which cannot load
// GIO (glibc). ahl_desktop_bridge (aosp/vendor/ahl/desktop, a host program) loads this library and passes each operation of
// ahl.Dbus that the broker sends over RPC binder to ahl_bridge_op; signals, name changes and calls to exported objects go back
// through the emit function. The operations and the value conversion are those of dbus_jni.c (the host-ART broker's), with
// the Java objects replaced by a byte stream (ahl.DesktopBridge writes and reads the same, little endian):
//   to the bus, by D-Bus type: b u8; y n q i u x t i64; h i32 (index into the operation's descriptors); d f64; s o g string;
//     v string (its type) + value; ay i32 n + bytes; a{..} and other arrays i32 n + entries/elements; (..) the members.
//   from the bus, tagged: 'N' none, 'b' u8, 'i' i32 (y n q i), 'l' i64 (u x t), 'd' f64, 's' string, 'B' bytes, 'L' i32 n +
//     values, 'M' i32 n + key/value, 'T' i32 n + values, 'h' i32 index into the descriptors sent along.
//   string: i32 length (-1: null) + UTF-8. A result starts with 'R', an error with 'E' + name + message.
#include <gio/gio.h>
#include <gio/gunixfdlist.h>
#include <stdint.h>
#include <stdlib.h>
#include <string.h>
#include <unistd.h>

typedef void (*ahl_emit_fn)(uint32_t code, const uint8_t* b, uint32_t n, const int32_t* fds, uint32_t nfds);
static ahl_emit_fn emitFn;

enum { CONNECT = 1, CLOSE, CALL, SUBSCRIBE, UNSUBSCRIBE, WATCH, EXPORT, UNEXPORT, EXPORT_SUBTREE, UNEXPORT_SUBTREE, UNIQUE_NAME,
       REPLY, ERROR, EMIT };
enum { ON_SIGNAL = 101, ON_NAME, ON_CALL };

// ---- the byte stream
typedef struct { GByteArray* b; GArray* fds; } Out;   // fds: int32_t, owned (closed by the caller after sending)
typedef struct { const uint8_t* p; uint32_t n, at; const int32_t* fds; uint32_t nfds; gboolean bad; } In;

static void put(Out* o, const void* v, uint32_t n) { g_byte_array_append(o->b, v, n); }
static void putU8(Out* o, uint8_t v) { put(o, &v, 1); }
static void putI32(Out* o, int32_t v) { put(o, &v, 4); }
static void putI64(Out* o, int64_t v) { put(o, &v, 8); }
static void putStr(Out* o, const char* s) {
  if (!s) { putI32(o, -1); return; }
  uint32_t n = strlen(s); putI32(o, (int32_t) n); put(o, s, n);
}
static const uint8_t* take(In* i, uint32_t n) {
  if (i->bad || i->n - i->at < n) { i->bad = TRUE; return NULL; }
  const uint8_t* r = i->p + i->at; i->at += n; return r;
}
static uint8_t getU8(In* i) { const uint8_t* p = take(i, 1); return p ? *p : 0; }
static int32_t getI32(In* i) { int32_t v = 0; const uint8_t* p = take(i, 4); if (p) memcpy(&v, p, 4); return v; }
static int64_t getI64(In* i) { int64_t v = 0; const uint8_t* p = take(i, 8); if (p) memcpy(&v, p, 8); return v; }
static double getF64(In* i) { double v = 0; const uint8_t* p = take(i, 8); if (p) memcpy(&v, p, 8); return v; }
static char* getStr(In* i) {   // g_free; NULL for null
  int32_t n = getI32(i);
  if (n < 0) return NULL;
  const uint8_t* p = take(i, (uint32_t) n);
  return p ? g_strndup((const char*) p, (gsize) n) : g_strdup("");
}

// ---- GVariant -> stream (dbus_jni.c toJava)
static void fromBus(Out* o, GVariant* v, GUnixFDList* fds) {
  switch (g_variant_classify(v)) {
    case G_VARIANT_CLASS_BOOLEAN: putU8(o, 'b'); putU8(o, g_variant_get_boolean(v) ? 1 : 0); return;
    case G_VARIANT_CLASS_BYTE: putU8(o, 'i'); putI32(o, g_variant_get_byte(v)); return;
    case G_VARIANT_CLASS_INT16: putU8(o, 'i'); putI32(o, g_variant_get_int16(v)); return;
    case G_VARIANT_CLASS_UINT16: putU8(o, 'i'); putI32(o, g_variant_get_uint16(v)); return;
    case G_VARIANT_CLASS_INT32: putU8(o, 'i'); putI32(o, g_variant_get_int32(v)); return;
    case G_VARIANT_CLASS_HANDLE: {
      int32_t fd = fds ? g_unix_fd_list_get(fds, g_variant_get_handle(v), NULL) : -1;   // duplicated
      if (fd < 0) { putU8(o, 'i'); putI32(o, -1); return; }
      putU8(o, 'h'); putI32(o, (int32_t) o->fds->len); g_array_append_val(o->fds, fd); return;
    }
    case G_VARIANT_CLASS_UINT32: putU8(o, 'l'); putI64(o, g_variant_get_uint32(v)); return;
    case G_VARIANT_CLASS_INT64: putU8(o, 'l'); putI64(o, g_variant_get_int64(v)); return;
    case G_VARIANT_CLASS_UINT64: putU8(o, 'l'); putI64(o, (int64_t) g_variant_get_uint64(v)); return;
    case G_VARIANT_CLASS_DOUBLE: { double d = g_variant_get_double(v); putU8(o, 'd'); put(o, &d, 8); return; }
    case G_VARIANT_CLASS_STRING: case G_VARIANT_CLASS_OBJECT_PATH: case G_VARIANT_CLASS_SIGNATURE:
      putU8(o, 's'); putStr(o, g_variant_get_string(v, NULL)); return;
    case G_VARIANT_CLASS_VARIANT: { GVariant* i = g_variant_get_variant(v); fromBus(o, i, fds); g_variant_unref(i); return; }
    case G_VARIANT_CLASS_MAYBE: { GVariant* i = g_variant_get_maybe(v); if (i) { fromBus(o, i, fds); g_variant_unref(i); } else putU8(o, 'N'); return; }
    case G_VARIANT_CLASS_ARRAY: {
      const GVariantType* t = g_variant_get_type(v);
      if (g_variant_type_equal(t, G_VARIANT_TYPE_BYTESTRING)) {
        gsize n; const uint8_t* b = g_variant_get_fixed_array(v, &n, 1);
        putU8(o, 'B'); putI32(o, (int32_t) n); put(o, b, (uint32_t) n); return;
      }
      gboolean map = g_variant_type_is_dict_entry(g_variant_type_element(t));
      gsize n = g_variant_n_children(v);
      putU8(o, map ? 'M' : 'L'); putI32(o, (int32_t) n);
      for (gsize i = 0; i < n; i++) {
        GVariant* c = g_variant_get_child_value(v, i);
        if (map) {
          GVariant *k = g_variant_get_child_value(c, 0), *x = g_variant_get_child_value(c, 1);
          fromBus(o, k, fds); fromBus(o, x, fds); g_variant_unref(k); g_variant_unref(x);
        } else fromBus(o, c, fds);
        g_variant_unref(c);
      }
      return;
    }
    case G_VARIANT_CLASS_TUPLE: case G_VARIANT_CLASS_DICT_ENTRY: {
      gsize n = g_variant_n_children(v);
      putU8(o, 'T'); putI32(o, (int32_t) n);
      for (gsize i = 0; i < n; i++) { GVariant* c = g_variant_get_child_value(v, i); fromBus(o, c, fds); g_variant_unref(c); }
      return;
    }
  }
  putU8(o, 'N');
}

// ---- stream -> GVariant (dbus_jni.c fromJava), by type; NULL if the stream does not fit the type
static GVariant* toBus(In* i, const GVariantType* t, GUnixFDList* fds) {
  char c = *g_variant_type_peek_string(t);
  switch (c) {
    case 'b': return g_variant_new_boolean(getU8(i) != 0);
    case 'd': return g_variant_new_double(getF64(i));
    case 's': case 'o': case 'g': {
      char* s = getStr(i);
      if (!s) s = g_strdup("");
      GVariant* r = c == 's' ? g_variant_new_string(s) : c == 'o' && g_variant_is_object_path(s) ? g_variant_new_object_path(s)
          : c == 'g' && g_variant_is_signature(s) ? g_variant_new_signature(s) : NULL;
      if (!r) i->bad = TRUE;
      g_free(s);
      return r;
    }
    case 'v': {
      char* s = getStr(i);
      GVariant* r = s && g_variant_type_string_is_valid(s) ? toBus(i, G_VARIANT_TYPE(s), fds) : NULL;
      if (!r) i->bad = TRUE;
      g_free(s);
      return r ? g_variant_new_variant(r) : NULL;
    }
    case 'a': {
      int32_t n = getI32(i);
      if (n < 0) { i->bad = TRUE; return NULL; }
      if (g_variant_type_equal(t, G_VARIANT_TYPE_BYTESTRING)) {
        const uint8_t* b = take(i, (uint32_t) n);
        return b ? g_variant_new_fixed_array(G_VARIANT_TYPE_BYTE, b, (gsize) n, 1) : NULL;
      }
      const GVariantType* el = g_variant_type_element(t);
      GVariantBuilder w;
      g_variant_builder_init(&w, t);
      for (int32_t k = 0; k < n && !i->bad; k++) {
        GVariant* x;
        if (g_variant_type_is_dict_entry(el)) {
          GVariant* key = toBus(i, g_variant_type_key(el), fds);
          GVariant* val = key ? toBus(i, g_variant_type_value(el), fds) : NULL;
          if (!val) { if (key) g_variant_unref(g_variant_ref_sink(key)); break; }
          x = g_variant_new_dict_entry(key, val);
        } else if (!(x = toBus(i, el, fds))) break;
        g_variant_builder_add_value(&w, x);
      }
      if (i->bad) { g_variant_builder_clear(&w); return NULL; }
      return g_variant_builder_end(&w);
    }
    case '(': {
      GVariantBuilder w;
      g_variant_builder_init(&w, t);
      for (const GVariantType* m = g_variant_type_first(t); m && !i->bad; m = g_variant_type_next(m)) {
        GVariant* x = toBus(i, m, fds);
        if (!x) break;
        g_variant_builder_add_value(&w, x);
      }
      if (i->bad) { g_variant_builder_clear(&w); return NULL; }
      return g_variant_builder_end(&w);
    }
    case 'h': {
      int32_t k = getI32(i);
      if (k < 0 || (uint32_t) k >= i->nfds) { i->bad = TRUE; return NULL; }
      return g_variant_new_handle(g_unix_fd_list_append(fds, i->fds[k], NULL));   // duplicated
    }
  }
  int64_t n = getI64(i);
  switch (c) {
    case 'y': return g_variant_new_byte((guchar) n);
    case 'n': return g_variant_new_int16((gint16) n);
    case 'q': return g_variant_new_uint16((guint16) n);
    case 'i': return g_variant_new_int32((gint32) n);
    case 'u': return g_variant_new_uint32((guint32) n);
    case 'x': return g_variant_new_int64(n);
    case 't': return g_variant_new_uint64((guint64) n);
  }
  i->bad = TRUE;
  return NULL;
}
/** the parameters of a call, reply or signal: a tuple of type "(sig)" from the stream */
static GVariant* params(In* i, const char* sig, GUnixFDList* fds) {
  char* t = g_strdup_printf("(%s)", sig ? sig : "");
  GVariant* r = g_variant_type_string_is_valid(t) ? toBus(i, G_VARIANT_TYPE(t), fds) : NULL;
  g_free(t);
  if (r && i->bad) { g_variant_unref(g_variant_ref_sink(r)); r = NULL; }
  return r;
}

static void putErr(Out* o, GError* err) {
  char* name = g_dbus_error_is_remote_error(err) ? g_dbus_error_get_remote_error(err) : NULL;
  if (name) g_dbus_error_strip_remote_error(err);
  g_byte_array_set_size(o->b, 0); putU8(o, 'E'); putStr(o, name ? name : g_quark_to_string(err->domain)); putStr(o, err->message);
  g_free(name); g_error_free(err);
}
static void putBad(Out* o, const char* what) {
  g_byte_array_set_size(o->b, 0); putU8(o, 'E'); putStr(o, "org.freedesktop.DBus.Error.InvalidArgs"); putStr(o, what);
}

// ---- callbacks to the broker (the GLib thread)
static GMainLoop* mainLoop;   // runs on a thread of its own while there are connections
static int32_t connections;
static GMutex lock;
static gpointer loop(gpointer p) { g_main_loop_run(p); g_main_loop_unref(p); return NULL; }
static void emitOut(uint32_t code, Out* o) {
  emitFn(code, o->b->data, o->b->len, (const int32_t*) o->fds->data, o->fds->len);
  for (guint k = 0; k < o->fds->len; k++) close(g_array_index(o->fds, int32_t, k));
  g_byte_array_unref(o->b); g_array_unref(o->fds);
}
static Out newOut(void) { Out o = {g_byte_array_new(), g_array_new(FALSE, FALSE, sizeof(int32_t))}; return o; }

static void signalCb(GDBusConnection* d, const char* sender, const char* path, const char* itf, const char* name, GVariant* p, gpointer id) {
  Out o = newOut();
  putI32(&o, GPOINTER_TO_INT(id)); putStr(&o, path); putStr(&o, itf); putStr(&o, name); fromBus(&o, p, NULL);
  emitOut(ON_SIGNAL, &o);
}
static void nameCb(int32_t id, gboolean present) { Out o = newOut(); putI32(&o, id); putU8(&o, present ? 1 : 0); emitOut(ON_NAME, &o); }
static void appeared(GDBusConnection* d, const char* name, const char* owner, gpointer id) { nameCb(GPOINTER_TO_INT(id), TRUE); }
static void vanished(GDBusConnection* d, const char* name, gpointer id) { nameCb(GPOINTER_TO_INT(id), FALSE); }
static void methodCb(GDBusConnection* d, const char* sender, const char* path, const char* itf, const char* m, GVariant* p, GDBusMethodInvocation* inv, gpointer id) {
  Out o = newOut();
  putI32(&o, GPOINTER_TO_INT(id)); putI64(&o, (int64_t) (intptr_t) inv); putStr(&o, path); putStr(&o, itf); putStr(&o, m);
  fromBus(&o, p, g_dbus_message_get_unix_fd_list(g_dbus_method_invocation_get_message(inv)));
  emitOut(ON_CALL, &o);
}
static const GDBusInterfaceVTable VT = {methodCb, NULL, NULL, {0}};

typedef struct { int32_t id; GDBusNodeInfo* n; } Subtree;
static gchar** subEnumerate(GDBusConnection* d, const char* sender, const char* path, gpointer p) { return g_new0(gchar*, 1); }
static GDBusInterfaceInfo** subIntrospect(GDBusConnection* d, const char* sender, const char* path, const char* node, gpointer p) {
  GDBusInterfaceInfo** in = ((Subtree*) p)->n->interfaces;
  guint k = 0;
  while (in && in[k]) k++;
  GDBusInterfaceInfo** r = g_new0(GDBusInterfaceInfo*, k + 1);
  for (guint i = 0; i < k; i++) r[i] = g_dbus_interface_info_ref(in[i]);
  return r;
}
static const GDBusInterfaceVTable* subDispatch(GDBusConnection* d, const char* sender, const char* path, const char* itf, const char* node,
    gpointer* out, gpointer p) {
  *out = GINT_TO_POINTER(((Subtree*) p)->id);
  return &VT;
}
static const GDBusSubtreeVTable SVT = {subEnumerate, subIntrospect, subDispatch, {0}};
static void subFree(gpointer p) { g_dbus_node_info_unref(((Subtree*) p)->n); g_free(p); }

// ---- the operations
static void connectTo(Out* o, char* a, GError* err) {
  GDBusConnection* d = a ? g_dbus_connection_new_for_address_sync(a, G_DBUS_CONNECTION_FLAGS_AUTHENTICATION_CLIENT
      | G_DBUS_CONNECTION_FLAGS_MESSAGE_BUS_CONNECTION, NULL, NULL, &err) : NULL;
  g_free(a);
  if (!d) { putErr(o, err); return; }
  g_mutex_lock(&lock);
  if (!connections++) g_thread_unref(g_thread_new("dbus-signals", loop, mainLoop = g_main_loop_new(NULL, FALSE)));
  g_mutex_unlock(&lock);
  putI64(o, (int64_t) (intptr_t) d);
}
static guint exportXml(Out* o, GDBusConnection* d, int32_t id, const char* path, const char* xml, gboolean subtree) {
  GError* err = NULL;
  GDBusNodeInfo* n = g_dbus_node_info_new_for_xml(xml, &err);
  guint r = 0;
  if (n && subtree) {
    Subtree* s = g_new0(Subtree, 1); s->id = id; s->n = n; n = NULL;
    r = g_dbus_connection_register_subtree(d, path, &SVT, G_DBUS_SUBTREE_FLAGS_DISPATCH_TO_UNENUMERATED_NODES, s, subFree, &err);
  } else for (GDBusInterfaceInfo** i = n ? n->interfaces : NULL; i && *i && !err; i++)
    r = g_dbus_connection_register_object(d, path, *i, &VT, GINT_TO_POINTER(id), NULL, &err);
  if (n) g_dbus_node_info_unref(n);
  if (err) { putErr(o, err); return 0; }
  return r;
}

void ahl_bridge_init(ahl_emit_fn f) { emitFn = f; }

/** One operation of ahl.Dbus (codes above): the stream in, the result stream out (malloc), with the descriptors it holds
 *  (the caller closes them after sending). The descriptors in belong to the caller. */
void ahl_bridge_op(uint32_t code, const uint8_t* p, uint32_t n, const int32_t* fds, uint32_t nfds,
                   uint8_t** out, uint32_t* outn, int32_t** outFds, uint32_t* noutFds) {
  In in = {p, n, 0, fds, nfds, FALSE};
  Out o = newOut();
  putU8(&o, 'R');
  if (code == CONNECT) {
    uint8_t kind = getU8(&in);
    GError* err = NULL;
    if (kind == 2) { char* a = getStr(&in); if (a) connectTo(&o, a, NULL); else putBad(&o, "ahl: no bus address"); }
    else { char* a = g_dbus_address_get_for_bus_sync(kind ? G_BUS_TYPE_SYSTEM : G_BUS_TYPE_SESSION, NULL, &err); connectTo(&o, a, err); }
  } else if (code == REPLY || code == ERROR) {
    GDBusMethodInvocation* inv = (GDBusMethodInvocation*) (intptr_t) getI64(&in);
    char *a = getStr(&in), *b = code == ERROR ? getStr(&in) : NULL;
    if (code == ERROR) g_dbus_method_invocation_return_dbus_error(inv, a ? a : "org.freedesktop.DBus.Error.Failed", b ? b : "");
    else {
      GUnixFDList* l = g_unix_fd_list_new();
      GVariant* v = params(&in, a, l);
      if (v) g_dbus_method_invocation_return_value_with_unix_fd_list(inv, v, l);
      else g_dbus_method_invocation_return_dbus_error(inv, "org.freedesktop.DBus.Error.Failed", "ahl: reply does not fit its type");
      g_object_unref(l);
    }
    g_free(a); g_free(b);
  } else {
    GDBusConnection* d = (GDBusConnection*) (intptr_t) getI64(&in);
    switch (code) {
      case CLOSE:
        g_dbus_connection_close_sync(d, NULL, NULL); g_object_unref(d);
        g_mutex_lock(&lock); if (!--connections) g_main_loop_quit(mainLoop); g_mutex_unlock(&lock);
        break;
      case CALL: case EMIT: {
        char *dest = code == CALL ? getStr(&in) : NULL, *path = getStr(&in), *itf = getStr(&in), *m = getStr(&in), *sig = getStr(&in);
        GUnixFDList* l = g_unix_fd_list_new();
        GVariant* a = params(&in, sig, l);
        int32_t timeout = code == CALL ? getI32(&in) : 0;
        if (!a || in.bad) { if (a) g_variant_unref(g_variant_ref_sink(a)); putBad(&o, "ahl: arguments do not fit their type"); }
        else if (code == EMIT) g_dbus_connection_emit_signal(d, NULL, path, itf, m, a, NULL);
        else {
          GError* err = NULL;
          GUnixFDList* rf = NULL;
          GVariant* r = g_dbus_connection_call_with_unix_fd_list_sync(d, dest, path, itf, m, a, NULL,
              G_DBUS_CALL_FLAGS_ALLOW_INTERACTIVE_AUTHORIZATION, timeout, l, &rf, NULL, &err);
          if (r) { fromBus(&o, r, rf); g_variant_unref(r); } else putErr(&o, err);
          g_clear_object(&rf);
        }
        g_object_unref(l);
        g_free(dest); g_free(path); g_free(itf); g_free(m); g_free(sig);
        break;
      }
      case SUBSCRIBE: {
        int32_t id = getI32(&in);
        char *sender = getStr(&in), *path = getStr(&in), *itf = getStr(&in), *m = getStr(&in);
        putI32(&o, (int32_t) g_dbus_connection_signal_subscribe(d, sender, itf, m, path, NULL, G_DBUS_SIGNAL_FLAGS_NONE, signalCb, GINT_TO_POINTER(id), NULL));
        g_free(sender); g_free(path); g_free(itf); g_free(m);
        break;
      }
      case UNSUBSCRIBE: g_dbus_connection_signal_unsubscribe(d, (guint) getI32(&in)); break;
      case WATCH: {
        int32_t id = getI32(&in);
        char* name = getStr(&in);
        uint8_t start = getU8(&in);
        if (name) g_bus_watch_name_on_connection(d, name, start ? G_BUS_NAME_WATCHER_FLAGS_AUTO_START : G_BUS_NAME_WATCHER_FLAGS_NONE,
            appeared, vanished, GINT_TO_POINTER(id), NULL);
        g_free(name);
        break;
      }
      case EXPORT: case EXPORT_SUBTREE: {
        int32_t id = getI32(&in);
        char *path = getStr(&in), *xml = getStr(&in);
        guint r = path && xml ? exportXml(&o, d, id, path, xml, code == EXPORT_SUBTREE) : 0;
        if (o.b->data[0] == 'R') putI32(&o, (int32_t) r);
        g_free(path); g_free(xml);
        break;
      }
      case UNEXPORT: g_dbus_connection_unregister_object(d, (guint) getI32(&in)); break;
      case UNEXPORT_SUBTREE: g_dbus_connection_unregister_subtree(d, (guint) getI32(&in)); break;
      case UNIQUE_NAME: putStr(&o, g_dbus_connection_get_unique_name(d)); break;
      default: putBad(&o, "ahl: no such operation");
    }
  }
  *outn = o.b->len; *out = g_byte_array_free(o.b, FALSE);
  *noutFds = o.fds->len; *outFds = (int32_t*) g_array_free(o.fds, FALSE);
}
