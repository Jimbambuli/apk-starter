package ahl;

import android.content.ComponentName;
import android.content.Intent;
import android.media.projection.IMediaProjection;
import android.media.projection.IMediaProjectionCallback;
import android.media.projection.IMediaProjectionManager;
import android.media.projection.MediaProjectionManager;
import android.os.Binder;
import android.os.IBinder;
import android.os.IInterface;
import android.os.Parcel;
import android.os.ParcelFileDescriptor;
import android.os.RemoteException;
import android.view.ContentRecordingSession;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Screen capture (MediaProjection) of AHL. AOSP's MediaProjectionManagerService decides. The place of SystemUI's
 * MediaProjectionPermissionActivity (config_mediaProjectionPermissionDialogComponent) is the desktop's ScreenCast portal: its
 * dialog lets the user pick a screen or a window, and that choice is the consent. DisplayManagerService's part for a
 * projection's virtual display (VIRTUAL_DISPLAY, from the app process's ahl.VirtualDisplays) checks the projection, sets
 * the recording session and hands the app a PipeWire connection that sees only the portal's stream (OpenPipeWireRemote);
 * the app draws it into the display's Surface (ahl.ScreenCast, the place of ContentRecorder's mirror).
 */
final class ScreenCapture {
    static final int VIRTUAL_DISPLAY = IBinder.LAST_CALL_TRANSACTION - 9;   // as ahl.ScreenCast
    static final String PORTAL = "org.freedesktop.portal.ScreenCast";
    static final int MONITOR = 1, WINDOW = 2;   // the portal's source types
    /** a projection the user consented to: its portal session and stream */
    static final class Grant { int uid; String pkg; Dbus bus; String session; long node; }
    static final Map<IBinder, Grant> GRANTS = new ConcurrentHashMap<>();
    static IMediaProjectionManager mpm;

