package ahl;

import android.os.RemoteException;
import android.telephony.NumberVerificationCallback;
import android.telephony.PhoneNumberRange;
import android.telephony.PhoneNumberUtils;
import android.text.TextUtils;

import com.android.internal.telephony.INumberVerificationCallback;

import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.TimeUnit;

/**
 * NumberVerificationManager: one request at a time waits for an incoming call from a number of its range; that call is
 * not rung but told to the requester and hung up after 10 s (PstnIncomingCallNotifier). The authorized package is the
 * shell's override (`cmd phone numverify override-package`); the platform names none (platform_number_verification_package
 * is empty in AOSP).
 */
final class NumberVerification {
    static final long HANGUP_DELAY_MS = 10000;   // PstnIncomingCallNotifier.MAX_NUMBER_VERIFICATION_HANGUP_DELAY_MILLIS
    private static String override;
    private static PhoneNumberRange range;
    private static INumberVerificationCallback callback;
    private static ScheduledFuture<?> timeout;

    static synchronized String authorizedPackage() { return override; }
    /** overrideAuthorizedPackage: a pending request is dropped */
    static synchronized void overridePackage(String pkg) {
        callback = null; range = null;
        if (timeout != null) { timeout.cancel(false); timeout = null; }
        override = TextUtils.isEmpty(pkg) ? null : pkg;
    }

    /** requestVerification with checkNumberVerificationFeasibility */
    static synchronized void request(PhoneNumberRange r, INumberVerificationCallback cb, long timeoutMs, boolean inService, boolean emergencyCall, boolean roomForCall) {
        int reason = range != null || callback != null ? NumberVerificationCallback.REASON_CONCURRENT_REQUESTS
                : emergencyCall ? NumberVerificationCallback.REASON_IN_EMERGENCY_CALL
                : !inService ? NumberVerificationCallback.REASON_NETWORK_NOT_AVAILABLE
                : !roomForCall ? NumberVerificationCallback.REASON_TOO_MANY_CALLS : -1;
        if (reason >= 0) { try { cb.onVerificationFailed(reason); } catch (RemoteException e) { /* gone */ } return; }
        callback = cb; range = r;
        timeout = Scheduling.TIMER.schedule(() -> {
            synchronized (NumberVerification.class) {
                if (callback == null || range == null) return;
                try { callback.onVerificationFailed(NumberVerificationCallback.REASON_TIMED_OUT); } catch (RemoteException e) { /* gone */ }
                callback = null; range = null; timeout = null;
            }
        }, timeoutMs, TimeUnit.MILLISECONDS);
    }

    /** checkIncomingCall: true when the call answers the pending request (its number in E.164 of the network's country) */
    static synchronized boolean incoming(String number, String countryIso) {
        if (range == null || callback == null || number == null) return false;
        String e164 = PhoneNumberUtils.formatNumberToE164(number, countryIso == null ? "" : countryIso.toUpperCase(java.util.Locale.ROOT));
        if (!range.matches(TextUtils.isEmpty(e164) ? number : e164)) return false;
        range = null;
        if (timeout != null) { timeout.cancel(false); timeout = null; }
        try { callback.onCallReceived(number); } catch (RemoteException e) { /* gone */ }
        finally { callback = null; }
        return true;
    }
}
