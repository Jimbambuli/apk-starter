package probe;

import android.app.ActivityManager;
import android.app.PendingIntent;
import android.content.IIntentReceiver;
import android.content.IIntentSender;
import android.content.Intent;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Process;
import android.os.RemoteException;
import java.util.HashMap;
import java.util.Map;
import java.util.Objects;

/**
 * PendingIntents, as PendingIntentController + PendingIntentRecord: one record per key (type, creator package, activity
 * token, who, request code, intent filterEquals, resolved type, flags, user); FLAG_NO_CREATE / CANCEL_CURRENT /
 * UPDATE_CURRENT / ONE_SHOT / IMMUTABLE; send fills in the sender's intent (mutable only) and acts as the creator (uid):
 * start activity, broadcast (finishedReceiver as ordered result receiver), start service.
 */
final class PendingIntents {
    static final int MASK = ~(PendingIntent.FLAG_NO_CREATE | PendingIntent.FLAG_CANCEL_CURRENT | PendingIntent.FLAG_UPDATE_CURRENT);

    static final class Key {
        final int type, requestCode, flags, userId; final String pkg, who; final IBinder activity; final Intent intent; final String resolvedType;
        Intent[] allIntents; String[] allResolvedTypes;
        Key(int type, String pkg, IBinder activity, String who, int requestCode, Intent[] intents, String[] types, int flags, int userId) {
            this.type = type; this.pkg = pkg; this.activity = activity; this.who = who; this.requestCode = requestCode;
            intent = intents != null ? intents[intents.length - 1] : null;
            resolvedType = types != null ? types[types.length - 1] : null;
            this.flags = flags; this.userId = userId; allIntents = intents; allResolvedTypes = types;
        }
        @Override public boolean equals(Object o) {
            if (!(o instanceof Key)) return false;
            Key k = (Key) o;
            return type == k.type && requestCode == k.requestCode && flags == k.flags && userId == k.userId && Objects.equals(pkg, k.pkg)
                    && Objects.equals(who, k.who) && activity == k.activity && Objects.equals(resolvedType, k.resolvedType)
                    && (intent == null ? k.intent == null : k.intent != null && intent.filterEquals(k.intent));
        }
        @Override public int hashCode() {
            return Objects.hash(type, requestCode, flags, userId, pkg, who, resolvedType, intent != null ? intent.filterHashCode() : 0);
        }
    }

    /** PendingIntentRecord. */
    static final class Pir extends IIntentSender.Stub {
        final Key key; final int uid; boolean canceled;
        final java.util.List<com.android.internal.os.IResultReceiver> cancelListeners = new java.util.ArrayList<>();
        Pir(Key k, int uid) { key = k; this.uid = uid; }
        @Override public boolean onTransact(int code, android.os.Parcel d, android.os.Parcel r, int f) throws android.os.RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** IIntentSender.send (oneway; IntentSender.sendIntent). */
        @Override public void send(int code, Intent intent, String resolvedType, IBinder allowlistToken, IIntentReceiver finishedReceiver,
                String requiredPermission, Bundle options) {
            sendInner(code, intent, resolvedType, finishedReceiver, requiredPermission, options);
        }

