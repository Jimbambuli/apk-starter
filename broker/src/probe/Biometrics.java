package probe;

import android.Manifest;
import android.app.AppOpsManager;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.hardware.biometrics.*;
import android.hardware.fingerprint.*;
import android.os.Binder;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.os.SystemClock;
import android.os.UserHandle;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.List;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Biometrics: AuthService ("auth") and FingerprintService ("fingerprint") with one sensor, fprintd's (net.reactivated.Fprint
 * on the system bus). It counts as BIOMETRIC_STRONG, the usual class of fingerprint sensors (prompts with a CryptoObject need
 * it). No screen lock: there is no device credential. The prompt is an activity of the system package "desktop" (SystemUI on
 * Android). One authentication at a time; a connection to fprintd only while one runs or a question is answered. Keys are
 * not bound to authentication.
 */
final class Biometrics {
    static final String FPRINT = "net.reactivated.Fprint", MANAGER = FPRINT + ".Manager", DEVICE = FPRINT + ".Device", PATH = "/net/reactivated/Fprint/Manager";
    static final String DIALOG = DesktopOpen.PKG + ".Biometric";
    static final int NO_HARDWARE = 0, NOT_ENROLLED = 1, ENROLLED = 2;
    private static final int STRONG = BiometricManager.Authenticators.BIOMETRIC_STRONG, WEAK = BiometricManager.Authenticators.BIOMETRIC_WEAK,
            CREDENTIAL = BiometricManager.Authenticators.DEVICE_CREDENTIAL, TYPE = BiometricAuthenticator.TYPE_FINGERPRINT;

    // ---- the sensor
    private static final ThreadPoolExecutor EXEC = new ThreadPoolExecutor(1, 1, 10, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
            r -> { Thread t = new Thread(r, "fingerprint"); t.setDaemon(true); return t; });
    static {
        EXEC.allowCoreThreadTimeOut(true);
        Broker.ON_PROCESS_DIED.add((uid, pid, last) -> {
            end(s -> s.pid == pid, 0);
            end(s -> s instanceof Prompt && ((Prompt) s).dialogPid == pid, BiometricConstants.BIOMETRIC_ERROR_USER_CANCELED);
        });
    }

    /** Now; the fingers of the desktop user (an empty name: the caller). */
    static int state() {
        if (!HostHardware.fprint()) return NO_HARDWARE;
        Dbus b = null;
        try {
            b = Dbus.system();
            String d = (String) b.call(FPRINT, PATH, MANAGER, "GetDefaultDevice", "")[0];
            return ((List<?>) b.call(FPRINT, d, DEVICE, "ListEnrolledFingers", "s", "")[0]).isEmpty() ? NOT_ENROLLED : ENROLLED;
        } catch (Dbus.Error e) {
            if (e.name.endsWith(".NoEnrolledPrints")) return NOT_ENROLLED;
            D.log("broker: fingerprint: " + e.getMessage());
            return NO_HARDWARE;
        } finally { if (b != null) b.close(); }
    }

    /** LockoutFrameworkImpl: 5 failed attempts in a row lock out for 30 s, 20 until the computer starts again (no credential to
     *  reset it with); kept over the broker's end. */
    static final class Lockout {
        private static final Path F = Paths.get("/data/system/fingerprint_lockout");
        static int failed; static long until;
        private static String boot() throws IOException { return new String(Files.readAllBytes(Paths.get("/proc/sys/kernel/random/boot_id"))).trim(); }
        static {
            try {
                String[] s = new String(Files.readAllBytes(F)).trim().split(" ");
                if (s[0].equals(boot())) { failed = Integer.parseInt(s[1]); until = Long.parseLong(s[2]); }
            } catch (IOException e) { /* none */ }
        }
        /** The error it answers with, or 0. */
        static synchronized int error() {
            return failed >= 20 ? BiometricConstants.BIOMETRIC_ERROR_LOCKOUT_PERMANENT
                    : SystemClock.elapsedRealtime() < until ? BiometricConstants.BIOMETRIC_ERROR_LOCKOUT : 0;
        }
        static synchronized void attempt(boolean ok) {
            failed = ok ? 0 : failed + 1;
            until = !ok && failed % 5 == 0 ? SystemClock.elapsedRealtime() + 30000 : 0;
            try {
                if (ok) Files.deleteIfExists(F);
                else { Files.createDirectories(F.getParent()); Files.write(F, (boot() + " " + failed + " " + until).getBytes()); }
            } catch (IOException e) { D.log("broker: fingerprint: " + e); }
        }
    }

