package probe;

/**
 * Methods of the app-local stand-ins (A3.StandIn: window, display, input, input_method, clipboard and their sub-interfaces;
 * WindowLayer: session) for which the Java default (0, false, null, empty list, nothing done) is the right answer, with
 * why. Any other method without an answer of its own is UNIMPLEMENTED (A3.unknown). Not here on purpose, because their
 * default would be wrong: window.exitKeyguardSecurely (a callback is due), window.getPreferredOptionsPanelGravity,
 * window.getSupportedDisplayHashAlgorithms (an array), window.watchRotation,
 * display.getHdrConversionMode, display.getHighestHdrSdrRatio, display.getBrightness, input.getKeyCodeForKeyLocation,
 * input_method stylus handwriting calls with a callback.
 */
final class StandInDefaults {
    static final java.util.Set<String> OK = new java.util.HashSet<>(java.util.Arrays.asList(
        // the desktop has no navigation bar, no lock screen, no system bars to show or hide, no strict mode flash
        "window.hasNavigationBar", "window.isKeyguardLocked", "window.isKeyguardSecure", "window.addKeyguardLockedStateListener",
        "window.removeKeyguardLockedStateListener", "window.showStrictModeViolation", "window.getWindowInsets",
        "session.updateRequestedVisibleTypes", "session.setOnBackInvokedCallbackInfo",
        // touch mode: a desktop with a pointer is not in touch mode; each window keeps its own (ViewRootImpl)
        "window.isInTouchMode", "window.setInTouchMode", "window.setInTouchModeOnAllDisplays",
        // input is applied in the process as it comes (no input transactions of SurfaceFlinger to wait for)
        "window.syncInputTransactions",
        // no display areas: a window context keeps its display's configuration
        "window.attachWindowContextToDisplayArea", "window.attachWindowContextToDisplayContent", "window.detachWindowContext",
        // no display hashes are made here, so none is verified
        "window.verifyDisplayHash",
        // one sRGB display without wide gamut, mode switching or a topology of several displays
        "display.getPreferredWideGamutColorSpaceId", "display.getRefreshRateSwitchingType", "display.getDisplayTopology",
        "display.setRefreshRateSwitchingType", "display.setShouldAlwaysRespectAppRequestedMode",
        // input events: the default velocity tracker strategy; no USI stylus; events are not signed here, so none verifies
        "input.getVelocityTrackerStrategy", "input.getHostUsiVersionFromDisplayConfig", "input.verifyInputEvent",
        // no Android input method: the desktop's (text-input-v3, WlIme) serves the process; no IME tracking, no picker
        "input_method.addClient", "input_method.getInputMethodList", "input_method.getInputMethodListLegacy",
        "input_method.getEnabledInputMethodList", "input_method.getEnabledInputMethodListLegacy",
        "input_method.getEnabledInputMethodSubtypeList", "input_method.getCurrentInputMethodSubtype",
        "input_method.getLastInputMethodSubtype", "input_method.getCurrentInputMethodInfoAsUser",
        "input_method.showInputMethodPickerFromClient", "input_method.setAdditionalInputMethodSubtypes",
        "input_method.setExplicitlyEnabledInputMethodSubtypes", "input_method/getImeTrackerService.onStart",
        "input_method/getImeTrackerService.onProgress", "session.notifyImeWindowVisibilityChangedFromClient",
        // no stylus handwriting
        "input_method.acceptStylusHandwritingDelegation", "input_method.prepareStylusHandwritingDelegation",
        "input_method.startStylusHandwriting",
        // the window is not panned for a rectangle, holds no draw wake lock, has no window id for focus observers
        "session.onRectangleOnScreenRequested", "session.pokeDrawLock", "session.getWindowId",
        // no system drag and drop between windows yet: nothing to cancel, nothing dropped
        "session.cancelDragAndDrop", "session.dropForAccessibility",
        // no wallpaper
        "session.sendWallpaperCommand", "session.setWallpaperPosition", "session.setShouldZoomOutWallpaper",
        // open, the default stands for now: events injected into the own windows (CTS groundwork round: Instrumentation
        // key and touch events) are not delivered (false: not injected); the local keyboard reports no keys to hasKeys
        "input.injectInputEventToTarget", "input.hasKeys"));
}
