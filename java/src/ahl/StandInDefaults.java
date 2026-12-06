package ahl;

/**
 * Methods of the app-local stand-ins (A3.StandIn: window, display, input, input_method, clipboard and their sub-interfaces;
 * WindowLayer: session) for which the Java default (0, false, null, empty list, nothing done) is the right answer, with
 * why. Any other method without an answer of its own is UNIMPLEMENTED (A3.unknown). Not here on purpose, because their
 * default would be wrong: window.getSupportedDisplayHashAlgorithms (an array), display.getHdrConversionMode,
 * input.getKeyCodeForKeyLocation, input_method stylus handwriting calls with a callback.
 */
final class StandInDefaults {
    static final java.util.Set<String> OK = new java.util.HashSet<>(java.util.Arrays.asList(
        // the desktop has no navigation bar, no lock screen, no system bars to show or hide, no strict mode flash
        "window.hasNavigationBar", "window.isKeyguardLocked", "window.isKeyguardSecure", "window.addKeyguardLockedStateListener",
        "window.removeKeyguardLockedStateListener", "window.showStrictModeViolation", "window.getWindowInsets",
        // ... so the lock screen an app keeps away (KeyguardManager.KeyguardLock) is never there: nothing to disable or re-enable
        "window.disableKeyguard", "window.reenableKeyguard",
        "session.updateRequestedVisibleTypes", "session.setOnBackInvokedCallbackInfo",
        // touch mode: a desktop with a pointer is not in touch mode; each window keeps its own (ViewRootImpl)
        "window.isInTouchMode", "window.setInTouchMode", "window.setInTouchModeOnAllDisplays",
        // no cross-window blur: BlurController enables it only with ro.surface_flinger.supports_background_blur (not set:
        // no SurfaceFlinger), so registering answers false and the state never changes
        "window.registerCrossWindowBlurEnabledListener", "window.unregisterCrossWindowBlurEnabledListener",
        // Session.outOfMemory: WMS reclaims leaked surfaces of other windows; each process here owns its windows' surfaces
        // alone, so nothing is reclaimed (false: ViewRootImpl then ends its process, as there)
        "session.outOfMemory",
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
        "input_method/getImeTrackerService.onProgress", "input_method/getImeTrackerService.onFailed", "input_method/getImeTrackerService.onCancelled",
        "input_method/getImeTrackerService.onShown", "input_method/getImeTrackerService.onHidden", "input_method/getImeTrackerService.onDispatched",
        "session.notifyImeWindowVisibilityChangedFromClient",
        "input_method.getInputMethodWindowVisibleHeight", "input_method.reportPerceptible", "input_method.removeImeSurfaceFromWindow",
        "input_method.isImeTraceEnabled",
        // no stylus handwriting
        "input_method.acceptStylusHandwritingDelegation", "input_method.prepareStylusHandwritingDelegation",
        "input_method.startStylusHandwriting", "input_method.isStylusHandwritingAvailableAsUser",
        // the window is not panned for a rectangle, holds no draw wake lock, has no window id for focus observers
        "session.onRectangleOnScreenRequested", "session.pokeDrawLock", "session.getWindowId",
        // drags (W10, Dnd): a drag is not cancelled from the app (it ends at the drop), none is dropped for accessibility
        "session.dropForAccessibility",
        "session.dragRecipientEntered", "session.dragRecipientExited",
        // no wallpaper
        "session.sendWallpaperCommand", "session.setWallpaperPosition", "session.setShouldZoomOutWallpaper",
        "session.setWallpaperZoomOut", "session.setWallpaperDisplayOffset",
        // reports for system gestures, picture-in-picture keep-clear areas, insets of system windows and their animation,
        // touch regions of the system's window list: there are none of these here, the window layer takes input itself
        "session.reportSystemGestureExclusionChanged", "session.reportDecorViewGestureInterceptionChanged",
        "session.reportKeepClearAreasChanged", "session.setInsets", "session.updateAnimatingTypes",
        "session.updateTapExcludeRegion", "session.clearTouchableRegion", "session.updateInputChannel",
        // the desktop moves windows and keeps focus; a draw is never cancelled by the system
        "session.startMovingTask", "session.finishMovingTask", "session.moveFocusToAdjacentWindow", "session.cancelDraw",
        // the local keyboard reports no keys to hasKeys
        "input.hasKeys"));
}
