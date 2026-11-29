package probe;

/** Probe a3, native bridge: load an arm64 JNI library through the host ART's NativeBridge and call into it. */
public final class Nb {
    static native String hello(int a, int b); // implemented in native/hello_arm64.c (arm64 code)

    static void run(String lib) {
        A3.log("NB loading " + lib);
        try {
            System.load(lib);
            A3.log("NB loaded");
            A3.log("NB hello(40, 2) = " + hello(40, 2));
        } catch (Throwable e) {
            A3.log("NB failed: " + e);
        }
    }
}
