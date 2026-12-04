// probe.Dbus (broker): the desktop's D-Bus through GDBus (GIO, in every Linux desktop and in the Flatpak runtime). Calls
// are synchronous on the calling thread; signals and calls to exported objects arrive on one GLib thread and go to
// static methods of probe.Dbus. GVariant <-> Java: b Boolean, y n q i h Integer (h: a file descriptor of the caller),
// u x t Long, d Double, s o g String, v its content, ay byte[], a{..} HashMap, other arrays ArrayList, () Object[].
#include <gio/gio.h>
#include <gio/gunixfdlist.h>
#include <jni.h>
#include <unistd.h>

static JavaVM* vm;
static jclass cDbus, cObject, cString, cBoolean, cInteger, cLong, cDouble, cList, cMap, cNumber, cBytes, cEntry, cSet, cIter, cVar, cErr, cMapI, cListI;
static jmethodID onSignal, onCall, onName, boolCtor, boolVal, intCtor, longCtor, longVal, dblCtor, dblVal, listCtor, listAdd, listSize, listGet, mapCtor, mapPut,
    entrySet, setIter, iterHas, iterNext, entryKey, entryVal, errCtor;
static jfieldID varSig, varVal;

static jstring str(JNIEnv* e, const char* s) {
  glong n = 0;
  gunichar2* u = g_utf8_to_utf16(s, -1, NULL, &n, NULL);
  jstring r = (*e)->NewString(e, u ? u : (gunichar2*) L"", u ? (jsize) n : 0);
  g_free(u);
  return r;
}
static char* cstr(JNIEnv* e, jobject s) {   // g_free
  if (!s) return NULL;
  jsize n = (*e)->GetStringLength(e, s);
  const jchar* u = (*e)->GetStringChars(e, s, NULL);
  char* r = g_utf16_to_utf8(u, n, NULL, NULL, NULL);
  (*e)->ReleaseStringChars(e, s, u);
  return r ? r : g_strdup("");
}

