package io.github.jimbambuli.ahl.hello;

/** JNI test (jni/hello_jni.c): abi() registered in JNI_OnLoad, add() found by name; vulkan() (jni/hello_vk.c). */
final class Native {
    static native String abi();
    static native int add(int a, int b);
    static native String vulkan(android.view.Surface s);   // jni/hello_vk.c
}
