package com.android.server.inputmethod;

import android.os.IBinder;
import android.view.inputmethod.InputMethodInfo;
import android.view.inputmethod.InputMethodSubtype;
import com.android.internal.inputmethod.IAccessibilityInputMethodSession;
import com.android.internal.inputmethod.IRemoteComputerControlInputConnection;
import com.android.internal.inputmethod.InlineSuggestionsRequestCallback;
import com.android.internal.inputmethod.InlineSuggestionsRequestInfo;
import java.util.Collections;
import java.util.List;

/**
 * InputMethodManagerInternal for the services hosted in the broker (ahl.SystemServices): the desktop's input method is no
 * Android input method, so there is none to show, switch or ask. As InputMethodManagerInternal's own no-op instance,
 * except that a request for inline autofill suggestions is answered as AutofillSuggestionsController answers it for an
 * input method without them (onInlineSuggestionsUnsupported): the autofill session then shows its dropdown.
 */
public final class AhlInputMethods extends InputMethodManagerInternal {
    @Override
    public void setInteractive(boolean interactive) {
    }

    @Override
    public void hideInputMethod(int reason,
            int originatingDisplayId) {
    }

    @Override
    public List<InputMethodInfo> getInputMethodListAsUser(int userId) {
        return Collections.emptyList();
    }

    @Override
    public List<InputMethodInfo> getEnabledInputMethodListAsUser(
            int userId) {
        return Collections.emptyList();
    }

    @Override
    public List<InputMethodSubtype> getEnabledInputMethodSubtypeListAsUser(String imiId,
            boolean allowsImplicitlyEnabledSubtypes, int userId) {
        return Collections.emptyList();
    }

    @Override
    public void onCreateInlineSuggestionsRequest(int userId,
            InlineSuggestionsRequestInfo requestInfo,
            InlineSuggestionsRequestCallback cb) {
        // AutofillSuggestionsController: the current input method does not support inline suggestions
        cb.onInlineSuggestionsUnsupported();
    }

    @Override
    public boolean switchToInputMethod(String imeId, int subtypeIndex,
            int userId) {
        return false;
    }

    @Override
    public boolean setInputMethodEnabled(String imeId, boolean enabled,
            int userId) {
        return false;
    }

    @Override
    public void setVirtualDeviceInputMethodForAllUsers(
            int deviceId, String imeId) {
    }

    @Override
    public void registerInputMethodListListener(InputMethodListListener listener) {
    }

    @Override
    public boolean transferTouchFocusToImeWindow(IBinder sourceInputToken,
            int displayId, int userId) {
        return false;
    }

    @Override
    public void reportImeControl(IBinder windowToken) {
    }

    @Override
    public void onImeParentChanged(int displayId) {
    }

    @Override
    public void removeImeSurface(int displayId) {
    }

    @Override
    public void setHasVisibleImeLayeringOverlay(boolean hasVisibleOverlay,
            int displayId) {
    }

    @Override
    public void onImeInputTargetVisibilityChanged(IBinder imeInputTarget,
            boolean visibleAndNotRemoved, int displayId) {
    }

    @Override
    public void updateImeWindowStatus(boolean disableImeIcon, int displayId) {
    }

    @Override
    public void updateShouldShowImeSwitcher(int displayId, int userId) {
    }

    @Override
    public void onSessionForAccessibilityCreated(int accessibilityConnectionId,
            IAccessibilityInputMethodSession session, int userId) {
    }

    @Override
    public void unbindAccessibilityFromCurrentClient(int accessibilityConnectionId,
            int userId) {
    }

    @Override
    public void maybeFinishStylusHandwriting() {
    }

    @Override
    public void onSwitchKeyboardLayoutShortcut(int direction, int displayId,
            IBinder targetWindowToken) {
    }

    @Override
    public IRemoteComputerControlInputConnection getComputerControlInputConnection(
            int userId,  int displayId) {
        return null;
    }
}