static jobject toJava(JNIEnv* e, GVariant* v, GUnixFDList* fds) {
  jobject r = NULL;
  switch (g_variant_classify(v)) {
    case G_VARIANT_CLASS_BOOLEAN: return (*e)->NewObject(e, cBoolean, boolCtor, (jboolean) g_variant_get_boolean(v));
    case G_VARIANT_CLASS_BYTE: return (*e)->NewObject(e, cInteger, intCtor, (jint) g_variant_get_byte(v));
    case G_VARIANT_CLASS_INT16: return (*e)->NewObject(e, cInteger, intCtor, (jint) g_variant_get_int16(v));
    case G_VARIANT_CLASS_UINT16: return (*e)->NewObject(e, cInteger, intCtor, (jint) g_variant_get_uint16(v));
    case G_VARIANT_CLASS_INT32: return (*e)->NewObject(e, cInteger, intCtor, (jint) g_variant_get_int32(v));
    case G_VARIANT_CLASS_HANDLE: return (*e)->NewObject(e, cInteger, intCtor, (jint) (fds ? g_unix_fd_list_get(fds, g_variant_get_handle(v), NULL) : -1));
    case G_VARIANT_CLASS_UINT32: return (*e)->NewObject(e, cLong, longCtor, (jlong) g_variant_get_uint32(v));
    case G_VARIANT_CLASS_INT64: return (*e)->NewObject(e, cLong, longCtor, (jlong) g_variant_get_int64(v));
    case G_VARIANT_CLASS_UINT64: return (*e)->NewObject(e, cLong, longCtor, (jlong) g_variant_get_uint64(v));
    case G_VARIANT_CLASS_DOUBLE: return (*e)->NewObject(e, cDouble, dblCtor, (jdouble) g_variant_get_double(v));
    case G_VARIANT_CLASS_STRING: case G_VARIANT_CLASS_OBJECT_PATH: case G_VARIANT_CLASS_SIGNATURE: return str(e, g_variant_get_string(v, NULL));
    case G_VARIANT_CLASS_VARIANT: { GVariant* i = g_variant_get_variant(v); r = toJava(e, i, fds); g_variant_unref(i); return r; }
    case G_VARIANT_CLASS_MAYBE: { GVariant* i = g_variant_get_maybe(v); if (i) { r = toJava(e, i, fds); g_variant_unref(i); } return r; }
    case G_VARIANT_CLASS_ARRAY: {
      const GVariantType* t = g_variant_get_type(v);
      if (g_variant_type_equal(t, G_VARIANT_TYPE_BYTESTRING)) {
        gsize n; const jbyte* b = g_variant_get_fixed_array(v, &n, 1);
        jbyteArray a = (*e)->NewByteArray(e, n);
        if (n) (*e)->SetByteArrayRegion(e, a, 0, n, b);
        return a;
      }
      gboolean map = g_variant_type_is_dict_entry(g_variant_type_element(t));
      r = map ? (*e)->NewObject(e, cMap, mapCtor) : (*e)->NewObject(e, cList, listCtor);
      for (gsize i = 0, n = g_variant_n_children(v); i < n; i++) {
        GVariant* c = g_variant_get_child_value(v, i);
        if (map) {
          GVariant *k = g_variant_get_child_value(c, 0), *x = g_variant_get_child_value(c, 1);
          jobject jk = toJava(e, k, fds), jx = toJava(e, x, fds);
          (*e)->DeleteLocalRef(e, (*e)->CallObjectMethod(e, r, mapPut, jk, jx));
          (*e)->DeleteLocalRef(e, jk); (*e)->DeleteLocalRef(e, jx); g_variant_unref(k); g_variant_unref(x);
        } else {
          jobject j = toJava(e, c, fds);
          (*e)->CallBooleanMethod(e, r, listAdd, j);
          (*e)->DeleteLocalRef(e, j);
        }
        g_variant_unref(c);
      }
      return r;
    }
    case G_VARIANT_CLASS_TUPLE: case G_VARIANT_CLASS_DICT_ENTRY: {
      gsize n = g_variant_n_children(v);
      jobjectArray a = (*e)->NewObjectArray(e, n, cObject, NULL);
      for (gsize i = 0; i < n; i++) {
        GVariant* c = g_variant_get_child_value(v, i);
        jobject j = toJava(e, c, fds);
        (*e)->SetObjectArrayElement(e, a, i, j);
        (*e)->DeleteLocalRef(e, j); g_variant_unref(c);
      }
      return a;
    }
  }
  return r;
}

static GVariant* fromJava(JNIEnv* e, const GVariantType* t, jobject o);
static __thread GUnixFDList* outFds;   // the fds (type h) of the call being built

/** a value for type v: Dbus.Var names its type, else by the Java class */
static GVariant* boxed(JNIEnv* e, jobject o) {
  if ((*e)->IsInstanceOf(e, o, cVar)) {
    jobject s = (*e)->GetObjectField(e, o, varSig), x = (*e)->GetObjectField(e, o, varVal);
    char* sig = cstr(e, s);
    GVariant* r = fromJava(e, G_VARIANT_TYPE(sig), x);
    g_free(sig); (*e)->DeleteLocalRef(e, s); (*e)->DeleteLocalRef(e, x);
    return r;
  }
  const char* t = (*e)->IsInstanceOf(e, o, cString) ? "s" : (*e)->IsInstanceOf(e, o, cBoolean) ? "b" : (*e)->IsInstanceOf(e, o, cInteger) ? "i"
      : (*e)->IsInstanceOf(e, o, cLong) ? "x" : (*e)->IsInstanceOf(e, o, cDouble) ? "d" : (*e)->IsInstanceOf(e, o, cBytes) ? "ay"
      : (*e)->IsInstanceOf(e, o, cMapI) ? "a{sv}" : "as";
  return fromJava(e, G_VARIANT_TYPE(t), o);
}

