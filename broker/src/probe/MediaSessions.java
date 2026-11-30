package probe;

import android.Manifest;
import android.app.PendingIntent;
import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ParceledListSlice;
import android.media.AudioAttributes;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.Rating;
import android.media.session.*;
import android.net.Uri;
import android.os.*;
import android.view.KeyEvent;
import java.util.*;

/**
 * MediaSessionService ("media_session") as AOSP's MediaSessionService and MediaSessionRecord: sessions and their
 * controllers, callbacks, and media keys to the session that plays (else the last active one, else its media button
 * receiver). Each active session is a player of the desktop (Mpris). Not built: session policies, remote volume,
 * Session2 tokens, the priority list of notification listeners (getSessions needs MEDIA_CONTENT_CONTROL).
 */
final class MediaSessions extends ISessionManager.Stub {
    static MediaSessions self;
    final List<Rec> all = new ArrayList<>();        // most recently active or playing first
    final List<IActiveSessionsListener> listeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    int seq;

    MediaSessions() { self = this; }

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }

    static final class Rec implements IBinder.DeathRecipient {
        final int uid, pid;
        final String pkg, tag;
        final ISessionCallback cb;
        final Bundle info;
        final S session = new S(this);
        final C controller = new C(this);
        final List<Object[]> callbacks = new java.util.concurrent.CopyOnWriteArrayList<>();   // {package, ISessionControllerCallback}
        boolean active, destroyed;
        long flags;
        MediaMetadata metadata;
        PlaybackState state;
        List<MediaSession.QueueItem> queue;
        CharSequence queueTitle;
        Bundle extras;
        int ratingType;
        PendingIntent launch, mbr;
        ComponentName mbrComponent;
        AudioAttributes attrs = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        int remoteControl, remoteMax, remoteCurrent; String remoteId; boolean remote;
        Mpris mpris;
        Rec(int uid, int pid, String pkg, String tag, ISessionCallback cb, Bundle info) {
            this.uid = uid; this.pid = pid; this.pkg = pkg; this.tag = tag; this.cb = cb; this.info = info;
        }
        boolean playing() { return state != null && state.isActive(); }
        interface Ev { void to(ISessionControllerCallback c) throws RemoteException; }
        void notify(Ev e) {
            for (Object[] c : callbacks) try { e.to((ISessionControllerCallback) c[1]); } catch (RemoteException x) { callbacks.remove(c); }
        }
        MediaController.PlaybackInfo volume() {
            if (remote) return new MediaController.PlaybackInfo(MediaController.PlaybackInfo.PLAYBACK_TYPE_REMOTE, remoteControl, remoteMax, remoteCurrent, attrs, remoteId);
            Audio a = (Audio) Broker.SERVICES.get("audio");
            int s = stream(), max, cur;
            max = a.getStreamMaxVolume(s); cur = a.getStreamVolume(s);
            return new MediaController.PlaybackInfo(MediaController.PlaybackInfo.PLAYBACK_TYPE_LOCAL, android.media.VolumeProvider.VOLUME_CONTROL_ABSOLUTE, max, cur, attrs, null);
        }
        int stream() {   // AudioAttributes.toLegacyStreamType (its strategies are native)
            switch (attrs.getUsage()) {
                case AudioAttributes.USAGE_VOICE_COMMUNICATION: return AudioManager.STREAM_VOICE_CALL;
                case AudioAttributes.USAGE_ALARM: return AudioManager.STREAM_ALARM;
                case AudioAttributes.USAGE_NOTIFICATION_RINGTONE: return AudioManager.STREAM_RING;
                case AudioAttributes.USAGE_NOTIFICATION: case AudioAttributes.USAGE_NOTIFICATION_EVENT: return AudioManager.STREAM_NOTIFICATION;
                default: return AudioManager.STREAM_MUSIC;
            }
        }
        boolean mediaButton(String by, int bpid, int buid, boolean system, KeyEvent ke) {
            Intent i = new Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, ke);
            try {
                if (system) cb.onMediaButton(by, bpid, buid, i, ++self.seq, null); else cb.onMediaButtonFromController(by, bpid, buid, i);
                return true;
            } catch (RemoteException e) { return false; }
        }
        @Override public void binderDied() { destroy(); }
        void destroy() {
            if (destroyed) return;
            destroyed = true; active = false;
            self.changed(this);
            notify(ISessionControllerCallback::onSessionDestroyed);
            D.log("broker: media session " + pkg + "/" + tag + " destroyed");
        }
    }

    /** MediaSessionService.onSessionActiveStateChanged/onSessionPlaybackStateChanged: order, listeners, the desktop's players. */
    void changed(Rec r) {
        synchronized (all) {
            boolean had = all.remove(r);
            if (!r.destroyed) { if (r.playing() || !had) all.add(0, r); else all.add(r); }
        }
        Dbus.EXEC.execute(() -> Mpris.update(r));
    }
    void listChanged() {
        List<MediaSession.Token> t = tokens();
        for (IActiveSessionsListener l : listeners) try { l.onActiveSessionsChanged(t); } catch (RemoteException e) { listeners.remove(l); }
    }
    List<MediaSession.Token> tokens() {
        List<MediaSession.Token> t = new ArrayList<>();
        synchronized (all) { for (Rec r : all) if (r.active) t.add(new MediaSession.Token(r.uid, r.controller)); }
        return t;
    }
    /** MediaSessionStack.getMediaButtonSession: a playing session, else the most recent one that handles media buttons. */
    Rec mediaButtonSession() {
        synchronized (all) {
            for (Rec r : all) if (r.active && r.playing()) return r;
            for (Rec r : all) if (r.active && r.state != null) return r;
            for (Rec r : all) if (r.mbr != null || r.mbrComponent != null) return r;
        }
        return null;
    }

    static void enforcePackage(String pkg) {
        if (Broker.appOps.checkPackage(Binder.getCallingUid(), pkg) != android.app.AppOpsManager.MODE_ALLOWED)
            throw new IllegalArgumentException("packageName does not belong to the calling uid: pkg=" + pkg + ", uid=" + Binder.getCallingUid());
    }
    static void enforceControl() {
        if (Am.checkComponentPermission(Manifest.permission.MEDIA_CONTENT_CONTROL, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != PackageManager.PERMISSION_GRANTED)
            throw new SecurityException("Missing permission to control media.");
    }

    public ISession createSession(String pkg, ISessionCallback cb, String tag, Bundle info, int user) throws RemoteException {
        Broker.who("media_session.createSession");
        enforcePackage(pkg);
        if (cb == null) throw new IllegalArgumentException("Controller callback cannot be null");
        Rec r = new Rec(Binder.getCallingUid(), Binder.getCallingPid(), pkg, tag, cb, info);
        cb.asBinder().linkToDeath(r, 0);
        synchronized (all) { all.add(0, r); }
        D.log("broker: media session " + pkg + "/" + tag);
        return r.session;
    }
    public List<MediaSession.Token> getSessions(ComponentName c, int user) { enforceControl(); return tokens(); }
    public void addSessionsListener(IActiveSessionsListener l, ComponentName c, int user) { enforceControl(); listeners.add(l); }
    public void removeSessionsListener(IActiveSessionsListener l) { listeners.removeIf(x -> x.asBinder() == l.asBinder()); }
    public MediaSession.Token getMediaKeyEventSession(String pkg) { enforceControl(); Rec r = mediaButtonSession(); return r == null ? null : new MediaSession.Token(r.uid, r.controller); }
    public String getMediaKeyEventSessionPackageName(String pkg) { enforceControl(); Rec r = mediaButtonSession(); return r == null ? "" : r.pkg; }
    public boolean isGlobalPriorityActive() { return false; }
    public boolean isTrusted(String pkg, int pid, int uid) {
        return Am.checkComponentPermission(Manifest.permission.MEDIA_CONTENT_CONTROL, pid, uid, 0, -1, true) == PackageManager.PERMISSION_GRANTED;
    }
    public void dispatchMediaKeyEvent(String pkg, boolean asSystem, KeyEvent e, boolean wakeLock) {
        if (e == null || !KeyEvent.isMediaSessionKey(e.getKeyCode())) return;
        int uid = Binder.getCallingUid(), pid = Binder.getCallingPid();
        long id = Binder.clearCallingIdentity();
        try { dispatch(pkg, pid, uid, e); } finally { Binder.restoreCallingIdentity(id); }
    }
    void dispatch(String pkg, int pid, int uid, KeyEvent e) {
        Rec r = mediaButtonSession();
        D.log("broker: media key " + KeyEvent.keyCodeToString(e.getKeyCode()) + " " + (e.getAction() == KeyEvent.ACTION_DOWN ? "down" : "up") + " -> " + (r == null ? "no session" : r.pkg));
        if (r == null) return;
        if (r.active) { r.mediaButton(pkg, pid, uid, true, e); return; }
        Intent i = new Intent(Intent.ACTION_MEDIA_BUTTON).putExtra(Intent.EXTRA_KEY_EVENT, e);
        try {
            if (r.mbr != null) r.mbr.send(android.app.ActivityThread.currentApplication(), 0, i);
            else android.app.ActivityThread.currentApplication().sendBroadcastAsUser(i.setComponent(r.mbrComponent), UserHandle.SYSTEM);
        } catch (PendingIntent.CanceledException x) { D.log("broker: media button receiver: " + x); }
    }
    public boolean dispatchMediaKeyEventToSessionAsSystemService(String pkg, KeyEvent e, MediaSession.Token t) {
        for (Rec r : all) if (r.controller == t.getBinder().asBinder()) return r.mediaButton(pkg, Binder.getCallingPid(), Binder.getCallingUid(), true, e);
        return false;
    }
    /** The desktop owns the volume keys; an app's own one adjusts the stream (AudioService). */
    public void dispatchVolumeKeyEvent(String pkg, String op, boolean asSystem, KeyEvent e, int stream, boolean musicOnly) {
        if (e.getAction() != KeyEvent.ACTION_DOWN) return;
        int dir = e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_UP ? AudioManager.ADJUST_RAISE : e.getKeyCode() == KeyEvent.KEYCODE_VOLUME_DOWN ? AudioManager.ADJUST_LOWER : AudioManager.ADJUST_TOGGLE_MUTE;
        dispatchAdjustVolume(pkg, op, stream, dir, AudioManager.FLAG_SHOW_UI);
    }
    public void dispatchAdjustVolume(String pkg, String op, int stream, int dir, int flags) {
        adjust(op, stream == AudioManager.USE_DEFAULT_STREAM_TYPE ? AudioManager.STREAM_MUSIC : stream, dir, flags);
    }
    static void adjust(String op, int stream, int dir, int flags) {
        try { ((Audio) Broker.SERVICES.get("audio")).adjustStreamVolume(stream, dir, flags, op); }
        catch (RuntimeException | AbstractMethodError e) { D.log("broker: media volume: " + e); }
    }

    /** The app's side (MediaSessionRecord.SessionStub). */
    static final class S extends ISession.Stub {
        final Rec r;
        S(Rec r) { this.r = r; }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public void sendEvent(String event, Bundle data) { r.notify(c -> c.onEvent(event, data)); }
        public ISessionController getController() { return r.controller; }
        public void setFlags(int f) { r.flags = f; }
        public void setActive(boolean a) {
            if (r.active == a) return;
            r.active = a;
            D.log("broker: media session " + r.pkg + "/" + r.tag + (a ? " active" : " inactive"));
            self.changed(r);
            self.listChanged();
        }
        public void setMediaButtonReceiver(PendingIntent pi) { r.mbr = pi; }
        public void setMediaButtonBroadcastReceiver(ComponentName c) { r.mbrComponent = c; }
        public void setLaunchPendingIntent(PendingIntent pi) { r.launch = pi; }
        public void destroySession() { r.destroy(); self.listChanged(); }
        public void setMetadata(MediaMetadata m, long duration, String description) {
            r.metadata = m;
            r.notify(c -> c.onMetadataChanged(m));
            self.changed(r);
        }
        public void setPlaybackState(PlaybackState s) {
            boolean was = r.playing();
            r.state = s;
            r.notify(c -> c.onPlaybackStateChanged(s));
            if (was != r.playing()) D.log("broker: media session " + r.pkg + (r.playing() ? " plays" : " does not play"));
            self.changed(r);
        }
        public void resetQueue() { r.queue = null; r.notify(c -> c.onQueueChanged(null)); }
        public IBinder getBinderForSetQueue() {
            return new ParcelableListBinder<>(MediaSession.QueueItem.class, l -> { r.queue = l; r.notify(c -> c.onQueueChanged(new ParceledListSlice<>(l))); });
        }
        public void setQueueTitle(CharSequence t) { r.queueTitle = t; r.notify(c -> c.onQueueTitleChanged(t)); }
        public void setExtras(Bundle e) { r.extras = e == null ? null : new Bundle(e); r.notify(c -> c.onExtrasChanged(e)); }
        public void setRatingType(int t) { r.ratingType = t; }
        public void setPlaybackToLocal(AudioAttributes a) { r.remote = false; r.attrs = a; volumeChanged(); }
        public void setPlaybackToRemote(int control, int max, String id) { r.remote = true; r.remoteControl = control; r.remoteMax = max; r.remoteId = id; volumeChanged(); }
        public void setCurrentVolume(int v) { r.remoteCurrent = v; volumeChanged(); }
        void volumeChanged() { MediaController.PlaybackInfo i = r.volume(); r.notify(c -> c.onVolumeInfoChanged(i)); }
    }

    /** A controller's side (MediaSessionRecord.ControllerStub); every command carries who asked. */
    static final class C extends ISessionController.Stub {
        final Rec r;
        C(Rec r) { this.r = r; }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static int pid() { return Binder.getCallingPid(); }
        static int uid() { return Binder.getCallingUid(); }
        public void sendCommand(String p, String command, Bundle args, ResultReceiver cb) throws RemoteException { r.cb.onCommand(p, pid(), uid(), command, args, cb); }
        public boolean sendMediaButton(String p, KeyEvent e) { return r.mediaButton(p, pid(), uid(), false, e); }
        public void registerCallback(String p, ISessionControllerCallback cb) throws RemoteException {
            if (r.destroyed) { cb.onSessionDestroyed(); return; }
            for (Object[] c : r.callbacks) if (((ISessionControllerCallback) c[1]).asBinder() == cb.asBinder()) return;
            r.callbacks.add(new Object[] {p, cb});
        }
        public void unregisterCallback(ISessionControllerCallback cb) { r.callbacks.removeIf(c -> ((ISessionControllerCallback) c[1]).asBinder() == cb.asBinder()); }
        public String getPackageName() { return r.pkg; }
        public String getTag() { return r.tag; }
        public Bundle getSessionInfo() { return r.info; }
        public PendingIntent getLaunchPendingIntent() { return r.launch; }
        public long getFlags() { return r.flags; }
        public MediaController.PlaybackInfo getVolumeAttributes() { return r.volume(); }
        public void adjustVolume(String p, String op, int dir, int flags) throws RemoteException {
            if (r.remote) r.cb.onAdjustVolume(p, pid(), uid(), dir); else adjust(op, r.stream(), dir, flags);
        }
        public void setVolumeTo(String p, String op, int v, int flags) throws RemoteException {
            if (r.remote) r.cb.onSetVolumeTo(p, pid(), uid(), v);
            else ((Audio) Broker.SERVICES.get("audio")).setStreamVolume(r.stream(), v, flags, op);
        }
        public void prepare(String p) throws RemoteException { r.cb.onPrepare(p, pid(), uid()); }
        public void prepareFromMediaId(String p, String id, Bundle x) throws RemoteException { r.cb.onPrepareFromMediaId(p, pid(), uid(), id, x); }
        public void prepareFromSearch(String p, String s, Bundle x) throws RemoteException { r.cb.onPrepareFromSearch(p, pid(), uid(), s, x); }
        public void prepareFromUri(String p, Uri u, Bundle x) throws RemoteException { r.cb.onPrepareFromUri(p, pid(), uid(), u, x); }
        public void play(String p) throws RemoteException { r.cb.onPlay(p, pid(), uid()); }
        public void playFromMediaId(String p, String id, Bundle x) throws RemoteException { r.cb.onPlayFromMediaId(p, pid(), uid(), id, x); }
        public void playFromSearch(String p, String s, Bundle x) throws RemoteException { r.cb.onPlayFromSearch(p, pid(), uid(), s, x); }
        public void playFromUri(String p, Uri u, Bundle x) throws RemoteException { r.cb.onPlayFromUri(p, pid(), uid(), u, x); }
        public void skipToQueueItem(String p, long id) throws RemoteException { r.cb.onSkipToTrack(p, pid(), uid(), id); }
        public void pause(String p) throws RemoteException { r.cb.onPause(p, pid(), uid()); }
        public void stop(String p) throws RemoteException { r.cb.onStop(p, pid(), uid()); }
        public void next(String p) throws RemoteException { r.cb.onNext(p, pid(), uid()); }
        public void previous(String p) throws RemoteException { r.cb.onPrevious(p, pid(), uid()); }
        public void fastForward(String p) throws RemoteException { r.cb.onFastForward(p, pid(), uid()); }
        public void rewind(String p) throws RemoteException { r.cb.onRewind(p, pid(), uid()); }
        public void seekTo(String p, long pos) throws RemoteException { r.cb.onSeekTo(p, pid(), uid(), pos); }
        public void rate(String p, Rating x) throws RemoteException { r.cb.onRate(p, pid(), uid(), x); }
        public void setPlaybackSpeed(String p, float s) throws RemoteException { r.cb.onSetPlaybackSpeed(p, pid(), uid(), s); }
        public void sendCustomAction(String p, String a, Bundle x) throws RemoteException { r.cb.onCustomAction(p, pid(), uid(), a, x); }
        public MediaMetadata getMetadata() { return r.metadata; }
        public PlaybackState getPlaybackState() { return r.state; }
        public ParceledListSlice getQueue() { return r.queue == null ? null : new ParceledListSlice<>(r.queue); }
        public CharSequence getQueueTitle() { return r.queueTitle; }
        public Bundle getExtras() { return r.extras; }
        public int getRatingType() { return r.ratingType; }
    }
}
