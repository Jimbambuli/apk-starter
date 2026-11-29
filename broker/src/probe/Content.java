package probe;

import android.database.IContentObserver;
import android.net.Uri;
import android.os.Binder;
import android.os.Parcel;
import android.os.RemoteException;

import java.util.concurrent.CopyOnWriteArrayList;

/**
 * ContentService ("content"): content observers as in ContentService/ObserverNode (an observer sees changes of its Uri,
 * with notifyForDescendants also below it; the notifier itself only if it asked for self notifications). Sync adapters
 * and the rest of IContentService: not implemented.
 */
final class Content extends android.content.IContentService.Stub {
    static final class Obs { final Uri uri; final boolean desc; final IContentObserver o; final int user;
        Obs(Uri u, boolean d, IContentObserver o, int user) { uri = u; desc = d; this.o = o; this.user = user; } }
    final CopyOnWriteArrayList<Obs> obs = new CopyOnWriteArrayList<>();
    Content() { super(Broker.ENF); }   // the generated Stub() asks a Context for the PermissionEnforcer

    @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
        try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
    }
    public void registerContentObserver(Uri uri, boolean desc, IContentObserver o, int user, int sdk) {
        Broker.who("content.registerContentObserver");
        if (uri == null || o == null) throw new IllegalArgumentException("You must pass a valid uri and observer");
        obs.add(new Obs(uri, desc, o, user));
    }
    public void unregisterContentObserver(IContentObserver o) {
        if (o == null) throw new IllegalArgumentException("You must pass a valid observer");
        obs.removeIf(x -> x.o.asBinder() == o.asBinder());
    }
    static boolean matches(Obs x, Uri u) {
        String a = x.uri.toString(), b = u.toString();
        return b.equals(a) || (x.desc && b.startsWith(a.endsWith("/") ? a : a + "/")) || a.startsWith(b.endsWith("/") ? b : b + "/");
    }
    public void notifyChange(Uri[] uris, IContentObserver from, boolean self, int flags, int user, int sdk, String pkg) {
        Broker.who("content.notifyChange");
        for (Obs x : obs) {
            if (x.user != user && x.user != -1 && user != -1) continue;   // UserHandle.USER_ALL = -1
            boolean me = from != null && x.o.asBinder() == from.asBinder();
            if (me && !self) continue;
            java.util.ArrayList<Uri> hit = new java.util.ArrayList<>();
            for (Uri u : uris) if (matches(x, u)) hit.add(u);
            if (hit.isEmpty()) continue;
            try { x.o.onChangeEtc(me, hit.toArray(new Uri[0]), flags, user); }
            catch (RemoteException e) { obs.remove(x); }   // dead observer
        }
    }
}