static GVariant* fromJava(JNIEnv* e, const GVariantType* t, jobject o) {
  char c = *g_variant_type_peek_string(t);
  switch (c) {
    case 'b': return g_variant_new_boolean((*e)->CallBooleanMethod(e, o, boolVal));
    case 'd': return g_variant_new_double((*e)->CallDoubleMethod(e, o, dblVal));
    case 's': case 'o': case 'g': {
      char* s = cstr(e, o);
      GVariant* r = c == 's' ? g_variant_new_string(s) : c == 'o' ? g_variant_new_object_path(s) : g_variant_new_signature(s);
      g_free(s);
      return r;
    }
    case 'v': return g_variant_new_variant(boxed(e, o));
    case 'a': {
      const GVariantType* el = g_variant_type_element(t);
      if (g_variant_type_equal(t, G_VARIANT_TYPE_BYTESTRING)) {
        jsize n = (*e)->GetArrayLength(e, o);
        jbyte* b = (*e)->GetByteArrayElements(e, o, NULL);
        GVariant* r = g_variant_new_fixed_array(G_VARIANT_TYPE_BYTE, b, n, 1);
        (*e)->ReleaseByteArrayElements(e, o, b, JNI_ABORT);
        return r;
      }
      GVariantBuilder w;
      g_variant_builder_init(&w, t);
      if (g_variant_type_is_dict_entry(el)) {
        jobject s = (*e)->CallObjectMethod(e, o, entrySet), it = (*e)->CallObjectMethod(e, s, setIter);
        while ((*e)->CallBooleanMethod(e, it, iterHas)) {
          jobject n = (*e)->CallObjectMethod(e, it, iterNext), k = (*e)->CallObjectMethod(e, n, entryKey), x = (*e)->CallObjectMethod(e, n, entryVal);
          g_variant_builder_add_value(&w, g_variant_new_dict_entry(fromJava(e, g_variant_type_key(el), k), fromJava(e, g_variant_type_value(el), x)));
          (*e)->DeleteLocalRef(e, n); (*e)->DeleteLocalRef(e, k); (*e)->DeleteLocalRef(e, x);
        }
        (*e)->DeleteLocalRef(e, s); (*e)->DeleteLocalRef(e, it);
      } else for (jint i = 0, n = (*e)->CallIntMethod(e, o, listSize); i < n; i++) {
        jobject x = (*e)->CallObjectMethod(e, o, listGet, i);
        g_variant_builder_add_value(&w, fromJava(e, el, x));
        (*e)->DeleteLocalRef(e, x);
      }
      return g_variant_builder_end(&w);
    }
    case '(': {
      GVariantBuilder w;
      g_variant_builder_init(&w, t);
      const GVariantType* m = g_variant_type_first(t);
      for (jsize i = 0; m; m = g_variant_type_next(m), i++) {
        jobject x = (*e)->GetObjectArrayElement(e, o, i);
        g_variant_builder_add_value(&w, fromJava(e, m, x));
        (*e)->DeleteLocalRef(e, x);
      }
      return g_variant_builder_end(&w);
    }
  }
  jlong n = (*e)->CallLongMethod(e, o, longVal);   // any Number
  switch (c) {
    case 'y': return g_variant_new_byte((guchar) n);
    case 'n': return g_variant_new_int16((gint16) n);
    case 'h': return g_variant_new_handle(g_unix_fd_list_append(outFds, (int) n, NULL));   // duplicated
    case 'q': return g_variant_new_uint16((guint16) n);
    case 'i': return g_variant_new_int32((gint32) n);
    case 'u': return g_variant_new_uint32((guint32) n);
    case 'x': return g_variant_new_int64(n);
    case 't': return g_variant_new_uint64((guint64) n);
  }
  g_error("probe.Dbus: type %c", c);
}
/** the parameters of a call or signal: a tuple of type "(sig)" */
static GVariant* params(JNIEnv* e, jstring sig, jobjectArray args) {
  char *s = cstr(e, sig), *t = g_strdup_printf("(%s)", s);
  GVariant* r = fromJava(e, G_VARIANT_TYPE(t), args);
  g_free(s); g_free(t);
  return r;
}
static void throwErr(JNIEnv* e, GError* err) {
  char* name = g_dbus_error_is_remote_error(err) ? g_dbus_error_get_remote_error(err) : NULL;
  if (name) g_dbus_error_strip_remote_error(err);
  jstring jn = str(e, name ? name : g_quark_to_string(err->domain)), jm = str(e, err->message);
  (*e)->Throw(e, (*e)->NewObject(e, cErr, errCtor, jn, jm));
  g_free(name); g_error_free(err);
}

