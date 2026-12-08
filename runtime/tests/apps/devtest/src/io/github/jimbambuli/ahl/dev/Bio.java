package io.github.jimbambuli.ahl.dev;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.pm.PackageManager;
import android.hardware.biometrics.BiometricManager;
import android.hardware.biometrics.BiometricManager.Authenticators;
import android.hardware.biometrics.BiometricPrompt;
import android.hardware.fingerprint.FingerprintManager;
import android.os.CancellationSignal;

class Bio implements Main.Cmd {
    final Activity a;
    static CancellationSignal cancel;
    Bio(Activity a) { this.a = a; }
    static void log(String s) { Main.log("bio " + s); }

    public void run(String c) {
        BiometricManager bm = a.getSystemService(BiometricManager.class);
        FingerprintManager fm = a.getSystemService(FingerprintManager.class);
        switch (c) {
            case "caps":
                log("feature " + a.getPackageManager().hasSystemFeature(PackageManager.FEATURE_FINGERPRINT) + " manager " + (bm != null) + " fingerprint " + (fm != null));
                Main.try_("bio can strong", () -> bm.canAuthenticate(Authenticators.BIOMETRIC_STRONG));
                Main.try_("bio can weak", () -> bm.canAuthenticate(Authenticators.BIOMETRIC_WEAK));
                Main.try_("bio can credential", () -> bm.canAuthenticate(Authenticators.DEVICE_CREDENTIAL));
                Main.try_("bio can both", () -> bm.canAuthenticate(Authenticators.BIOMETRIC_STRONG | Authenticators.DEVICE_CREDENTIAL));
                Main.try_("bio can invalid", () -> bm.canAuthenticate(1 << 20));
                Main.try_("bio label", () -> bm.getStrings(Authenticators.BIOMETRIC_STRONG).getButtonLabel());
                if (fm != null) { Main.try_("bio detected", fm::isHardwareDetected); Main.try_("bio enrolled", fm::hasEnrolledFingerprints); }
                Main.try_("bio secure", () -> a.getSystemService(KeyguardManager.class).isDeviceSecure() + " locked " + a.getSystemService(KeyguardManager.class).isDeviceLocked());
                break;
            case "can": Main.try_("bio can", () -> bm.canAuthenticate(Authenticators.BIOMETRIC_STRONG)); break;
            case "prompt": prompt(Authenticators.BIOMETRIC_STRONG, true); break;
            case "both": prompt(Authenticators.BIOMETRIC_STRONG | Authenticators.DEVICE_CREDENTIAL, false); break;
            case "credential": prompt(Authenticators.DEVICE_CREDENTIAL, false); break;
            case "cancel": cancel.cancel(); break;
            case "afternegative":   // until the prompt's negative button was pressed (a test's next step after the user's), at most 60 s
                try { log("after negative " + negative.await(60, java.util.concurrent.TimeUnit.SECONDS)); } catch (InterruptedException e) { }
                break;
            case "fp":
                cancel = new CancellationSignal();
                Main.try_("bio fp", () -> { fm.authenticate(null, cancel, 0, new FingerprintManager.AuthenticationCallback() {
                    @Override public void onAuthenticationError(int e, CharSequence s) { log("fp error " + e + " " + s); }
                    @Override public void onAuthenticationHelp(int e, CharSequence s) { log("fp help " + e + " " + s); }
                    @Override public void onAuthenticationSucceeded(FingerprintManager.AuthenticationResult r) { log("fp succeeded"); }
                    @Override public void onAuthenticationFailed() { log("fp failed"); }
                }, null); return "started"; });
                break;
            default: throw new IllegalArgumentException(c);
        }
    }
    final java.util.concurrent.CountDownLatch negative = new java.util.concurrent.CountDownLatch(1);
    void prompt(int authenticators, boolean negative) {
        cancel = new CancellationSignal();
        BiometricPrompt.Builder b = new BiometricPrompt.Builder(a).setTitle("Titel").setSubtitle("Untertitel").setDescription("Beschreibung").setAllowedAuthenticators(authenticators);
        if (negative) b.setNegativeButton("Passwort", a.getMainExecutor(), (d, w) -> { log("negative " + w); this.negative.countDown(); });
        Main.try_("bio prompt", () -> { b.build().authenticate(cancel, a.getMainExecutor(), new BiometricPrompt.AuthenticationCallback() {
            @Override public void onAuthenticationError(int e, CharSequence s) { log("error " + e + " " + s); }
            @Override public void onAuthenticationHelp(int e, CharSequence s) { log("help " + e + " " + s); }
            @Override public void onAuthenticationSucceeded(BiometricPrompt.AuthenticationResult r) { log("succeeded " + r.getAuthenticationType()); }
            @Override public void onAuthenticationFailed() { log("failed"); }
        }); return "shown"; });
    }
}
