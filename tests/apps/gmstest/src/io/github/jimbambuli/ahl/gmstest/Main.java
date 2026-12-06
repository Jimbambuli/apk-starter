package io.github.jimbambuli.ahl.gmstest;

import android.accounts.AccountManager;
import android.accounts.AuthenticatorDescription;
import android.app.Activity;
import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.ServiceConnection;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.Signature;
import android.location.Location;
import android.location.LocationManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.IBinder;
import android.os.Message;
import android.os.Messenger;
import java.security.MessageDigest;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** Test app (public SDK only): what an app that uses Google Play Services gets from microG, the way the client libraries
 *  ask: the signature of com.google.android.gms (GoogleApiAvailability), the "com.google" account authenticator, a
 *  registration for push (the REGISTER intent of GCM/FCM clients), Play licensing and a network location. Every result is a "GT ..." line on
 *  stderr; without a Google account only up to the honest answer (an error or a sign-in screen). */
public class Main extends Activity {
    static final String GMS = "com.google.android.gms", VENDING = "com.android.vending";
    static void log(String s) { System.err.println("GT " + s); }

    static String sha256(byte[] b) {
        try {
            StringBuilder sb = new StringBuilder();
            for (byte x : MessageDigest.getInstance("SHA-256").digest(b)) sb.append(String.format("%02x", x));
            return sb.toString();
        } catch (java.security.NoSuchAlgorithmException e) { throw new RuntimeException(e); }
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        HandlerThread t = new HandlerThread("gt"); t.start();
        new Handler(t.getLooper()).post(() -> {
            try { run(); } catch (Throwable e) { log("error " + e); }
            log("done");
        });
    }

    void run() throws Exception {
        PackageManager pm = getPackageManager();
        for (String p : new String[] {GMS, VENDING}) {   // GoogleSignatureVerifier: GET_SIGNATURES, one signature
            try {
                PackageInfo pi = pm.getPackageInfo(p, PackageManager.GET_SIGNATURES);
                Signature[] s = pi.signatures;
                log("package " + p + " version " + pi.getLongVersionCode() + " signature "
                        + (s != null && s.length == 1 ? sha256(s[0].toByteArray()) : "count " + (s == null ? 0 : s.length)));
            } catch (PackageManager.NameNotFoundException e) { log("package " + p + " missing"); }
        }
        AccountManager am = AccountManager.get(this);
        for (AuthenticatorDescription d : am.getAuthenticatorTypes())
            if (d.type.equals("com.google")) log("authenticator com.google " + d.packageName);
        log("accounts com.google " + am.getAccountsByType("com.google").length);
        try {   // no account: the authenticator answers with its sign-in screen
            Bundle r = am.addAccount("com.google", null, null, null, null, null, null).getResult(30, TimeUnit.SECONDS);
            Intent i = r.getParcelable(AccountManager.KEY_INTENT, Intent.class);
            log("addAccount " + (i != null ? "intent " + (i.getComponent() != null ? i.getComponent().flattenToShortString() : i.getAction()) : r.keySet()));
        } catch (Exception e) { log("addAccount " + e); }

        // push: what GCM/FCM clients send (com.google.android.c2dm.intent.REGISTER); the answer comes to the messenger or
        // as the REGISTRATION broadcast
        CountDownLatch got = new CountDownLatch(1);
        String[] answer = new String[1];
        HandlerThread ht = new HandlerThread("reply"); ht.start();
        Handler h = new Handler(ht.getLooper()) {
            @Override public void handleMessage(Message m) {
                Intent i = m.obj instanceof Intent ? (Intent) m.obj : null;
                answer[0] = "messenger " + describe(i != null ? i.getExtras() : m.getData()); got.countDown();
            }
        };
        registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) { answer[0] = "broadcast " + describe(i.getExtras()); got.countDown(); }
        }, new IntentFilter("com.google.android.c2dm.intent.REGISTRATION"), "com.google.android.c2dm.permission.SEND", h, Context.RECEIVER_EXPORTED);
        Intent reg = new Intent("com.google.android.c2dm.intent.REGISTER").setPackage(GMS)
                .putExtra("app", PendingIntent.getBroadcast(this, 0, new Intent(), PendingIntent.FLAG_IMMUTABLE))
                .putExtra("sender", "1234567890").putExtra("google.messenger", new Messenger(h));
        try {
            ComponentName c = startService(reg);
            log("register service " + (c != null ? c.flattenToShortString() : "none"));
            log("register answer " + (got.await(60, TimeUnit.SECONDS) ? answer[0] : "none in 60 s"));
        } catch (Exception e) { log("register " + e); }

        CountDownLatch bound = new CountDownLatch(1);   // Play licensing (LVL): the service of the Play Store
        ServiceConnection sc = new ServiceConnection() {
            public void onServiceConnected(ComponentName n, IBinder s) { log("licensing connected " + n.flattenToShortString()); bound.countDown(); }
            public void onServiceDisconnected(ComponentName n) {}
        };
        try {
            boolean ok = bindService(new Intent("com.android.vending.licensing.ILicensingService").setPackage(VENDING), sc, BIND_AUTO_CREATE);
            if (!ok || !bound.await(30, TimeUnit.SECONDS)) log("licensing " + (ok ? "no connection in 30 s" : "no service"));
            if (ok) unbindService(sc);
        } catch (SecurityException e) { log("licensing " + e); }

        LocationManager lm = getSystemService(LocationManager.class);
        log("location providers " + lm.getAllProviders() + " network " + lm.hasProvider(LocationManager.NETWORK_PROVIDER));
        // a network location, as an app asks the system for one (from microG's provider when microG is installed); LMS
        // ends the request after 30 s with null if the provider has none (no network to the location service)
        if (lm.hasProvider(LocationManager.NETWORK_PROVIDER)) {
            CountDownLatch fix = new CountDownLatch(1);
            Location[] at = new Location[1];
            log("network enabled " + lm.isProviderEnabled(LocationManager.NETWORK_PROVIDER));
            lm.getCurrentLocation(LocationManager.NETWORK_PROVIDER, null, Runnable::run, l -> { at[0] = l; fix.countDown(); });
            log("network location " + (!fix.await(60, TimeUnit.SECONDS) ? "no answer in 60 s"
                    : at[0] == null ? "null" : "fix accuracy " + at[0].getAccuracy() + " m"));
        }
    }

    static String describe(Bundle e) {
        if (e == null) return "empty";
        StringBuilder sb = new StringBuilder();
        for (String k : new java.util.TreeSet<>(e.keySet())) {
            Object v = e.get(k);
            String s = String.valueOf(v);
            sb.append(k).append('=').append(k.equals("registration_id") && s.length() > 12 ? "token(" + s.length() + ")" : s).append(' ');
        }
        return sb.toString().trim();
    }
}