static JNIEnv* env(void) {   // the GLib thread is a daemon thread of the VM
  JNIEnv* e = NULL;
  (*vm)->GetEnv(vm, (void**) &e, JNI_VERSION_1_6);
  return e;
}
static void check(JNIEnv* e) { if ((*e)->ExceptionCheck(e)) { (*e)->ExceptionDescribe(e); (*e)->ExceptionClear(e); } }
static GMainLoop* mainLoop;   // runs on a thread of its own while there are connections
static int connections;
static GMutex lock;
static gpointer loop(gpointer p) {
  JNIEnv* e;
  JavaVMAttachArgs a = {JNI_VERSION_1_6, "dbus-signals", NULL};
  (*vm)->AttachCurrentThreadAsDaemon(vm, (void**) &e, &a);
  g_main_loop_run(p);
  g_main_loop_unref(p);
  (*vm)->DetachCurrentThread(vm);
  return NULL;
}

static jlong connectTo(JNIEnv* e, char* a, GError* err);
static jlong nConnect(JNIEnv* e, jclass c, jboolean system) {
  GError* err = NULL;
  char* a = g_dbus_address_get_for_bus_sync(system ? G_BUS_TYPE_SYSTEM : G_BUS_TYPE_SESSION, NULL, &err);
  return connectTo(e, a, err);
}
static jlong nConnectAddress(JNIEnv* e, jclass c, jstring ja) { return connectTo(e, cstr(e, ja), NULL); }   // another bus (AT-SPI's)
static jlong connectTo(JNIEnv* e, char* a, GError* err) {
  GDBusConnection* d = a ? g_dbus_connection_new_for_address_sync(a, G_DBUS_CONNECTION_FLAGS_AUTHENTICATION_CLIENT
      | G_DBUS_CONNECTION_FLAGS_MESSAGE_BUS_CONNECTION, NULL, NULL, &err) : NULL;
  g_free(a);
  if (!d) { throwErr(e, err); return 0; }
  g_mutex_lock(&lock);
  if (!connections++) g_thread_unref(g_thread_new("dbus-signals", loop, mainLoop = g_main_loop_new(NULL, FALSE)));
  g_mutex_unlock(&lock);
  return (jlong) d;
}
static void nClose(JNIEnv* e, jclass c, jlong d) {
  g_dbus_connection_close_sync((GDBusConnection*) d, NULL, NULL);
  g_object_unref((GDBusConnection*) d);
  g_mutex_lock(&lock);
  if (!--connections) g_main_loop_quit(mainLoop);
  g_mutex_unlock(&lock);
}
static jobject nCall(JNIEnv* e, jclass c, jlong d, jstring jdest, jstring jpath, jstring jif, jstring jm, jstring sig, jobjectArray args, jint timeout) {
  GError* err = NULL;
  char *dest = cstr(e, jdest), *path = cstr(e, jpath), *itf = cstr(e, jif), *m = cstr(e, jm);
  GUnixFDList* fds = NULL;
  outFds = g_unix_fd_list_new();
  GVariant* a = params(e, sig, args);
  GVariant* r = g_dbus_connection_call_with_unix_fd_list_sync((GDBusConnection*) d, dest, path, itf, m, a, NULL,
      G_DBUS_CALL_FLAGS_ALLOW_INTERACTIVE_AUTHORIZATION, timeout, outFds, &fds, NULL, &err);
  g_clear_object(&outFds);
  g_free(dest); g_free(path); g_free(itf); g_free(m);
  jobject o = NULL;
  if (r) { o = toJava(e, r, fds); g_variant_unref(r); } else throwErr(e, err);
  g_clear_object(&fds);
  return o;
}

