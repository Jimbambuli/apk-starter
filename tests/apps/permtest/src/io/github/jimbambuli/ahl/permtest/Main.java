package io.github.jimbambuli.ahl.permtest;

import android.app.Activity;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.os.Bundle;
import android.widget.Button;
import android.widget.LinearLayout;
import android.widget.TextView;
import android.widget.Toast;

/** Test app (public SDK only): runtime permissions through the system dialog, configuration changes, toasts, the
 *  package and policy calls of Api.
 *  Every result is a "PT ..." line on stderr. */
public class Main extends Activity {
    static final String[] PERMS = {"android.permission.CAMERA", "android.permission.RECORD_AUDIO", "android.permission.POST_NOTIFICATIONS"};
    static void log(String s) { System.err.println("PT " + s); }
    static String cfg(Configuration c) { return "density " + c.densityDpi + " size " + c.screenWidthDp + "x" + c.screenHeightDp + "dp"; }
    TextView state;

    String checks() {
        StringBuilder sb = new StringBuilder();
        for (String p : PERMS) sb.append(p.substring(p.lastIndexOf('.') + 1)).append('=')
                .append(checkSelfPermission(p) == PackageManager.PERMISSION_GRANTED ? "GRANTED" : "DENIED").append(' ');
        return sb.toString().trim();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        log("Main create " + cfg(getResources().getConfiguration()) + (b != null ? " (restored)" : ""));
        log("check " + checks());
        if (b == null) new Thread(() -> new Api(this).run()).start();
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        state = new TextView(this);
        state.setText(checks());
        l.addView(state);
        Button ask = new Button(this); ask.setText("Ask permissions");
        ask.setOnClickListener(v -> { log("request"); requestPermissions(PERMS, 7); });
        l.addView(ask);
        Button toast = new Button(this); toast.setText("Show toast");
        toast.setOnClickListener(v -> { log("toast"); Toast.makeText(this, "Hello from a toast", Toast.LENGTH_LONG).show(); });
        l.addView(toast);
        Button ks = new Button(this); ks.setText("Keystore");
        ks.setOnClickListener(v -> keystore());
        l.addView(ks);
        Button h = new Button(this); h.setText("Open handles");
        h.setOnClickListener(v -> startActivity(new Intent(this, Handles.class)));
        l.addView(h);
        setContentView(l);
    }

    /** AndroidKeyStore across restarts: first run makes an AES key and stores a ciphertext; later runs decrypt it. */
    void keystore() {
        try {
            java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
            ks.load(null);
            android.content.SharedPreferences sp = getSharedPreferences("ks", MODE_PRIVATE);
            javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
            if (ks.containsAlias("pt") && sp.contains("ct")) {
                byte[] iv = android.util.Base64.decode(sp.getString("iv", ""), 0), ct = android.util.Base64.decode(sp.getString("ct", ""), 0);
                c.init(javax.crypto.Cipher.DECRYPT_MODE, (java.security.Key) ks.getKey("pt", null), new javax.crypto.spec.GCMParameterSpec(128, iv));
                log("keystore existing key decrypts '" + new String(c.doFinal(ct)) + "'");
            } else {
                javax.crypto.KeyGenerator g = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore");
                g.init(new android.security.keystore.KeyGenParameterSpec.Builder("pt",
                        android.security.keystore.KeyProperties.PURPOSE_ENCRYPT | android.security.keystore.KeyProperties.PURPOSE_DECRYPT)
                        .setBlockModes("GCM").setEncryptionPaddings("NoPadding").build());
                c.init(javax.crypto.Cipher.ENCRYPT_MODE, g.generateKey());
                byte[] ct = c.doFinal("kept over a restart".getBytes());
                sp.edit().putString("iv", android.util.Base64.encodeToString(c.getIV(), 0)).putString("ct", android.util.Base64.encodeToString(ct, 0)).commit();
                log("keystore new key, ciphertext stored (" + ct.length + " bytes)");
            }
        } catch (Exception e) { log("keystore FAIL " + e); }
    }

    @Override public void onRequestPermissionsResult(int code, String[] p, int[] r) {
        StringBuilder sb = new StringBuilder();
        for (int i = 0; i < p.length; i++) sb.append(p[i].substring(p[i].lastIndexOf('.') + 1)).append('=').append(r[i] == 0 ? "GRANTED" : "DENIED").append(' ');
        log("result " + code + " " + sb.toString().trim());
        log("check " + checks());
        state.setText(checks());
    }

    @Override public void onConfigurationChanged(Configuration c) { super.onConfigurationChanged(c); log("Main configChanged " + cfg(c)); }
    @Override protected void onDestroy() { super.onDestroy(); log("Main destroy" + (isChangingConfigurations() ? " (changing configurations)" : "")); }
}
