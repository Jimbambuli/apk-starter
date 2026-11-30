package io.github.jimbambuli.apkstarter.desktop;

import android.content.DialogInterface;
import android.hardware.biometrics.BiometricPrompt;
import android.os.Bundle;
import android.os.Handler;
import android.os.Parcel;
import android.os.ResultReceiver;
import android.text.TextUtils;
import com.android.internal.app.AlertActivity;
import com.android.internal.app.AlertController;

/** The dialog of a BiometricPrompt (SystemUI's on Android) while the broker waits for a finger (probe.Biometrics.Prompt). */
public class Biometric extends AlertActivity implements DialogInterface.OnClickListener {
    private ResultReceiver session;
    private String text = "";
    private int answer = BiometricPrompt.DISMISSED_REASON_USER_CANCEL;

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        session = getIntent().getParcelableExtra("session", ResultReceiver.class);
        for (String k : new String[] {"subtitle", "description"}) {
            CharSequence c = getIntent().getCharSequenceExtra(k);
            if (!TextUtils.isEmpty(c)) text += c + "\n\n";
        }
        CharSequence negative = getIntent().getCharSequenceExtra("negative");
        AlertController.AlertParams p = mAlertParams;
        p.mTitle = getIntent().getCharSequenceExtra("title");
        p.mMessage = text + getString(R.string.touch);
        p.mNegativeButtonText = negative != null ? negative : getString(android.R.string.cancel); p.mNegativeButtonListener = this;
        setupAlert();
        Parcel x = Parcel.obtain();   // as the framework's class, which the broker can read
        new ResultReceiver(new Handler()) {
            @Override protected void onReceiveResult(int code, Bundle d) {
                if (code == 0) { answer = 0; finish(); } else mAlert.setMessage(text + d.getString("text"));
            }
        }.writeToParcel(x, 0);
        x.setDataPosition(0);
        Bundle d = new Bundle();
        d.putParcelable("dialog", ResultReceiver.CREATOR.createFromParcel(x));
        x.recycle();
        session.send(0, d);
    }
    @Override public void onClick(DialogInterface d, int which) {
        if (getIntent().getCharSequenceExtra("negative") != null) answer = BiometricPrompt.DISMISSED_REASON_NEGATIVE;
    }
    @Override protected void onDestroy() {
        super.onDestroy();
        if (answer != 0 && !isChangingConfigurations()) session.send(answer, null);
    }
}