static void signalCb(GDBusConnection* d, const char* sender, const char* path, const char* itf, const char* name, GVariant* p, gpointer id) {
  JNIEnv* e = env();
  (*e)->PushLocalFrame(e, 16);
  (*e)->CallStaticVoidMethod(e, cDbus, onSignal, (jint) GPOINTER_TO_INT(id), str(e, path), str(e, itf), str(e, name), toJava(e, p, NULL));
  check(e);
  (*e)->PopLocalFrame(e, NULL);
}
static jint nSubscribe(JNIEnv* e, jclass c, jlong d, jint id, jstring jsender, jstring jpath, jstring jif, jstring jm) {
  char *sender = cstr(e, jsender), *path = cstr(e, jpath), *itf = cstr(e, jif), *m = cstr(e, jm);
  jint r = g_dbus_connection_signal_subscribe((GDBusConnection*) d, sender, itf, m, path, NULL, G_DBUS_SIGNAL_FLAGS_NONE, signalCb, GINT_TO_POINTER(id), NULL);
  g_free(sender); g_free(path); g_free(itf); g_free(m);
  return r;
}
static void nUnsubscribe(JNIEnv* e, jclass c, jlong d, jint sub) { g_dbus_connection_signal_unsubscribe((GDBusConnection*) d, sub); }

static void appeared(GDBusConnection* d, const char* name, const char* owner, gpointer id) {
  JNIEnv* e = env(); (*e)->CallStaticVoidMethod(e, cDbus, onName, (jint) GPOINTER_TO_INT(id), JNI_TRUE); check(e);
}
static void vanished(GDBusConnection* d, const char* name, gpointer id) {
  JNIEnv* e = env(); (*e)->CallStaticVoidMethod(e, cDbus, onName, (jint) GPOINTER_TO_INT(id), JNI_FALSE); check(e);
}
static void nWatch(JNIEnv* e, jclass c, jlong d, jint id, jstring jname, jboolean start) {
  char* name = cstr(e, jname);
  g_bus_watch_name_on_connection((GDBusConnection*) d, name, start ? G_BUS_NAME_WATCHER_FLAGS_AUTO_START : G_BUS_NAME_WATCHER_FLAGS_NONE,
      appeared, vanished, GINT_TO_POINTER(id), NULL);
  g_free(name);
}

// ---- exported objects (method calls; property access comes as org.freedesktop.DBus.Properties Get/GetAll/Set calls)
static void methodCb(GDBusConnection* d, const char* sender, const char* path, const char* itf, const char* m, GVariant* p, GDBusMethodInvocation* inv, gpointer id) {
  JNIEnv* e = env();
  GUnixFDList* fds = g_dbus_message_get_unix_fd_list(g_dbus_method_invocation_get_message(inv));
  (*e)->PushLocalFrame(e, 16);
  (*e)->CallStaticVoidMethod(e, cDbus, onCall, (jint) GPOINTER_TO_INT(id), (jlong) inv, str(e, path), str(e, itf), str(e, m), toJava(e, p, fds));
  check(e);
  (*e)->PopLocalFrame(e, NULL);
}
static const GDBusInterfaceVTable VT = {methodCb, NULL, NULL, {0}};
static jint nExport(JNIEnv* e, jclass c, jlong d, jint id, jstring jpath, jstring jxml) {
  GError* err = NULL;
  char *path = cstr(e, jpath), *xml = cstr(e, jxml);
  GDBusNodeInfo* n = g_dbus_node_info_new_for_xml(xml, &err);
  guint last = 0;
  for (GDBusInterfaceInfo** i = n ? n->interfaces : NULL; i && *i && !err; i++)
    last = g_dbus_connection_register_object((GDBusConnection*) d, path, *i, &VT, GINT_TO_POINTER(id), NULL, &err);
  g_free(path); g_free(xml);
  if (n) g_dbus_node_info_unref(n);
  if (err) throwErr(e, err);
  return last;
}
static void nUnexport(JNIEnv* e, jclass c, jlong d, jint reg) { g_dbus_connection_unregister_object((GDBusConnection*) d, reg); }

