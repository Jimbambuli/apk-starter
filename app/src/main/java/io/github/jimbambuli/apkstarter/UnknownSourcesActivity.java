package io.github.jimbambuli.apkstarter;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Bundle;
import android.view.Gravity;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.TextView;

import androidx.appcompat.app.AppCompatActivity;

import com.google.android.material.appbar.MaterialToolbar;
import com.google.android.material.materialswitch.MaterialSwitch;

/** The system's page for Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES with a package: Uri (Settings
 *  ManageAppExternalSourcesActivity, ExternalSourcesDetails): one switch, «allow from this source». The caller gets
 *  RESULT_OK when the user switched it on, else RESULT_CANCELED. */
public final class UnknownSourcesActivity extends AppCompatActivity {
    @Override
    protected void onCreate(Bundle state) {
        super.onCreate(state);
        setResult(RESULT_CANCELED);
        Uri data = getIntent().getData();
        PackageInfo p;
        try {
            p = getPackageManager().getPackageInfo(data == null ? "" : data.getSchemeSpecificPart(),
                    PackageManager.PackageInfoFlags.of(PackageManager.GET_PERMISSIONS));
        } catch (PackageManager.NameNotFoundException e) {
            finish();
            return;
        }
        ApplicationInfo ai = p.applicationInfo;
        float dp = getResources().getDisplayMetrics().density;
        int pad = Math.round(16 * dp);

        LinearLayout page = new LinearLayout(this);
        page.setOrientation(LinearLayout.VERTICAL);
        page.setFitsSystemWindows(true);
        MaterialToolbar bar = new MaterialToolbar(this);
        bar.setTitle(R.string.install_other_apps);
        bar.setNavigationIcon(R.drawable.ic_back);
        bar.setNavigationOnClickListener(v -> finish());
        page.addView(bar);

        LinearLayout head = new LinearLayout(this);
        head.setGravity(Gravity.CENTER_VERTICAL);
        head.setPadding(pad, pad, pad, pad);
        ImageView icon = new ImageView(this);
        icon.setImageDrawable(getPackageManager().getApplicationIcon(ai));
        head.addView(icon, new LinearLayout.LayoutParams(Math.round(48 * dp), Math.round(48 * dp)));
        TextView name = new TextView(this);
        name.setText(getPackageManager().getApplicationLabel(ai));
        name.setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_TitleLarge);
        name.setPadding(pad, 0, 0, 0);
        head.addView(name);
        page.addView(head);

        MaterialSwitch allow = new MaterialSwitch(this);
        allow.setText(R.string.external_source_switch_title);
        allow.setChecked(UnknownSources.allowed(this, ai.uid, p.packageName));
        allow.setEnabled(UnknownSources.potentialSource(this, p));
        allow.setOnCheckedChangeListener((v, on) -> {
            setResult(on ? RESULT_OK : RESULT_CANCELED);
            UnknownSources.set(this, ai.uid, p.packageName, on);
        });
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(-1, -2);
        lp.setMargins(pad, 0, pad, 0);
        page.addView(allow, lp);
        setContentView(page);
    }
}
