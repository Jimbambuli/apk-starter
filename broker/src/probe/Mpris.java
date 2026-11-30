package probe;

import android.graphics.Bitmap;
import android.media.MediaMetadata;
import android.media.session.PlaybackState;
import android.os.SystemClock;
import java.io.File;
import java.util.*;

/**
 * An active media session as a player of the desktop: org.mpris.MediaPlayer2 on the session bus, one connection and name
 * per session (the desktop's media keys and player controls go through it). Commands reach the session as from the
 * system (uid 1000). All of it on the "dbus" thread.
 */
final class Mpris {
    static final String PATH = "/org/mpris/MediaPlayer2", ROOT = "org.mpris.MediaPlayer2", PLAYER = ROOT + ".Player", TRACK = "/org/mpris/MediaPlayer2/track/";
    static final String XML = "<node><interface name='" + ROOT + "'><method name='Raise'/><method name='Quit'/>"
            + props("CanQuit b CanRaise b HasTrackList b Identity s DesktopEntry s SupportedUriSchemes as SupportedMimeTypes as", "read")
            + "</interface><interface name='" + PLAYER + "'><method name='Next'/><method name='Previous'/><method name='Pause'/><method name='PlayPause'/><method name='Stop'/><method name='Play'/>"
            + "<method name='Seek'><arg type='x' direction='in'/></method><method name='SetPosition'><arg type='o' direction='in'/><arg type='x' direction='in'/></method>"
            + "<method name='OpenUri'><arg type='s' direction='in'/></method><signal name='Seeked'><arg type='x'/></signal>"
            + props("PlaybackStatus s Metadata a{sv} Position x MinimumRate d MaximumRate d CanGoNext b CanGoPrevious b CanPlay b CanPause b CanSeek b CanControl b", "read")
            + props("Rate d Volume d", "readwrite") + "</interface></node>";
    static String props(String l, String access) {
        StringBuilder b = new StringBuilder();
        String[] a = l.split(" ");
        for (int i = 0; i < a.length; i += 2) b.append("<property name='").append(a[i]).append("' type='").append(a[i + 1]).append("' access='").append(access).append("'/>");
        return b.toString();
    }
    static int count;

    final MediaSessions.Rec r;
    final Dbus bus;
    final String name;
    Map<String, Object> last = new LinkedHashMap<>();
    long track;
    MediaMetadata artOf; String art;

    Mpris(MediaSessions.Rec r, Dbus bus) throws Dbus.Error {
        this.r = r; this.bus = bus;
        name = ROOT + "." + DesktopLocation.DESKTOP_ID + "." + r.pkg.replaceAll("[^A-Za-z0-9_]", "_") + ".instance" + ++count;
        bus.export(PATH, XML, this::call);
        last = player();
        if (!bus.own(name)) throw new Dbus.Error("org.freedesktop.DBus.Error.NameExists", name);
        D.log("broker: mpris: " + name);
    }

    /** The session changed: its player appears, changes or goes. */
    static void update(MediaSessions.Rec r) {
        try {
            boolean show = r.active && !r.destroyed && r.state != null && r.state.getState() != PlaybackState.STATE_NONE;
            if (show && r.mpris == null) {
                Dbus b = Dbus.session();
                try { r.mpris = new Mpris(r, b); } catch (Dbus.Error e) { b.close(); throw e; }
            }
            else if (show) r.mpris.changed();
            else if (r.mpris != null) { D.log("broker: mpris: " + r.mpris.name + " gone"); r.mpris.bus.close(); r.mpris = null; }
        } catch (Dbus.Error e) { D.log("broker: mpris: " + e.getMessage()); }
    }

    void changed() {
        Map<String, Object> now = player(), diff = new LinkedHashMap<>();
        for (String k : now.keySet()) if (!String.valueOf(text(now.get(k))).equals(String.valueOf(text(last.get(k))))) diff.put(k, now.get(k));
        last = now;
        diff.remove("Position");   // not announced by PropertiesChanged (spec); jumps are Seeked
        if (!diff.isEmpty()) bus.emit(PATH, Dbus.PROPS, "PropertiesChanged", "sa{sv}as", PLAYER, diff, new ArrayList<>());
        PlaybackState s = r.state;
        if (s.getLastPositionUpdateTime() != seen) {
            long expect = seenPos < 0 ? -1 : seenPos + (seenPlaying ? (long) ((s.getLastPositionUpdateTime() - seen) * seenSpeed) : 0);
            if (expect >= 0 && Math.abs(expect - s.getPosition()) > 1000) bus.emit(PATH, PLAYER, "Seeked", "x", position() * 1000);
            seen = s.getLastPositionUpdateTime(); seenPos = s.getPosition(); seenPlaying = s.getState() == PlaybackState.STATE_PLAYING; seenSpeed = s.getPlaybackSpeed();
        }
    }
    long seen, seenPos = -1; boolean seenPlaying; float seenSpeed;
    static Object text(Object o) { return o instanceof Dbus.Var ? text(((Dbus.Var) o).value) : o instanceof Map ? mapText((Map<?, ?>) o) : o; }
    static String mapText(Map<?, ?> m) { StringBuilder b = new StringBuilder(); for (Map.Entry<?, ?> e : m.entrySet()) b.append(e.getKey()).append('=').append(text(e.getValue())).append(';'); return b.toString(); }