// ---- a subtree: every object below a path has the same interfaces, calls go to the same handler (with their path)
typedef struct { int id; GDBusNodeInfo* n; } Subtree;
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
static jint nExportSubtree(JNIEnv* e, jclass c, jlong d, jint id, jstring jpath, jstring jxml) {
  GError* err = NULL;
  char *path = cstr(e, jpath), *xml = cstr(e, jxml);
  GDBusNodeInfo* n = g_dbus_node_info_new_for_xml(xml, &err);
  guint r = 0;
  if (n) {
    Subtree* s = g_new0(Subtree, 1); s->id = id; s->n = n;
    r = g_dbus_connection_register_subtree((GDBusConnection*) d, path, &SVT, G_DBUS_SUBTREE_FLAGS_DISPATCH_TO_UNENUMERATED_NODES, s, subFree, &err);
  }
  g_free(path); g_free(xml);
  if (err) throwErr(e, err);
  return r;
}
static void nUnexportSubtree(JNIEnv* e, jclass c, jlong d, jint reg) { g_dbus_connection_unregister_subtree((GDBusConnection*) d, reg); }
static jstring nUniqueName(JNIEnv* e, jclass c, jlong d) { return str(e, g_dbus_connection_get_unique_name((GDBusConnection*) d)); }
static void nReply(JNIEnv* e, jclass c, jlong inv, jstring sig, jobjectArray args) {
  g_dbus_method_invocation_return_value((GDBusMethodInvocation*) inv, params(e, sig, args));
}
static void nError(JNIEnv* e, jclass c, jlong inv, jstring jname, jstring jmsg) {
  char *n = cstr(e, jname), *m = cstr(e, jmsg);
  g_dbus_method_invocation_return_dbus_error((GDBusMethodInvocation*) inv, n, m);
  g_free(n); g_free(m);
}
static void nEmit(JNIEnv* e, jclass c, jlong d, jstring jpath, jstring jif, jstring jm, jstring sig, jobjectArray args) {
  char *path = cstr(e, jpath), *itf = cstr(e, jif), *m = cstr(e, jm);
  g_dbus_connection_emit_signal((GDBusConnection*) d, NULL, path, itf, m, params(e, sig, args), NULL);
  g_free(path); g_free(itf); g_free(m);
}

