package com.android.server.wm;

/**
 * What SystemActionPerformer (the global actions of accessibility services) asks of WindowManagerService: the power menu
 * and locking the screen, which on this system are the desktop session's (Host).
 */
public final class AhlGlobalActions extends WindowManagerInternal {
    public interface Host { void showPowerMenu(); void lock(); }
    private final Host host;
    public AhlGlobalActions(Host host) { this.host = host; }
    @Override public void showGlobalActions() { host.showPowerMenu(); }
    @Override public void lockNow() { host.lock(); }
}