    /** One authentication. Its client hears succeeded or error, once, unless it is ended before. */
    static abstract class Session {
        static long next = 1;
        final long id; final int uid = Binder.getCallingUid(), pid = Binder.getCallingPid(); final IBinder token; final String pkg;
        private Dbus bus; private String dev; private boolean claimed, verifying;   // on EXEC
        private boolean over;
        Session(IBinder token, String pkg) { this.token = token; this.pkg = pkg; synchronized (Biometrics.class) { id = next++; } }
        abstract void succeeded() throws RemoteException;
        abstract void rejected() throws RemoteException;
        abstract void acquired(int info) throws RemoteException;
        abstract void error(int e) throws RemoteException;
        /** It is over, whatever the reason. */
        void closed() {}

        /** True once. */
        synchronized boolean finish() { if (over) return false; over = true; return true; }
        synchronized boolean over() { return over; }
        /** Ends it; 0: the client does not hear of it. */
        void end(int error) {
            if (!finish()) return;
            synchronized (Biometrics.class) { if (current == this) current = null; }
            if (error != 0) try { error(error); } catch (RemoteException e) { /* gone */ }
            closed();
            EXEC.execute(this::close);
        }
        void run() {
            try {
                if (over()) return;
                bus = Dbus.system();
                dev = (String) bus.call(FPRINT, PATH, MANAGER, "GetDefaultDevice", "")[0];
                bus.subscribe(FPRINT, dev, DEVICE, "VerifyStatus", (p, i, m, a) -> EXEC.execute(() -> status((String) a[0], (Boolean) a[1])));
                bus.watch(FPRINT, false, there -> { if (!there) end(BiometricConstants.BIOMETRIC_ERROR_HW_UNAVAILABLE); });
                bus.callLong(FPRINT, dev, DEVICE, "Claim", "s", "");   // polkit may ask
                claimed = true;
                verify();
            } catch (Dbus.Error e) { failed(e); }
        }
        private void verify() throws Dbus.Error {
            if (over()) return;
            bus.callLong(FPRINT, dev, DEVICE, "VerifyStart", "s", "any");
            verifying = true;
        }
        private void failed(Dbus.Error e) {
            D.log("broker: fingerprint: " + e.getMessage());
            end(e.name.endsWith(".NoEnrolledPrints") ? BiometricConstants.BIOMETRIC_ERROR_NO_BIOMETRICS : BiometricConstants.BIOMETRIC_ERROR_HW_UNAVAILABLE);
        }
        private void close() {
            if (bus == null) return;
            try {
                if (verifying) bus.call(FPRINT, dev, DEVICE, "VerifyStop", "");
                if (claimed) bus.call(FPRINT, dev, DEVICE, "Release", "");
            } catch (Dbus.Error e) { D.log("broker: fingerprint: " + e.getMessage()); }
            bus.close();
            bus = null;
        }
        /** fprintd's VerifyStatus. */
        private void status(String s, boolean done) {
            if (over()) return;
            D.log("broker: fingerprint: " + s + " for uid " + uid);
            try {
                switch (s) {
                    case "verify-match":
                        Lockout.attempt(true);
                        if (!finish()) return;
                        synchronized (Biometrics.class) { if (current == this) current = null; }
                        succeeded();
                        closed();
                        close();
                        return;
                    case "verify-no-match":
                        Lockout.attempt(false);
                        rejected();
                        if (Lockout.error() != 0) { end(Lockout.error()); return; }
                        break;
                    case "verify-retry-scan": case "verify-remove-and-retry": acquired(BiometricFingerprintConstants.FINGERPRINT_ACQUIRED_INSUFFICIENT); break;
                    case "verify-swipe-too-short": acquired(BiometricFingerprintConstants.FINGERPRINT_ACQUIRED_TOO_FAST); break;
                    case "verify-finger-not-centered": acquired(BiometricFingerprintConstants.FINGERPRINT_ACQUIRED_PARTIAL); break;
                    case "verify-disconnected": end(BiometricConstants.BIOMETRIC_ERROR_HW_UNAVAILABLE); return;
                    default: if (done) { end(BiometricConstants.BIOMETRIC_ERROR_UNABLE_TO_PROCESS); return; }   // verify-unknown-error
                }
                if (!done) return;
                bus.call(FPRINT, dev, DEVICE, "VerifyStop", "");
                verifying = false;
                verify();
            } catch (RemoteException e) { end(0); }
            catch (Dbus.Error e) { failed(e); }
        }
    }
    private static Session current;
    /** A new authentication takes the sensor from the one that runs. */
    static void start(Session s) {
        Session old;
        synchronized (Biometrics.class) { old = current; current = s; }
        if (old != null) old.end(BiometricConstants.BIOMETRIC_ERROR_CANCELED);
        int l = Lockout.error();
        if (l != 0) s.end(l); else EXEC.execute(s::run);
    }
    static void end(java.util.function.Predicate<Session> which, int error) {
        Session s;
        synchronized (Biometrics.class) { s = current; }
        if (s != null && which.test(s)) s.end(error);
    }
    static void cancel(IBinder token, long requestId, int uid) {
        end(s -> s.uid == uid && s.token.equals(token) && (requestId <= 0 || s.id == requestId), BiometricConstants.BIOMETRIC_ERROR_CANCELED);
    }

