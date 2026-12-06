package ahl;

import android.os.IBinder;

/**
 * InputMethodManager's service ("input_method"): AOSP's InputMethodManagerService unchanged, started as SystemServer
 * starts it (InputMethodManagerService.Lifecycle), before the services that use its InputMethodManagerInternal
 * (SystemServices.local). It binds the Android input methods (InputMethodService with BIND_INPUT_METHOD) the user enabled and
 * selected (`ime enable|set`, Settings.Secure ENABLED_INPUT_METHODS, DEFAULT_INPUT_METHOD); their windows are windows
 * of their own processes' window layers. Without a selected one the desktop's input method types (java/src/ahl/WlIme:
 * text-input-v3), as the app processes' "input_method" decides (java/src/ahl/A3).
 */
final class InputMethods {
    private static IBinder binder;
    private static boolean started;
    static com.android.server.wm.AhlWindowManager wm;

    /** On SystemServer's main thread (SystemServices.local): once, the service with its LocalServices. */
    static void ensure() {
        if (started) return;
        started = true;   // its own start runs local() again
        binder = SystemServices.startHere(() -> {
            com.android.server.inputmethod.InputMethodManagerService.Lifecycle l =
                    new com.android.server.inputmethod.InputMethodManagerService.Lifecycle(SystemServices.onMain(Broker.context));
            usersInitialized(l);
            return l;
        }, android.content.Context.INPUT_METHOD_SERVICE);
    }

    /**
     * The Lifecycle's constructor loads each user's input methods on the service's I/O thread (initializeUsersAsync), which
     * on a device is done long before PHASE_ACTIVITY_MANAGER_READY. Here the boot phases follow at once, and
     * UserDataRepository.getOrCreate of both threads at the same time can hand the I/O thread a UserData it does not keep:
     * its latch is counted down unseen and systemRunning waits out SYSTEM_READY_USER_INIT_TIMEOUT (3 s). So the boot
     * phases wait for that task, as on a device.
     */
    private static void usersInitialized(com.android.server.inputmethod.InputMethodManagerService.Lifecycle l) {
        try {
            java.lang.reflect.Field f = l.getClass().getDeclaredField("mService");
            f.setAccessible(true);
            Object s = f.get(l);
            java.lang.reflect.Field io = s.getClass().getDeclaredField("mIoHandler");
            io.setAccessible(true);
            ((android.os.Handler) io.get(s)).runWithScissors(() -> { }, 0);
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }

    static IBinder start() { return SystemServices.binder(() -> binder); }

    /** Windows.IME_REQUESTED: a client's window asks to show or hide the input method */
    static void imeRequested(IBinder window, boolean visible, android.view.inputmethod.ImeTracker.Token statsToken) {
        if (wm != null) wm.imeRequested(window, visible, statsToken);
    }
}