    /** media_projection: AOSP's service, made as SystemServer does, with the app process's VIRTUAL_DISPLAY beside it */
    static IBinder service(android.content.Context ctx) {
        IBinder aosp = SystemServices.start(() -> {   // it takes WM's part when it is made
            if (com.android.server.LocalServices.getService(com.android.server.wm.WindowManagerInternal.class) == null)
                com.android.server.LocalServices.addService(com.android.server.wm.WindowManagerInternal.class, new com.android.server.wm.AhlContentRecording());
            return new com.android.server.media.projection.MediaProjectionManagerService(ctx);
        }, "media_projection");
        mpm = IMediaProjectionManager.Stub.asInterface(aosp);
        // projections can start now: the sensitive content protection follows them (after this service is registered)
        new Thread(() -> SensitiveContent.projections(ctx), "sensitive-content").start();
        // WM's ContentRecordingController: every session can be recorded, the desktop's stream is the content
        com.android.server.wm.AhlContentRecording.host = s -> true;
        return new Binder() {
            @Override public String getInterfaceDescriptor() { return "android.media.projection.IMediaProjectionManager"; }
            @Override public IInterface queryLocalInterface(String d) { return aosp.queryLocalInterface(d); }
            @Override protected boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
                if (code != VIRTUAL_DISPLAY) return aosp.transact(code, d, r, f);
                d.enforceInterface("android.media.projection.IMediaProjectionManager");
                IMediaProjection p = IMediaProjection.Stub.asInterface(d.readStrongBinder());
                int flags = d.readInt(), displayId = d.readInt(), mirror = d.readInt();
                try { virtualDisplay(p, flags, displayId, mirror, Binder.getCallingUid(), r); }
                catch (SecurityException | IllegalStateException e) { r.writeException(e); }
                return true;
            }
        };
    }

    /** DisplayManagerService.createVirtualDisplayInternal, the projection's part, for display displayId of the caller: reply
     *  0 (no recording: the app releases the display) or 1, the flags, the stream's node and the PipeWire connection (null while
     *  the user reviews a reused consent) */
    private static void virtualDisplay(IMediaProjection p, int flags, int displayId, int mirror, int uid, Parcel r) throws RemoteException {
        Grant g = p == null ? null : GRANTS.get(p.asBinder());
        boolean waiting = false;
        long id = Binder.clearCallingIdentity();
        try {
            if (g == null || g.uid != uid || !mpm.isCurrentProjection(p)) throw new SecurityException("Cannot create VirtualDisplay with non-current MediaProjection");
            if (!p.isValid()) {   // reusing the token: MediaProjectionManagerService throws or asks the user again
                mpm.requestConsentForInvalidProjection(p);
                waiting = true;
            }
            flags = p.applyVirtualDisplayFlags(flags);
            if ((flags & android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_AUTO_MIRROR) != 0 && !p.canProjectVideo())
                throw new SecurityException("Requires ADD_MIRROR_DISPLAY, CAPTURE_VIDEO_OUTPUT or CAPTURE_SECURE_VIDEO_OUTPUT permission, or an appropriate MediaProjection token in order to create a screen sharing virtual display.");
            if ((flags & android.hardware.display.DisplayManager.VIRTUAL_DISPLAY_FLAG_SECURE) != 0 && !p.canProjectSecureVideo())
                throw new SecurityException("Requires CAPTURE_SECURE_VIDEO_OUTPUT or an appropriate MediaProjection token to create a secure virtual display.");
            ContentRecordingSession s = p.getLaunchCookie() == null ? ContentRecordingSession.createDisplaySession(mirror)
                    : ContentRecordingSession.createTaskSession(p.getLaunchCookie().binder, p.getTaskId());
            s.setVirtualDisplayId(displayId);
            s.setWaitingForConsent(waiting);
            if (!mpm.setContentRecordingSession(s, p)) { r.writeNoException(); r.writeInt(0); return; }
            p.notifyVirtualDisplayCreated(displayId);
            ParcelFileDescriptor fd = null;
            if (!waiting) {
                try { fd = ParcelFileDescriptor.adoptFd((Integer) g.bus.call(Portal.NAME, Portal.PATH, PORTAL, "OpenPipeWireRemote", "oa{sv}", new Object[] {g.session, new HashMap<String, Object>()})[0]); }
                catch (Dbus.Error e) { D.log("broker: screen cast: " + e); p.stop(android.media.projection.StopReason.STOP_ERROR); r.writeNoException(); r.writeInt(0); return; }
            }
            D.log("broker: screen cast to display " + displayId + " of " + g.pkg + ", node " + g.node + (waiting ? ", waiting for consent" : ""));
            r.writeNoException();
            r.writeInt(1); r.writeInt(flags); r.writeInt((int) g.node);
            r.writeTypedObject(fd, android.os.Parcelable.PARCELABLE_WRITE_RETURN_VALUE);
        } finally { Binder.restoreCallingIdentity(id); }
    }

    /** Am.startActivityAs: the consent dialog's component; false: another */
    static boolean consent(int uid, String callingPackage, Intent intent, IBinder resultTo, String resultWho, int requestCode) {
        ComponentName dialog = ComponentName.unflattenFromString(android.content.res.Resources.getSystem().getString(com.android.internal.R.string.config_mediaProjectionPermissionDialogComponent));
        if (intent.getComponent() == null || !intent.getComponent().equals(dialog)) return false;
        boolean review = intent.getBooleanExtra(IMediaProjectionManager.EXTRA_USER_REVIEW_GRANTED_CONSENT, false);
        String pkg = callingPackage;
        if (resultTo == null) {   // started without a result: only the system may, for a package reusing its consent
            pkg = uid == android.os.Process.SYSTEM_UID ? intent.getStringExtra(IMediaProjectionManager.EXTRA_PACKAGE_REUSING_GRANTED_CONSENT) : null;
            if (pkg == null) return true;
        }
        Pm.Pkg k = Broker.pm.byName.get(pkg);
        if (k == null) { if (resultTo != null) Am.Acc.sendResult(resultTo, resultWho, requestCode, uid, "screen capture", android.app.Activity.RESULT_CANCELED, null); return true; }
        android.media.projection.MediaProjectionConfig config = intent.getParcelableExtra(MediaProjectionManager.EXTRA_MEDIA_PROJECTION_CONFIG, android.media.projection.MediaProjectionConfig.class);
        int types = config != null && config.getRegionToCapture() == android.media.projection.MediaProjectionConfig.CAPTURE_REGION_FIXED_DISPLAY ? MONITOR : MONITOR | WINDOW;
        android.app.ActivityOptions.LaunchCookie cookie = intent.getParcelableExtra(MediaProjectionManager.EXTRA_LAUNCH_COOKIE, android.app.ActivityOptions.LaunchCookie.class);
        String p = pkg;
        int appUid = k.uid;
        D.log("broker: screen capture of " + pkg + (review ? " (review)" : "") + ": the desktop's dialog");
        Dbus.EXEC.execute(() -> pick(appUid, p, types, (code, g) -> {
            IMediaProjection proj = null;
            long id = Binder.clearCallingIdentity();
            try {
                if (code == 0) {
                    proj = mpm.createProjection(appUid, p, MediaProjectionManager.TYPE_SCREEN_CAPTURE, false, android.view.Display.DEFAULT_DISPLAY);
                    if (cookie != null) proj.setLaunchCookie(cookie);
                    GRANTS.put(proj.asBinder(), g);
                    IBinder b = proj.asBinder();
                    proj.registerCallback(new IMediaProjectionCallback.Stub() {   // the projection ends: so does the portal's session
                        @Override public void onStop() { end(b); }
                        @Override public void onCapturedContentResize(int w, int h) { }
                        @Override public void onCapturedContentVisibilityChanged(boolean visible) { }
                    });
                } else if (g != null) close(g);
                if (review) mpm.setUserReviewGrantedConsentResult(code == 0 ? ContentRecordingSession.RECORD_CONTENT_DISPLAY : -1 /* RECORD_CANCEL */, proj);
            } catch (RemoteException e) { D.log("broker: screen capture: " + e); }
            finally { Binder.restoreCallingIdentity(id); }
            D.log("broker: screen capture of " + p + (code == 0 ? " granted, node " + g.node : " not granted (" + code + ")"));
            if (resultTo != null) Am.Acc.sendResult(resultTo, resultWho, requestCode, android.os.Process.SYSTEM_UID, "screen capture",
                    proj != null ? android.app.Activity.RESULT_OK : android.app.Activity.RESULT_CANCELED,
                    proj != null ? new Intent().putExtra(MediaProjectionManager.EXTRA_MEDIA_PROJECTION, proj.asBinder()) : null);
        }));
        return true;
    }

    interface Picked { void on(long code, Grant g); }   // 0: a source; otherwise the portal's response (1 the user said no)
    /** the portal: CreateSession, SelectSources (types, one source), Start (the desktop's dialog), on the "dbus" thread */
    @SuppressWarnings("unchecked")
    private static void pick(int uid, String pkg, int types, Picked done) {
        Grant g = new Grant();
        g.uid = uid; g.pkg = pkg;
        try {
            g.bus = Dbus.session();
            Map<String, Object> o = new HashMap<>();
            o.put("session_handle_token", "ahl" + android.os.SystemClock.elapsedRealtimeNanos());
            Portal.request(g.bus, PORTAL, "CreateSession", "a{sv}", new Object[0], o, (c, res) -> {
                if (c != 0) { done.on(c, g); return; }
                g.session = (String) res.get("session_handle");
                g.bus.subscribe(Portal.NAME, g.session, "org.freedesktop.portal.Session", "Closed", (path, i, m, a) -> closed(g));   // the desktop ended it
                Map<String, Object> s = new HashMap<>();
                s.put("types", new Dbus.Var("u", (long) types));
                s.put("multiple", false);
                Portal.request(g.bus, PORTAL, "SelectSources", "oa{sv}", new Object[] {g.session}, s, (c2, res2) -> {
                    if (c2 != 0) { done.on(c2, g); return; }
                    Portal.request(g.bus, PORTAL, "Start", "osa{sv}", new Object[] {g.session, ""}, (c3, res3) -> {
                        List<Object> streams = c3 == 0 ? (List<Object>) res3.get("streams") : null;
                        if (streams == null || streams.isEmpty()) { done.on(c3 != 0 ? c3 : 2, g); return; }
                        g.node = ((Number) ((Object[]) streams.get(0))[0]).longValue();
                        done.on(0, g);
                    });
                });
            });
        } catch (Throwable e) { D.log("broker: screen capture: no portal: " + e); done.on(2, g); }
    }
    /** the session closed by the desktop: the projection ends (as stopping it from the status bar) */
    private static void closed(Grant g) {
        for (Map.Entry<IBinder, Grant> e : GRANTS.entrySet()) if (e.getValue() == g) {
            D.log("broker: screen capture of " + g.pkg + " ended by the desktop");
            try { IMediaProjection.Stub.asInterface(e.getKey()).stop(android.media.projection.StopReason.STOP_TARGET_REMOVED); } catch (RemoteException x) { }
        }
    }
    private static void end(IBinder projection) {
        Grant g = GRANTS.remove(projection);
        if (g != null) Dbus.EXEC.execute(() -> close(g));
    }
    private static void close(Grant g) {
        if (g.session != null) try { g.bus.call(Portal.NAME, g.session, "org.freedesktop.portal.Session", "Close", "", new Object[0]); } catch (Dbus.Error e) { }
        g.bus.close();
    }
}