    // ---- permissions
    static boolean holds(String p) { return Am.checkComponentPermission(p, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) == PackageManager.PERMISSION_GRANTED; }
    static void enforce(String p) {
        if (!holds(p)) throw new SecurityException("Must have " + p.substring(p.lastIndexOf('.') + 1) + " permission: Neither user " + Binder.getCallingUid() + " nor current process has " + p + ".");
    }
    /** USE_FINGERPRINT or USE_BIOMETRIC. */
    static void permission() { if (!holds(Manifest.permission.USE_FINGERPRINT)) enforce(Manifest.permission.USE_BIOMETRIC); }
    static void user(int userId) { if (userId != UserHandle.getCallingUserId()) enforce(Manifest.permission.USE_BIOMETRIC_INTERNAL); else permission(); }
    static boolean op(int op, String pkg) { return Broker.appOps.checkOperation(op, Binder.getCallingUid(), pkg) == AppOpsManager.MODE_ALLOWED; }
    static int string(int withCredential, int without, int authenticators) { return (authenticators & CREDENTIAL) != 0 ? withCredential : without; }
    /** A text of the framework in the desktop's language. */
    static String text(int id) { return Broker.context.createConfigurationContext(Am.config()).getString(id); }

    /** PreAuthInfo: {modality, public error or BIOMETRIC_SUCCESS}. */
    static int[] status(int authenticators) {
        boolean biometric = (authenticators & WEAK) != 0, credential = (authenticators & CREDENTIAL) != 0;
        if (!biometric) return new int[] {BiometricAuthenticator.TYPE_CREDENTIAL, credential ? BiometricConstants.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL : BiometricConstants.BIOMETRIC_ERROR_HW_NOT_PRESENT};
        if (!HostHardware.fingerprint()) return credential ? new int[] {BiometricAuthenticator.TYPE_CREDENTIAL, BiometricConstants.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL}
                : new int[] {BiometricAuthenticator.TYPE_NONE, BiometricConstants.BIOMETRIC_ERROR_HW_NOT_PRESENT};
        switch (state()) {
            case NO_HARDWARE: return new int[] {TYPE, BiometricConstants.BIOMETRIC_ERROR_HW_UNAVAILABLE};
            case NOT_ENROLLED: return new int[] {TYPE, BiometricConstants.BIOMETRIC_ERROR_NO_BIOMETRICS};
            default: return new int[] {TYPE, Lockout.error()};
        }
    }
    static void checkAuthenticators(int a) {   // Utils.isValidAuthenticatorConfig
        int bits = a & BiometricManager.Authenticators.BIOMETRIC_MIN_STRENGTH;
        boolean known = (a & ~(CREDENTIAL | BiometricManager.Authenticators.BIOMETRIC_MIN_STRENGTH | BiometricManager.Authenticators.IDENTITY_CHECK)) == 0;
        if (a == 0 || known && (bits == 0 && (a & CREDENTIAL) != 0 || bits == STRONG || bits == WEAK)) return;
        if (known && (a & BiometricManager.Authenticators.IDENTITY_CHECK) != 0) { enforce(Manifest.permission.SET_BIOMETRIC_DIALOG_ADVANCED); return; }
        throw new SecurityException("Invalid authenticator configuration");
    }

