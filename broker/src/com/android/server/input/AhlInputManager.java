package com.android.server.input;

/**
 * What InputMethodManagerService asks of InputManagerService. Keys and pointers reach the app processes from the
 * desktop (their window layers), not through an InputDispatcher of this system: the input method's connection state is
 * nobody's concern here, keyboard layouts are the desktop's (not chosen by the input method's subtype), and no device of
 * this system was used last.
 */
public final class AhlInputManager extends InputManagerInternal {
    @Override public void notifyInputMethodConnectionActive(boolean connectionIsActive) { }
    @Override public void onInputMethodSubtypeChangedForKeyboardLayoutMapping(int userId,
            com.android.internal.inputmethod.InputMethodSubtypeHandle subtypeHandle, android.view.inputmethod.InputMethodSubtype subtype) { }
    @Override public int getLastUsedInputDeviceId() { return android.os.IInputConstants.INVALID_INPUT_DEVICE_ID; }
}
