package org.wegc.hello;

/** JNI test (jni/hello_jni.c): abi() registered in JNI_OnLoad, add() found by name. */
final class Native {
    static native String abi();
    static native int add(int a, int b);
}
