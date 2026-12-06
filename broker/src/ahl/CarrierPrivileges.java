package ahl;

import android.content.Intent;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.content.pm.Signature;
import android.content.pm.SigningInfo;
import android.os.Binder;
import android.os.IBinder;
import android.os.PersistableBundle;
import android.os.RemoteException;
import android.service.carrier.CarrierService;
import android.telephony.CarrierConfigManager;
import android.telephony.TelephonyManager;
import android.telephony.UiccAccessRule;

import com.android.internal.telephony.ICarrierPrivilegesCallback;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.TreeSet;
import java.util.concurrent.ConcurrentHashMap;

/**
 * CarrierPrivilegesTracker for the one slot. The rules come from the carrier config (KEY_CARRIER_CERTIFICATE_STRING_ARRAY)
 * and from the test override (setCarrierTestOverride); the SIM's own access rules (ARA-M/ARF) are not readable through
 * ModemManager, so a package is privileged by the carrier config or a test, and the carrier service is the privileged
 * package the test override names. The registry's carrier privileges callbacks hear each change.
 */
final class CarrierPrivileges {
    private List<UiccAccessRule> configRules = Collections.emptyList();
    private List<UiccAccessRule> testRules;           // setCarrierTestOverride; null: none
    private String testCarrierService;                // setCarrierServicePackageOverride
    private TreeSet<String> pkgs = new TreeSet<>();
    private TreeSet<Integer> uids = new TreeSet<>();
    private String service; private int serviceUid = android.os.Process.INVALID_UID;
    private final ConcurrentHashMap<IBinder, ICarrierPrivilegesCallback> callbacks = new ConcurrentHashMap<>();

    /** The carrier config of the slot changed (or the SIM): its certificate rules. */
    void config(PersistableBundle c) {
        UiccAccessRule[] r = c == null ? null : UiccAccessRule.decodeRulesFromCarrierConfig(c.getStringArray(CarrierConfigManager.KEY_CARRIER_CERTIFICATE_STRING_ARRAY));
        synchronized (this) { configRules = r == null ? Collections.emptyList() : Arrays.asList(r); }
        update();
    }
    /** handleSetTestOverrideRules: null clears the override, "" is an override without rules */
    void testRules(String rules) {
        synchronized (this) {
            testRules = rules == null ? null : rules.isEmpty() ? Collections.emptyList()
                    : Arrays.asList(UiccAccessRule.decodeRulesFromCarrierConfig(new String[] {rules}));
        }
        update();
    }
    /** UiccProfile.getCertsFromCarrierPrivilegeAccessRules: the certificates of the SIM's access rules, or of the test
     *  override; the SIM's own rules are not readable here, so without an override there are none (null). */
    synchronized List<String> simRuleCertificates() {
        if (testRules == null || testRules.isEmpty()) return null;
        List<String> l = new ArrayList<>();
        for (UiccAccessRule r : testRules) l.add(r.getCertificateHexString());
        return l;
    }
    void testCarrierService(String pkg) { synchronized (this) { testCarrierService = pkg; } update(); }
    /** A package was installed or removed. */
    void packagesChanged() { update(); }

    synchronized int statusForUid(int uid) {
        return uids.contains(android.os.UserHandle.getAppId(uid)) ? TelephonyManager.CARRIER_PRIVILEGE_STATUS_HAS_ACCESS : TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS;
    }
    synchronized int statusForPackage(String pkg) {
        if (pkg == null) return TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS;
        return pkgs.contains(pkg) ? TelephonyManager.CARRIER_PRIVILEGE_STATUS_HAS_ACCESS : TelephonyManager.CARRIER_PRIVILEGE_STATUS_NO_ACCESS;
    }
    synchronized boolean has(int uid) { return statusForUid(uid) == TelephonyManager.CARRIER_PRIVILEGE_STATUS_HAS_ACCESS; }
    synchronized List<String> packages() { return new ArrayList<>(pkgs); }
    synchronized String service() { return service; }
    synchronized int serviceUid() { return serviceUid; }