    static final class Auth extends IAuthService.Stub {
        Auth() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public int canAuthenticate(String pkg, int userId, int authenticators) {
            Broker.who("auth.canAuthenticate");
            user(userId);
            checkAuthenticators(authenticators);
            switch (status(authenticators)[1]) {   // Utils.biometricConstantsToBiometricManager
                case BiometricConstants.BIOMETRIC_SUCCESS: return BiometricManager.BIOMETRIC_SUCCESS;
                case BiometricConstants.BIOMETRIC_ERROR_NO_BIOMETRICS: case BiometricConstants.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL: return BiometricManager.BIOMETRIC_ERROR_NONE_ENROLLED;
                case BiometricConstants.BIOMETRIC_ERROR_HW_NOT_PRESENT: return BiometricManager.BIOMETRIC_ERROR_NO_HARDWARE;
                case BiometricConstants.BIOMETRIC_ERROR_LOCKOUT: case BiometricConstants.BIOMETRIC_ERROR_LOCKOUT_PERMANENT: return BiometricManager.BIOMETRIC_ERROR_LOCKOUT;
                default: return BiometricManager.BIOMETRIC_ERROR_HW_UNAVAILABLE;
            }
        }
        public long authenticate(IBinder token, long sessionId, int userId, IBiometricServiceReceiver receiver, String pkg, PromptInfo p) throws RemoteException {
            Broker.who("auth.authenticate");
            user(userId);
            int uid = Binder.getCallingUid();
            String refused = token == null || receiver == null || pkg == null || p == null ? "null arguments"
                    : !op(AppOpsManager.OP_USE_BIOMETRIC, pkg) ? "app op" : !Am.uidForeground(uid) ? "not in the foreground" : null;
            if (refused != null) {
                D.log("broker: biometric prompt of uid " + uid + " refused: " + refused);
                if (receiver != null) receiver.onError(BiometricAuthenticator.TYPE_NONE, BiometricConstants.BIOMETRIC_ERROR_CANCELED, 0);
                return -1;
            }
            if (p.requiresTestOrInternalPermission() && !holds(Manifest.permission.TEST_BIOMETRIC) || p.requiresInternalPermission()) enforce(Manifest.permission.USE_BIOMETRIC_INTERNAL);
            if (p.requiresAdvancedPermission()) enforce(Manifest.permission.SET_BIOMETRIC_DIALOG_ADVANCED);
            checkAuthenticators(p.getAuthenticators());
            int a = p.getAuthenticators() != 0 ? p.getAuthenticators() : p.isDeviceCredentialAllowed() ? WEAK | CREDENTIAL : WEAK;
            int[] st = status(a);
            Prompt s = new Prompt(token, receiver, pkg, p, a);
            if (st[1] != BiometricConstants.BIOMETRIC_SUCCESS) receiver.onError(st[0], st[1], 0);
            else { start(s); s.show(); }
            return s.id;
        }
        public void cancelAuthentication(IBinder token, String pkg, long requestId) {
            permission();
            if (token != null) cancel(token, requestId, Binder.getCallingUid());
        }
        public long getLastAuthenticationTime(int userId, int authenticators) { user(userId); return BiometricManager.BIOMETRIC_NO_AUTHENTICATION; }   // keys are not bound
        public boolean hasEnrolledBiometrics(int userId, String pkg) { enforce(Manifest.permission.USE_BIOMETRIC_INTERNAL); return state() == ENROLLED; }
        public CharSequence getButtonLabel(int userId, String pkg, int authenticators) {
            user(userId);
            int[] st = status(authenticators);
            return st[1] != 0 ? null : text(com.android.internal.R.string.fingerprint_app_setting_name);
        }
        public CharSequence getPromptMessage(int userId, String pkg, int authenticators) {
            user(userId);
            return status(authenticators)[1] != 0 ? null : text(string(com.android.internal.R.string.fingerprint_or_screen_lock_dialog_default_subtitle,
                    com.android.internal.R.string.fingerprint_dialog_default_subtitle, authenticators));
        }
        public CharSequence getSettingName(int userId, String pkg, int authenticators) {
            user(userId);
            boolean f = (authenticators & WEAK) != 0 && HostHardware.fingerprint();
            return f ? text(string(com.android.internal.R.string.fingerprint_or_screen_lock_app_setting_name, com.android.internal.R.string.fingerprint_app_setting_name, authenticators))
                    : (authenticators & CREDENTIAL) != 0 ? text(com.android.internal.R.string.screen_lock_app_setting_name) : null;
        }
    }

