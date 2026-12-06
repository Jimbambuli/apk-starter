package com.android.server.input;
/** Compile-time stub of services.jar's InputManagerInternal: the parts the broker implements (AhlInputManager); the stub
 *  is not in the dex. */
public abstract class InputManagerInternal {
    public boolean transferTouchGesture(android.os.IBinder fromChannelToken, android.os.IBinder toChannelToken, boolean transferEntireGesture) { throw new AbstractMethodError(); }
    public void notifyInputMethodConnectionActive(boolean connectionIsActive) { throw new AbstractMethodError(); }
    public android.view.InputChannel createInputChannel(String inputChannelName) { throw new AbstractMethodError(); }
    public void onInputMethodSubtypeChangedForKeyboardLayoutMapping(int userId, com.android.internal.inputmethod.InputMethodSubtypeHandle subtypeHandle,
            android.view.inputmethod.InputMethodSubtype subtype) { throw new AbstractMethodError(); }
    public int getLastUsedInputDeviceId() { throw new AbstractMethodError(); }
}
