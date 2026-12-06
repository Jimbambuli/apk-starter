package io.github.jimbambuli.ahl.af;

import android.app.Activity;
import android.os.Bundle;
import android.text.Editable;
import android.text.InputType;
import android.text.TextWatcher;
import android.view.View;
import android.view.autofill.AutofillManager;
import android.widget.EditText;
import android.widget.LinearLayout;

/**
 * A login form as apps have it: user name and password with their autofill hints (public SDK only). Extra "url", comma
 * separated commands one after the other: enabled (waits until the user chose an autofill service: AutofillManager.isEnabled),
 * fill (focuses the user name: the service's fill request, the popup of its dataset), filled (waits until both fields
 * were filled), save (types a new password and commits: the service's save request after the user agreed), cred (Credential
 * Manager: whether a component is an enabled provider, a password request without any provider). Every result is a line
 * "AF ..." in the app's log.
 */
public class Login extends Activity {
    static void log(String s) { System.err.println("AF " + s); }
    EditText user, password;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        LinearLayout l = new LinearLayout(this);
        l.setOrientation(LinearLayout.VERTICAL);
        user = new EditText(this); user.setHint("User name"); user.setAutofillHints(View.AUTOFILL_HINT_USERNAME);
        password = new EditText(this); password.setHint("Password"); password.setAutofillHints(View.AUTOFILL_HINT_PASSWORD);
        password.setInputType(InputType.TYPE_CLASS_TEXT | InputType.TYPE_TEXT_VARIATION_PASSWORD);
        l.addView(new EditText(this) {{ setHint("Search"); setImportantForAutofill(IMPORTANT_FOR_AUTOFILL_NO); }});   // focused first, nothing to fill
        l.addView(user); l.addView(password);
        setContentView(l);
        TextWatcher w = new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence s, int a, int c, int d) { }
            @Override public void onTextChanged(CharSequence s, int a, int c, int d) { }
            @Override public void afterTextChanged(Editable e) { log("text " + user.getText() + " " + password.getText()); }
        };
        user.addTextChangedListener(w); password.addTextChangedListener(w);
        String cmd = getIntent().getStringExtra("url");
        log(getPackageName() + " cmd " + cmd);
        if (cmd != null) new Thread(() -> run(cmd.split(",")), "af").start();
    }

    void run(String[] cs) {
        AutofillManager afm = getSystemService(AutofillManager.class);
        try {
            for (String c : cs) {
                switch (c) {
                    case "enabled": {
                        boolean on = false;
                        for (int i = 0; i < 300 && !(on = afm.isEnabled()); i++) Thread.sleep(100);
                        log("enabled " + on + " supported " + afm.isAutofillSupported() + " own " + afm.hasEnabledAutofillServices()
                                + " service " + afm.getAutofillServiceComponentName());
                        break;
                    }
                    case "fill": runOnUiThread(() -> { user.requestFocus(); log("focused user"); }); break;
                    case "filled": {
                        String[] t = new String[2];
                        for (int i = 0; i < 300; i++) {
                            runOnUiThread(() -> { t[0] = user.getText().toString(); t[1] = password.getText().toString(); });
                            Thread.sleep(100);
                            if (!t[0].isEmpty() && !t[1].isEmpty()) break;
                        }
                        log("filled " + t[0] + " " + t[1]);
                        break;
                    }
                    case "cred": {
                        android.credentials.CredentialManager cm = getSystemService(android.credentials.CredentialManager.class);
                        log("cred manager " + (cm != null) + " enabled " + cm.isEnabledCredentialProviderService(new android.content.ComponentName(this, Fill.class)));
                        android.credentials.GetCredentialRequest r = new android.credentials.GetCredentialRequest.Builder(new Bundle())
                                .addCredentialOption(new android.credentials.CredentialOption.Builder("android.credentials.TYPE_PASSWORD_CREDENTIAL",
                                        new Bundle(), new Bundle()).build()).build();
                        java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
                        cm.getCredential(this, r, null, getMainExecutor(), new android.os.OutcomeReceiver<android.credentials.GetCredentialResponse,
                                android.credentials.GetCredentialException>() {
                            @Override public void onResult(android.credentials.GetCredentialResponse x) { log("cred result " + x.getCredential().getType()); done.countDown(); }
                            @Override public void onError(android.credentials.GetCredentialException e) { log("cred error " + e.getType()); done.countDown(); }
                        });
                        log("cred answered " + done.await(20, java.util.concurrent.TimeUnit.SECONDS));
                        break;
                    }
                    case "save": runOnUiThread(() -> { password.setText("af-new"); afm.commit(); log("committed"); }); break;
                    default: Thread.sleep(Long.parseLong(c));
                }
            }
            log("done");
        } catch (Throwable e) {
            log("FAILED " + e);
        }
    }
}