static jclass cls(JNIEnv* e, const char* n) { return (*e)->NewGlobalRef(e, (*e)->FindClass(e, n)); }
JNIEXPORT jint JNI_OnLoad(JavaVM* v, void* r) {
  JNIEnv* e;
  vm = v;
  (*v)->GetEnv(v, (void**) &e, JNI_VERSION_1_6);
  cDbus = cls(e, "probe/Dbus"); cObject = cls(e, "java/lang/Object"); cString = cls(e, "java/lang/String"); cBoolean = cls(e, "java/lang/Boolean");
  cInteger = cls(e, "java/lang/Integer"); cLong = cls(e, "java/lang/Long"); cDouble = cls(e, "java/lang/Double"); cList = cls(e, "java/util/ArrayList");
  cMap = cls(e, "java/util/LinkedHashMap"); cNumber = cls(e, "java/lang/Number"); cBytes = cls(e, "[B"); cEntry = cls(e, "java/util/Map$Entry");
  cSet = cls(e, "java/util/Set"); cIter = cls(e, "java/util/Iterator"); cVar = cls(e, "probe/Dbus$Var"); cErr = cls(e, "probe/Dbus$Error");
  cMapI = cls(e, "java/util/Map"); cListI = cls(e, "java/util/List");
  if (!cDbus || !cVar || !cErr) return JNI_ERR;
  boolCtor = (*e)->GetMethodID(e, cBoolean, "<init>", "(Z)V"); boolVal = (*e)->GetMethodID(e, cBoolean, "booleanValue", "()Z");
  intCtor = (*e)->GetMethodID(e, cInteger, "<init>", "(I)V"); longCtor = (*e)->GetMethodID(e, cLong, "<init>", "(J)V");
  longVal = (*e)->GetMethodID(e, cNumber, "longValue", "()J"); dblVal = (*e)->GetMethodID(e, cNumber, "doubleValue", "()D");
  dblCtor = (*e)->GetMethodID(e, cDouble, "<init>", "(D)V"); listCtor = (*e)->GetMethodID(e, cList, "<init>", "()V");
  listAdd = (*e)->GetMethodID(e, cList, "add", "(Ljava/lang/Object;)Z");
  listSize = (*e)->GetMethodID(e, cListI, "size", "()I"); listGet = (*e)->GetMethodID(e, cListI, "get", "(I)Ljava/lang/Object;");
  mapCtor = (*e)->GetMethodID(e, cMap, "<init>", "()V");
  mapPut = (*e)->GetMethodID(e, cMap, "put", "(Ljava/lang/Object;Ljava/lang/Object;)Ljava/lang/Object;");
  entrySet = (*e)->GetMethodID(e, cMapI, "entrySet", "()Ljava/util/Set;"); setIter = (*e)->GetMethodID(e, cSet, "iterator", "()Ljava/util/Iterator;");
  iterHas = (*e)->GetMethodID(e, cIter, "hasNext", "()Z"); iterNext = (*e)->GetMethodID(e, cIter, "next", "()Ljava/lang/Object;");
  entryKey = (*e)->GetMethodID(e, cEntry, "getKey", "()Ljava/lang/Object;"); entryVal = (*e)->GetMethodID(e, cEntry, "getValue", "()Ljava/lang/Object;");
  errCtor = (*e)->GetMethodID(e, cErr, "<init>", "(Ljava/lang/String;Ljava/lang/String;)V");
  varSig = (*e)->GetFieldID(e, cVar, "sig", "Ljava/lang/String;"); varVal = (*e)->GetFieldID(e, cVar, "value", "Ljava/lang/Object;");
  onSignal = (*e)->GetStaticMethodID(e, cDbus, "onSignal", "(ILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V");
  onCall = (*e)->GetStaticMethodID(e, cDbus, "onCall", "(IJLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/Object;)V");
  onName = (*e)->GetStaticMethodID(e, cDbus, "onName", "(IZ)V");
  static const JNINativeMethod M[] = {
    {"nConnect", "(Z)J", nConnect}, {"nConnectAddress", "(Ljava/lang/String;)J", nConnectAddress}, {"nClose", "(J)V", nClose},
    {"nExportSubtree", "(JILjava/lang/String;Ljava/lang/String;)I", nExportSubtree}, {"nUnexportSubtree", "(JI)V", nUnexportSubtree},
    {"nUniqueName", "(J)Ljava/lang/String;", nUniqueName},
    {"nCall", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;I)Ljava/lang/Object;", nCall},
    {"nSubscribe", "(JILjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;)I", nSubscribe},
    {"nUnsubscribe", "(JI)V", nUnsubscribe}, {"nWatch", "(JILjava/lang/String;Z)V", nWatch},
    {"nExport", "(JILjava/lang/String;Ljava/lang/String;)I", nExport}, {"nUnexport", "(JI)V", nUnexport}, {"nReply", "(JLjava/lang/String;[Ljava/lang/Object;)V", nReply},
    {"nError", "(JLjava/lang/String;Ljava/lang/String;)V", nError},
    {"nEmit", "(JLjava/lang/String;Ljava/lang/String;Ljava/lang/String;Ljava/lang/String;[Ljava/lang/Object;)V", nEmit}};
  return (*e)->RegisterNatives(e, cDbus, M, sizeof M / sizeof *M) ? JNI_ERR : JNI_VERSION_1_6;
}
