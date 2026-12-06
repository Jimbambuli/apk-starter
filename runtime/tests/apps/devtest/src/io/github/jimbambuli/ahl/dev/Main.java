package io.github.jimbambuli.ahl.dev;

import android.app.Activity;
import android.os.Bundle;
import android.os.Process;

/** Fingerprint, NFC, telephony and Telecom as apps see them (public SDK only); extra "url": commands, run one after the other. Results as "DEV ..." lines. */
public class Main extends Activity {
    static void log(String s) { System.err.println("DEV " + s); }
    interface Cmd { void run(String c) throws Exception; }
    interface X { Object run() throws Exception; }
    static void try_(String n, X x) { String r; try { r = String.valueOf(x.run()); } catch (Throwable e) { r = e.getClass().getSimpleName() + " " + e.getMessage(); } log(n + " = " + r); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String cmd = getIntent().getStringExtra("url");
        log(getPackageName() + " pid " + Process.myPid() + " cmd " + cmd);
        Cmd bio = new Bio(this), nfc = new Nfc(this), tel = new Tel(this), tc = new Tc(this);
        new Thread(() -> {
            for (String c : cmd == null ? new String[0] : cmd.split(",")) {
                try {
                    if (c.startsWith("bio")) bio.run(c.substring(3));
                    else if (c.startsWith("nfc")) nfc.run(c.substring(3));
                    else if (c.startsWith("tel")) tel.run(c.substring(3));
                    else if (c.startsWith("tc")) tc.run(c.substring(2));
                    else if (c.equals("finish")) runOnUiThread(this::finish);
                    else if (c.equals("reach")) for (String f : new String[] {"/run/ahl/system_bus_socket", "/run/dbus/system_bus_socket"}) log("reach " + f + " " + new java.io.File(f).exists());
                    else if (c.equals("kill")) Process.killProcess(Process.myPid());
                    else Thread.sleep(Integer.parseInt(c));
                } catch (Throwable e) { log(c + " FAILED " + android.util.Log.getStackTraceString(e)); }
                log("done " + c);
            }
        }).start();
    }
    @Override protected void onActivityResult(int q, int r, android.content.Intent i) { log("result " + q + " " + r); }
    @Override protected void onNewIntent(android.content.Intent i) { if (i.getAction() != null) Nfc.intent("new", i); }
}