        /** PendingIntentRecord.sendInner. */
        int sendInner(int code, Intent fillIn, String resolvedType, IIntentReceiver finishedReceiver, String requiredPermission, Bundle options) {
            return sendInner(code, fillIn, resolvedType, finishedReceiver, requiredPermission, options, 0, 0, null, null, -1);
        }
        /** flagsMask/flagsValues: intent flags the sender changes (not of an immutable one); resultTo: the activity of the
         *  sender (startIntentSenderForResult) that gets the started activity's result */
        int sendInner(int code, Intent fillIn, String resolvedType, IIntentReceiver finishedReceiver, String requiredPermission, Bundle options,
                int flagsMask, int flagsValues, IBinder resultTo, String resultWho, int requestCode) {
            synchronized (RECORDS) {
                if (canceled) return ActivityManager.START_CANCELED;
                if ((key.flags & PendingIntent.FLAG_ONE_SHOT) != 0) cancel(this);
            }
            boolean immutable = (key.flags & PendingIntent.FLAG_IMMUTABLE) != 0;
            Intent in = key.intent != null ? new Intent(key.intent) : new Intent();
            if (!immutable && fillIn != null) {
                int changes = in.fillIn(fillIn, key.flags);
                if ((changes & Intent.FILL_IN_DATA) == 0) resolvedType = key.resolvedType;
            } else resolvedType = key.resolvedType;
            if (!immutable) { flagsMask &= ~Intent.IMMUTABLE_FLAGS; in.setFlags((in.getFlags() & ~flagsMask) | (flagsValues & flagsMask)); }
            int res = 0;
            boolean sentResult = false;
            long id = Binder.clearCallingIdentity();
            try {
                switch (key.type) {
                    case ActivityManager.INTENT_SENDER_ACTIVITY:
                        if (resultTo == null) { in.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK); res = Am.startActivityAs(uid, -1, key.pkg, in, resolvedType); }
                        else res = Am.startActivityAs(uid, -1, key.pkg, in, resolvedType, resultTo, resultWho, requestCode, resultTo);
                        break;
                    case ActivityManager.INTENT_SENDER_BROADCAST:
                        // the finishedReceiver gets the result of an ordered broadcast
                        BroadcastQueue.broadcast(null, in, resolvedType, finishedReceiver, code, null, null,
                                requiredPermission != null ? new String[] {requiredPermission} : null, null, null,
                                finishedReceiver != null, false, uid, -1, key.userId);
                        sentResult = true;
                        break;
                    case ActivityManager.INTENT_SENDER_SERVICE:
                    case ActivityManager.INTENT_SENDER_FOREGROUND_SERVICE:
                        ActiveServices.startService(in, resolvedType, key.pkg, uid, -1);
                        break;
                    default:
                        D.log("broker: PendingIntent type " + key.type + " not supported");
                }
            } catch (RuntimeException e) {
                D.log("broker: PendingIntent send " + in + ": " + e);
                res = ActivityManager.START_CANCELED;
            } finally {
                Binder.restoreCallingIdentity(id);
            }
            if (finishedReceiver != null && !sentResult) {
                try { finishedReceiver.performReceive(new Intent(in), 0, null, null, false, false, key.userId); }
                catch (RemoteException e) { /* sender gone */ }
            }
            return res;
        }
    }

    static final Map<Key, Pir> RECORDS = new HashMap<>();

    /** PendingIntentController.getIntentSender (AMS.getIntentSenderWithFeature checks the caller's package first). */
    static IIntentSender get(int type, String pkg, IBinder token, String who, int requestCode, Intent[] intents, String[] types,
            int flags, Bundle options, int userId, int uid) {
        Pm.Pkg k = Am.pm.byName.get(pkg);
        boolean system = uid == Process.SYSTEM_UID || uid == Process.ROOT_UID || uid == Process.myUid();
        if (!system && (k == null || android.os.UserHandle.getAppId(uid) != k.uid))
            throw new SecurityException("Permission Denial: getIntentSender() from uid " + uid + ", (need uid=" + (k == null ? -1 : k.uid)
                    + ") is not allowed to send as package " + pkg);
        if (intents != null) for (Intent in : intents) {
            if (in == null) continue;
            if (in.hasFileDescriptors()) throw new IllegalArgumentException("File descriptors passed in Intent");
            if (type == ActivityManager.INTENT_SENDER_BROADCAST && (in.getFlags() & Intent.FLAG_RECEIVER_BOOT_UPGRADE) != 0)
                throw new IllegalArgumentException("Can't use FLAG_RECEIVER_BOOT_UPGRADE here");
        }
        if (intents != null) { Intent[] copy = new Intent[intents.length]; for (int i = 0; i < copy.length; i++) copy[i] = new Intent(intents[i]); intents = copy; }
        boolean noCreate = (flags & PendingIntent.FLAG_NO_CREATE) != 0, cancelCurrent = (flags & PendingIntent.FLAG_CANCEL_CURRENT) != 0,
                updateCurrent = (flags & PendingIntent.FLAG_UPDATE_CURRENT) != 0;
        Key key = new Key(type, pkg, token, who, requestCode, intents, types, flags & MASK, userId);
        synchronized (RECORDS) {
            Pir r = RECORDS.get(key);
            if (r != null) {
                if (cancelCurrent) cancel(r);
                else {
                    if (updateCurrent && key.intent != null && r.key.intent != null) {
                        r.key.intent.replaceExtras(key.intent);
                        r.key.allIntents = key.allIntents; r.key.allResolvedTypes = key.allResolvedTypes;
                    }
                    return r;
                }
            }
            if (noCreate) return null;
            r = new Pir(key, android.os.UserHandle.getUid(userId, k != null ? k.uid : uid));
            RECORDS.put(key, r);
            Broker.who("activity.getIntentSender");
            return r;
        }
    }

    static void cancel(Pir r) {
        synchronized (RECORDS) {
            if (r.canceled) return;
            r.canceled = true;
            RECORDS.remove(r.key, r);
            for (com.android.internal.os.IResultReceiver l : r.cancelListeners) {
                try { l.send(android.app.Activity.RESULT_CANCELED, null); } catch (RemoteException e) { /* gone */ }
            }
            r.cancelListeners.clear();
        }
    }

    static Pir pir(IIntentSender s) { return s instanceof Pir ? (Pir) s : null; }
}