    /** BiometricPrompt: AuthSession, with the dialog (desktop, probe.Biometrics.DIALOG) over the app's window. */
    static final class Prompt extends Session {
        final IBiometricServiceReceiver r; final PromptInfo p; final int authenticators;
        ResultReceiver dialog; volatile int dialogPid; boolean gone;
        Prompt(IBinder token, IBiometricServiceReceiver r, String pkg, PromptInfo p, int authenticators) { super(token, pkg); this.r = r; this.p = p; this.authenticators = authenticators; }

        void show() {
            Intent i = new Intent().setClassName(DesktopOpen.PKG, DIALOG).putExtra("title", p.isUseDefaultTitle() ? text(com.android.internal.R.string.biometric_dialog_default_title) : p.getTitle())
                    .putExtra("subtitle", p.isUseDefaultSubtitle() ? text(com.android.internal.R.string.fingerprint_dialog_default_subtitle) : p.getSubtitle())
                    .putExtra("description", p.getDescription()).putExtra("negative", p.getNegativeButtonText());
            i.putExtra("session", plain(new ResultReceiver(null) {
                @Override protected void onReceiveResult(int code, Bundle b) { answer(code, b); }
            }));
            Am.Start top = Am.newest(x -> x.uid == uid && x.token != null);
            long id = Binder.clearCallingIdentity();
            int rc;
            try { rc = Am.startActivityAs(android.os.Process.SYSTEM_UID, -1, "android", i, null, null, null, -1, top == null ? null : top.token); }
            finally { Binder.restoreCallingIdentity(id); }
            if (rc < 0) { D.log("broker: biometric prompt: no dialog (" + rc + ")"); end(BiometricConstants.BIOMETRIC_ERROR_HW_UNAVAILABLE); }
        }
        /** From the dialog: 0 it is there (with its own receiver), else a BiometricPrompt.DISMISSED_REASON_*. */
        private void answer(int code, Bundle b) {
            if (code == 0) {
                dialogPid = Binder.getCallingPid();
                boolean close;
                synchronized (this) { dialog = b.getParcelable("dialog", ResultReceiver.class); close = gone; }
                if (close) dialog.send(0, null);
                return;
            }
            if (code == BiometricPrompt.DISMISSED_REASON_NEGATIVE) {
                if (over()) return;
                end(0);
                try { r.onDialogDismissed(code); } catch (RemoteException e) { /* gone */ }
            } else end(BiometricConstants.BIOMETRIC_ERROR_USER_CANCELED);
        }
        private void tell(String text) {
            ResultReceiver d;
            synchronized (this) { d = dialog; }
            if (d != null) { Bundle b = new Bundle(); b.putString("text", text); d.send(1, b); }
        }
        @Override void succeeded() throws RemoteException { r.onAuthenticationSucceeded(BiometricPrompt.AUTHENTICATION_RESULT_TYPE_BIOMETRIC); }
        @Override void rejected() throws RemoteException {
            tell(text(com.android.internal.R.string.fingerprint_error_not_match));
            r.onAuthenticationFailed();
        }
        @Override void acquired(int info) throws RemoteException {
            String t = FingerprintManager.getAcquiredString(Broker.context.createConfigurationContext(Am.config()), info, 0);
            tell(t);
            r.onAcquired(info, t);
        }
        @Override void error(int e) throws RemoteException { r.onError(TYPE, e, 0); }
        @Override void closed() {
            ResultReceiver d;
            synchronized (this) { gone = true; d = dialog; }
            if (d != null) d.send(0, null);
        }
    }
    /** The receiver as the class of the framework, which every process can unparcel. */
    static ResultReceiver plain(ResultReceiver r) {
        Parcel p = Parcel.obtain();
        try { r.writeToParcel(p, 0); p.setDataPosition(0); return ResultReceiver.CREATOR.createFromParcel(p); } finally { p.recycle(); }
    }