    long position() {
        PlaybackState s = r.state;
        if (s == null) return 0;
        long p = s.getPosition();
        if (s.getState() == PlaybackState.STATE_PLAYING && s.getLastPositionUpdateTime() > 0) p += (long) ((SystemClock.elapsedRealtime() - s.getLastPositionUpdateTime()) * s.getPlaybackSpeed());
        return Math.max(0, p);
    }

    Map<String, Object> player() {
        PlaybackState s = r.state;
        long a = s.getActions();
        int st = s.getState();
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("PlaybackStatus", st == PlaybackState.STATE_PLAYING || st == PlaybackState.STATE_BUFFERING || st == PlaybackState.STATE_FAST_FORWARDING || st == PlaybackState.STATE_REWINDING
                || st == PlaybackState.STATE_SKIPPING_TO_NEXT || st == PlaybackState.STATE_SKIPPING_TO_PREVIOUS ? "Playing" : st == PlaybackState.STATE_PAUSED ? "Paused" : "Stopped");
        m.put("Rate", (double) (s.getPlaybackSpeed() > 0 ? s.getPlaybackSpeed() : 1));
        m.put("Metadata", metadata());
        m.put("Volume", 1.0);
        m.put("Position", position() * 1000);
        boolean rate = (a & PlaybackState.ACTION_SET_PLAYBACK_SPEED) != 0;
        m.put("MinimumRate", rate ? 0.25 : 1.0); m.put("MaximumRate", rate ? 4.0 : 1.0);
        m.put("CanGoNext", (a & PlaybackState.ACTION_SKIP_TO_NEXT) != 0);
        m.put("CanGoPrevious", (a & PlaybackState.ACTION_SKIP_TO_PREVIOUS) != 0);
        m.put("CanPlay", (a & (PlaybackState.ACTION_PLAY | PlaybackState.ACTION_PLAY_PAUSE)) != 0);
        m.put("CanPause", (a & (PlaybackState.ACTION_PAUSE | PlaybackState.ACTION_PLAY_PAUSE)) != 0);
        m.put("CanSeek", (a & PlaybackState.ACTION_SEEK_TO) != 0);
        m.put("CanControl", true);
        return m;
    }
    Map<String, Object> metadata() {
        Map<String, Object> o = new LinkedHashMap<>();
        MediaMetadata m = r.metadata;
        if (m != artOf) { artOf = m; track++; art = m == null ? null : art(m); }
        o.put("mpris:trackid", new Dbus.Var("o", TRACK + track));
        if (m == null) return o;
        put(o, "xesam:title", first(m, MediaMetadata.METADATA_KEY_DISPLAY_TITLE, MediaMetadata.METADATA_KEY_TITLE));
        put(o, "xesam:album", m.getString(MediaMetadata.METADATA_KEY_ALBUM));
        String artist = first(m, MediaMetadata.METADATA_KEY_ARTIST, MediaMetadata.METADATA_KEY_ALBUM_ARTIST, MediaMetadata.METADATA_KEY_AUTHOR, MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE);
        if (artist != null) o.put("xesam:artist", List.of(artist));
        if (m.getLong(MediaMetadata.METADATA_KEY_DURATION) > 0) o.put("mpris:length", m.getLong(MediaMetadata.METADATA_KEY_DURATION) * 1000);
        if (m.getLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER) > 0) o.put("xesam:trackNumber", (int) m.getLong(MediaMetadata.METADATA_KEY_TRACK_NUMBER));
        put(o, "mpris:artUrl", art);
        return o;
    }
    static void put(Map<String, Object> o, String k, String v) { if (v != null) o.put(k, v); }
    static String first(MediaMetadata m, String... keys) {
        for (String k : keys) { CharSequence v = m.getText(k); if (v != null && v.length() > 0) return v.toString(); }
        return null;
    }
    /** The cover: a web address as it is, else the bitmap as a file the desktop can read (the broker's data directory). */
    String art(MediaMetadata m) {
        for (String k : new String[] {MediaMetadata.METADATA_KEY_ART_URI, MediaMetadata.METADATA_KEY_ALBUM_ART_URI, MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI}) {
            String u = m.getString(k);
            if (u != null && (u.startsWith("https://") || u.startsWith("http://"))) return u;
        }
        for (String k : new String[] {MediaMetadata.METADATA_KEY_ALBUM_ART, MediaMetadata.METADATA_KEY_ART, MediaMetadata.METADATA_KEY_DISPLAY_ICON}) {
            Bitmap b = m.getBitmap(k);
            if (b == null) continue;
            File dir = new File("/data/mpris");
            dir.mkdirs();
            File f = new File(dir, r.pkg + "-" + r.pid + "-" + (track & 1) + ".png");   // two in turn: a new address for a new cover
            try (java.io.FileOutputStream s = new java.io.FileOutputStream(f)) { b.compress(Bitmap.CompressFormat.PNG, 100, s); }
            catch (java.io.IOException e) { return null; }
            String run = System.getenv("WEGC_RUN");   // /data is RUN/broker
            return run == null ? null : "file://" + android.net.Uri.encode(run + "/broker/mpris/" + f.getName(), "/");
        }
        return null;
    }

    Object get(String itf, String p) throws Dbus.Error {
        if (itf.equals(ROOT)) switch (p) {
            case "CanQuit": case "HasTrackList": return false;
            case "CanRaise": return true;
            case "Identity": {
                Pm.Pkg k = Broker.pm.byName.get(r.pkg);
                CharSequence l = null;
                try { l = k == null ? null : android.app.ActivityThread.currentApplication().getPackageManager().getApplicationLabel(k.p.applicationInfo); } catch (RuntimeException e) { }
                return l == null ? r.pkg : l.toString();
            }
            case "DesktopEntry": return DesktopEntries.PREFIX + r.pkg;
            case "SupportedUriSchemes": case "SupportedMimeTypes": return new Dbus.Var("as", new ArrayList<>());
        }
        Object o = player().get(p);
        if (o == null) throw new Dbus.Error("org.freedesktop.DBus.Error.UnknownProperty", p);
        return p.equals("Metadata") ? new Dbus.Var("a{sv}", o) : o;
    }

    Object[] call(String path, String itf, String m, Object[] a) throws Exception {
        if (itf.equals(Dbus.PROPS)) {
            if (m.equals("Get")) return new Object[] {"v", get((String) a[0], (String) a[1])};
            if (m.equals("GetAll")) {
                Map<String, Object> o = new LinkedHashMap<>();
                if (a[0].equals(ROOT)) for (String p : new String[] {"CanQuit", "CanRaise", "HasTrackList", "Identity", "DesktopEntry", "SupportedUriSchemes", "SupportedMimeTypes"}) o.put(p, get(ROOT, p));
                else { o = player(); o.put("Metadata", new Dbus.Var("a{sv}", o.get("Metadata"))); }
                return new Object[] {"a{sv}", o};
            }
            if (a[1].equals("Rate") && a[2] instanceof Double) r.cb.onSetPlaybackSpeed("android", 0, 1000, ((Double) a[2]).floatValue());
            return new Object[] {""};
        }
        D.log("broker: mpris: " + m + " -> " + r.pkg);
        switch (m) {
            case "Raise":
                android.content.Intent i = android.app.ActivityThread.currentApplication().getPackageManager().getLaunchIntentForPackage(r.pkg);
                if (r.launch != null) r.launch.send(); else if (i != null) Am.startActivityAs(android.os.Process.SYSTEM_UID, android.os.Process.myPid(), "android", i, null);
                break;
            case "Play": r.cb.onPlay("android", 0, 1000); break;
            case "Pause": r.cb.onPause("android", 0, 1000); break;
            case "PlayPause": if (r.playing()) r.cb.onPause("android", 0, 1000); else r.cb.onPlay("android", 0, 1000); break;
            case "Stop": r.cb.onStop("android", 0, 1000); break;
            case "Next": r.cb.onNext("android", 0, 1000); break;
            case "Previous": r.cb.onPrevious("android", 0, 1000); break;
            case "Seek": r.cb.onSeekTo("android", 0, 1000, Math.max(0, position() + (Long) a[0] / 1000)); break;
            case "SetPosition": if (a[0].equals(TRACK + track)) r.cb.onSeekTo("android", 0, 1000, (Long) a[1] / 1000); break;
            case "OpenUri": r.cb.onPlayFromUri("android", 0, 1000, android.net.Uri.parse((String) a[0]), null); break;
        }
        return new Object[] {""};
    }
}