    /** getCurrentPrivilegedPackagesForAllUsers and maybeUpdatePrivilegedPackagesAndNotifyRegistrants */
    private void update() {
        List<UiccAccessRule> config, test; String testService;
        synchronized (this) { config = configRules; test = testRules; testService = testCarrierService; }
        TreeSet<String> p = new TreeSet<>(), eligible = new TreeSet<>(); TreeSet<Integer> u = new TreeSet<>();
        long t = Binder.clearCallingIdentity();
        try {
            if (test != null && !test.isEmpty() || !config.isEmpty())
                for (Pm.Pkg k : new ArrayList<>(Broker.pm.byName.values())) {
                    if (k.p == null) continue;
                    int s = status(k.name, certs(k.name), config, test, testService);
                    if (s == 0) continue;
                    if (s == 2) eligible.add(k.name);
                    p.add(k.name); u.add(k.uid);
                }
            String svc = null; int svcUid = android.os.Process.INVALID_UID;
            if (!eligible.isEmpty()) {   // getCarrierService: the first CarrierService of an eligible package
                @SuppressWarnings("unchecked") List<ResolveInfo> l = Broker.pm.queryIntentServices(new Intent(CarrierService.CARRIER_SERVICE_INTERFACE), null, 0, 0).getList();
                for (ResolveInfo r : l) {
                    String n = r.serviceInfo.packageName;
                    if (testService != null && !testService.equals(n)) continue;
                    if (eligible.contains(n)) { svc = n; svcUid = Broker.pm.byName.get(n).uid; break; }
                }
            }
            boolean privChanged, svcChanged;
            synchronized (this) {
                privChanged = !p.equals(pkgs) || !u.equals(uids);
                svcChanged = !Objects.equals(svc, service);
                pkgs = p; uids = u; service = svc; serviceUid = svcUid;
            }
            if (privChanged || svcChanged || !config.isEmpty() || test != null)
                D.log("broker: carrier privileges " + p + " carrier service " + svc + " (" + config.size() + " config rules" + (test != null ? ", " + test.size() + " test rules" : "") + ")");
            for (ICarrierPrivilegesCallback cb : callbacks.values()) {
                try {
                    if (privChanged) cb.onCarrierPrivilegesChanged(new ArrayList<>(p), u.stream().mapToInt(Integer::intValue).toArray());
                    if (svcChanged) cb.onCarrierServiceChanged(svc, svcUid);
                } catch (RemoteException e) { callbacks.values().remove(cb); }
            }
        } finally { Binder.restoreCallingIdentity(t); }
    }

    /** getPackagePrivilegedStatus: 0 not privileged, 1 by the carrier config, 2 eligible as carrier service (test rules,
     *  the test override of the carrier service package) */
    private static int status(String pkg, List<byte[]> certs, List<UiccAccessRule> config, List<UiccAccessRule> test, String testService) {
        for (byte[] c : certs) {
            if (test != null) {
                for (UiccAccessRule r : test) if (r.hasMatchingCertificateHashAndPackageName(c, pkg)) return 2;
            } else {
                for (UiccAccessRule r : config) if (r.hasMatchingCertificateHashAndPackageName(c, pkg)) return pkg.equals(testService) ? 2 : 1;
            }
        }
        return 0;
    }
    /** getCertsForPackage: the certificate hashes of the signers of the APK contents, else of the signing history */
    private static List<byte[]> certs(String pkg) {
        List<byte[]> l = new ArrayList<>();
        PackageInfo i = Broker.pm.getPackageInfo(pkg, PackageManager.GET_SIGNING_CERTIFICATES | PackageManager.GET_SIGNATURES, 0);
        if (i == null) return l;
        SigningInfo s = i.signingInfo;
        Signature[] sigs = s != null ? (s.hasMultipleSigners() ? s.getApkContentsSigners() : s.getSigningCertificateHistory()) : i.signatures;
        // the hashes the rules hold: SHA-256 and (older rules) SHA-1 of each certificate
        if (sigs != null) for (Signature x : sigs) { l.add(UiccAccessRule.getCertHash(x, "SHA-256")); l.add(UiccAccessRule.getCertHash(x, "SHA-1")); }
        return l;
    }

    /** TelephonyRegistry.addCarrierPrivilegesCallback: the state at once, then each change */
    void addCallback(ICarrierPrivilegesCallback cb) throws RemoteException {
        callbacks.put(cb.asBinder(), cb);
        List<String> p; int[] u; String svc; int svcUid;
        synchronized (this) { p = packages(); u = uids.stream().mapToInt(Integer::intValue).toArray(); svc = service(); svcUid = serviceUid(); }
        cb.onCarrierPrivilegesChanged(p, u);
        cb.onCarrierServiceChanged(svc, svcUid);
    }
    void removeCallback(ICarrierPrivilegesCallback cb) { callbacks.remove(cb.asBinder()); }
}