    static final class Fingerprints extends IFingerprintService.Stub {
        Fingerprints() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        /** FingerprintService.canUseFingerprint */
        private boolean can(String pkg, boolean foreground) {
            permission();
            int uid = Binder.getCallingUid();
            if (!op(AppOpsManager.OP_USE_BIOMETRIC, pkg) && !op(AppOpsManager.OP_USE_FINGERPRINT, pkg)) return false;
            return !foreground || Am.uidForeground(uid);
        }
        public long authenticate(IBinder token, long operationId, IFingerprintServiceReceiver r, FingerprintAuthenticateOptions o) {
            Broker.who("fingerprint.authenticate");
            if (o.getUserId() != UserHandle.getCallingUserId()) enforce(Manifest.permission.USE_BIOMETRIC_INTERNAL);
            if (!can(o.getOpPackageName(), true)) { D.log("broker: fingerprint: refused for " + o.getOpPackageName()); return -1; }
            Session s = new Session(token, o.getOpPackageName()) {
                @Override void succeeded() throws RemoteException { r.onAuthenticationSucceeded(new Fingerprint("", 0, 0L), 0, true); }
                @Override void rejected() throws RemoteException { r.onAuthenticationFailed(); }
                @Override void acquired(int info) throws RemoteException { r.onAcquired(info, 0); }
                @Override void error(int e) throws RemoteException { r.onError(e, 0); }
            };
            start(s);
            return s.id;
        }
        public void cancelAuthentication(IBinder token, String pkg, String tag, long requestId) { permission(); if (token != null) cancel(token, requestId, Binder.getCallingUid()); }
        public boolean isHardwareDetectedDeprecated(String pkg, String tag) { Broker.who("fingerprint.isHardwareDetected"); return can(pkg, false) && state() != NO_HARDWARE; }
        public boolean hasEnrolledFingerprintsDeprecated(int userId, String pkg, String tag) { return can(pkg, false) && state() == ENROLLED; }
        public List<Fingerprint> getEnrolledFingerprints(int userId, String pkg, String tag) {
            return can(pkg, false) && state() == ENROLLED ? List.of(new Fingerprint("", 1, 0L)) : List.of();
        }
    }

    /** TrustManagerService ("trust") for KeyguardManager: no screen lock. */
    static final class Trust extends android.app.trust.ITrustManager.Stub {
        Trust() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        public boolean isDeviceLocked(int userId, int deviceId) { return false; }
        public boolean isDeviceSecure(int userId, int deviceId) { return false; }
    }
}
