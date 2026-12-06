package io.github.jimbambuli.apkstarter;

import android.content.ComponentName;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.ServiceInfo;
import android.net.Uri;
import android.os.Bundle;
import android.provider.Settings;
import android.text.TextUtils;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.ScrollView;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.dialog.MaterialAlertDialogBuilder;
import com.google.android.material.materialswitch.MaterialSwitch;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** The system's page for the autofill service and the credential providers, as AOSP Settings has them
 *  (DefaultAutofillPicker, CredentialManagerPreferenceController): one autofill service or none (Settings.Secure
 *  autofill_service), any number of credential providers (credential_service). Opened from the menu, by an app with
 *  Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE (package: Uri; RESULT_OK once that app's service is the one) and with
 *  Settings.ACTION_CREDENTIAL_PROVIDER. Turning a service on asks first, with AOSP's text. */
public final class AutofillActivity extends AppCompatActivity {
    private static final String AUTOFILL_SERVICE = "autofill_service", CREDENTIAL_SERVICE = "credential_service";
    private static final String CREDENTIAL_PROVIDER_SERVICE = "android.service.credentials.CredentialProviderService";
    private static final String BIND_CREDENTIAL_PROVIDER = "android.permission.BIND_CREDENTIAL_PROVIDER_SERVICE";
    /** the package whose autofill service the calling app asks for (ACTION_REQUEST_SET_AUTOFILL_SERVICE), or null */
    private String requested;

    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_CANCELED);
        Intent in = getIntent();
        Uri data = in.getData();
        if (Settings.ACTION_REQUEST_SET_AUTOFILL_SERVICE.equals(in.getAction())) {
            requested = data == null ? null : data.getSchemeSpecificPart();
            // AutofillPickerTrampolineActivity: nothing to ask when the caller's service is already the one
            ComponentName now = ComponentName.unflattenFromString(String.valueOf(get(AUTOFILL_SERVICE)));
            if (requested == null || now != null && now.getPackageName().equals(requested)) {
                if (requested != null) setResult(RESULT_OK);
                finish();
                return;
            }
        }
        int pad = Math.round(16 * getResources().getDisplayMetrics().density);
        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setFitsSystemWindows(true);
        MaterialToolbar bar = new MaterialToolbar(this);
        bar.setTitle(R.string.autofill_app);
        bar.setNavigationIcon(R.drawable.ic_back);
        bar.setNavigationOnClickListener(v -> finish());
        page.addView(bar);
        LinearLayout list = new LinearLayout(this);
        list.setOrientation(LinearLayout.VERTICAL);
        list.setPadding(pad, 0, pad, pad);
        ScrollView scroll = new ScrollView(this);
        scroll.addView(list);
        page.addView(scroll, new LinearLayout.LayoutParams(-1, -1));

        // the autofill service: one of the apps' AutofillServices (BIND_AUTOFILL_SERVICE) or none
        RadioGroup autofill = new RadioGroup(this);
        List<ServiceInfo> services = services(android.service.autofill.AutofillService.SERVICE_INTERFACE, android.Manifest.permission.BIND_AUTOFILL_SERVICE);
        ComponentName chosen = ComponentName.unflattenFromString(String.valueOf(get(AUTOFILL_SERVICE)));
        RadioButton none = new RadioButton(this);
        none.setText(R.string.app_list_preference_none);
        none.setId(View.generateViewId());
        autofill.addView(none);
        int checked = none.getId();
        for (ServiceInfo s : services) {
            RadioButton b = new RadioButton(this);
            b.setText(s.loadLabel(getPackageManager()));
            b.setId(View.generateViewId());
            b.setTag(new ComponentName(s.packageName, s.name));
            autofill.addView(b);
            if (b.getTag().equals(chosen)) checked = b.getId();
        }
        autofill.check(checked);
        int[] shown = {checked};
        autofill.setOnCheckedChangeListener((g, id) -> {
            if (id == shown[0]) return;
            ComponentName c = (ComponentName) g.findViewById(id).getTag();
            if (c == null) { choose(null); shown[0] = id; return; }
            confirm(c, () -> { choose(c); shown[0] = id; }, () -> g.check(shown[0]));
        });
        list.addView(autofill);

        // the credential providers (CredentialProviderService, BIND_CREDENTIAL_PROVIDER_SERVICE): each on or off
        List<ServiceInfo> providers = services(CREDENTIAL_PROVIDER_SERVICE, BIND_CREDENTIAL_PROVIDER);
        if (!providers.isEmpty()) {
            TextView head = new TextView(this);
            head.setText(R.string.credman_credentials);
            head.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleMedium);
            head.setPadding(0, pad, 0, pad / 2);
            list.addView(head);
        }
        for (ServiceInfo s : providers) {
            ComponentName c = new ComponentName(s.packageName, s.name);
            MaterialSwitch on = new MaterialSwitch(this);
            on.setText(s.loadLabel(getPackageManager()));
            on.setChecked(enabledProviders().contains(c.flattenToString()));
            on.setOnCheckedChangeListener((v, yes) -> {
                if (!yes) { provider(c, false); return; }
                confirm(c, () -> provider(c, true), () -> v.setChecked(false));
            });
            list.addView(on);
        }
        setContentView(page);
    }

    /** the exported services for action that only the system may bind (permission) */
    private List<ServiceInfo> services(String action, String permission) {
        List<ServiceInfo> l = new ArrayList<>();
        for (ResolveInfo r : getPackageManager().queryIntentServices(new Intent(action), PackageManager.GET_META_DATA))
            if (permission.equals(r.serviceInfo.permission)) l.add(r.serviceInfo);
        return l;
    }

    /** credman_enable_confirmation_message: «Use APP? APP uses what's on your screen to determine what can be autofilled.» */
    private void confirm(ComponentName c, Runnable yes, Runnable no) {
        CharSequence app;
        try {
            app = getPackageManager().getApplicationLabel(getPackageManager().getApplicationInfo(c.getPackageName(), 0));
        } catch (PackageManager.NameNotFoundException e) {
            app = c.getPackageName();
        }
        new MaterialAlertDialogBuilder(this).setTitle(getString(R.string.credman_enable_confirmation_message_title, app))
                .setMessage(getString(R.string.credman_enable_confirmation_message, app))
                .setPositiveButton(android.R.string.ok, (d, w) -> yes.run())
                .setNegativeButton(android.R.string.cancel, (d, w) -> no.run())
                .setOnCancelListener(d -> no.run()).show();
    }

    private void choose(ComponentName c) {
        put(AUTOFILL_SERVICE, c == null ? null : c.flattenToString());
        if (requested != null) setResult(c != null && c.getPackageName().equals(requested) ? RESULT_OK : RESULT_CANCELED);
    }

    private List<String> enabledProviders() {
        String v = get(CREDENTIAL_SERVICE);
        return TextUtils.isEmpty(v) ? new ArrayList<>() : new ArrayList<>(Arrays.asList(v.split(":")));
    }

    private void provider(ComponentName c, boolean on) {
        List<String> l = enabledProviders();
        l.remove(c.flattenToString());
        if (on) l.add(c.flattenToString());
        put(CREDENTIAL_SERVICE, TextUtils.join(":", l));
    }

    private String get(String key) { return Settings.Secure.getString(getContentResolver(), key); }

    /** WRITE_SECURE_SETTINGS: the starter is the system's settings app here (privapp allowlist of the runtime) */
    private void put(String key, String value) { Settings.Secure.putString(getContentResolver(), key, value); }
}
