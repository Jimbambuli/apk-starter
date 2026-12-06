package ahl;

import android.database.Cursor;
import android.provider.Telephony.CarrierId;
import android.telephony.TelephonyManager;

/**
 * CarrierResolver on AOSP's carrier list (carrier_list.pb, which TelephonyProvider's CarrierIdProvider loads into its
 * table "carrier_id"): the rule of the SIM with the highest score (CarrierMatchingRule.match) gives the specific carrier;
 * its parent, if it has one, is the carrier (MNO). The SIM's attributes that ModemManager tells: MCC/MNC, IMSI, ICCID, SPN;
 * rules that need GID1/GID2, PLMN, access rules or an APN do not match, as in CarrierResolver without those values.
 */
final class CarrierIds {
    private CarrierIds() {}
    private static final int SCORE_MCCMNC = 1 << 8, SCORE_IMSI_PREFIX = 1 << 7, SCORE_ICCID_PREFIX = 1 << 6, SCORE_SPN = 1 << 1;
    /** {carrier id, its name, specific id, its name} */
    static final class Carrier {
        final int id, specificId; final String name, specificName;
        Carrier(int id, String name, int specificId, String specificName) { this.id = id; this.name = name; this.specificId = specificId; this.specificName = specificName; }
    }
    static final Carrier UNKNOWN = new Carrier(TelephonyManager.UNKNOWN_CARRIER_ID, null, TelephonyManager.UNKNOWN_CARRIER_ID, null);
    private static String cached; private static Carrier last = UNKNOWN;

    static synchronized Carrier resolve(String mccmnc, String imsi, String iccid, String spn) {
        String key = mccmnc + "/" + imsi + "/" + iccid + "/" + spn;
        if (key.equals(cached)) return last;
        Carrier r = UNKNOWN;
        if (mccmnc.length() >= 5) {
            int best = -1, cid = TelephonyManager.UNKNOWN_CARRIER_ID, parent = TelephonyManager.UNKNOWN_CARRIER_ID; String name = null;
            try (Cursor c = query(CarrierId.All.MCCMNC + "=?", mccmnc)) {
                if (c == null || c.getCount() == 0) D.log("broker: phone: carrier list: " + (c == null ? "no provider" : "no rule for " + mccmnc));
                while (c != null && c.moveToNext()) {
                    int s = score(c, imsi, iccid, spn);
                    if (s <= best) continue;
                    best = s;
                    cid = c.getInt(c.getColumnIndexOrThrow(CarrierId.CARRIER_ID));
                    name = c.getString(c.getColumnIndexOrThrow(CarrierId.CARRIER_NAME));
                    parent = c.getInt(c.getColumnIndexOrThrow(CarrierId.PARENT_CARRIER_ID));
                }
            }
            if (best >= 0) r = parent > 0 ? new Carrier(parent, nameOf(parent), cid, name) : new Carrier(cid, name, cid, name);
        }
        cached = key; last = r;
        return r;
    }
    /** getCarrierIdFromMccMnc: the rule with only this MCC/MNC. */
    static int fromMccMnc(String mccmnc) {
        try (Cursor c = query(CarrierId.All.MCCMNC + "=? AND " + CarrierId.All.GID1 + " is NULL AND " + CarrierId.All.GID2 + " is NULL AND " + CarrierId.All.IMSI_PREFIX_XPATTERN
                + " is NULL AND " + CarrierId.All.SPN + " is NULL AND " + CarrierId.All.ICCID_PREFIX + " is NULL AND " + CarrierId.All.PLMN + " is NULL AND "
                + CarrierId.All.PRIVILEGE_ACCESS_RULE + " is NULL AND " + CarrierId.All.APN + " is NULL", mccmnc)) {
            return c != null && c.moveToNext() ? c.getInt(c.getColumnIndexOrThrow(CarrierId.CARRIER_ID)) : TelephonyManager.UNKNOWN_CARRIER_ID;
        }
    }
    private static String nameOf(int id) {
        try (Cursor c = query(CarrierId.CARRIER_ID + "=?", String.valueOf(id))) {
            return c != null && c.moveToNext() ? c.getString(c.getColumnIndexOrThrow(CarrierId.CARRIER_NAME)) : null;
        }
    }
    private static Cursor query(String where, String arg) {
        long t = android.os.Binder.clearCallingIdentity();
        try { return Broker.context.getContentResolver().query(CarrierId.All.CONTENT_URI, null, where, new String[] {arg}, null); }
        catch (RuntimeException e) { D.log("broker: phone: carrier list: " + e.getMessage()); return null; }
        finally { android.os.Binder.restoreCallingIdentity(t); }
    }
    /** CarrierMatchingRule.match against the SIM: -1 if an attribute of the rule does not match. */
    private static int score(Cursor c, String imsi, String iccid, String spn) {
        int s = SCORE_MCCMNC;
        for (String k : new String[] {CarrierId.All.GID1, CarrierId.All.GID2, CarrierId.All.PLMN, CarrierId.All.PRIVILEGE_ACCESS_RULE, CarrierId.All.APN})
            if (!c.isNull(c.getColumnIndexOrThrow(k)) && !c.getString(c.getColumnIndexOrThrow(k)).isEmpty()) return -1;
        String p = c.getString(c.getColumnIndexOrThrow(CarrierId.All.IMSI_PREFIX_XPATTERN));
        if (p != null) { if (!imsiPrefix(p, imsi)) return -1; s += SCORE_IMSI_PREFIX; }
        p = c.getString(c.getColumnIndexOrThrow(CarrierId.All.ICCID_PREFIX));
        if (p != null) { if (iccid.isEmpty() || !iccid.startsWith(p)) return -1; s += SCORE_ICCID_PREFIX; }
        p = c.getString(c.getColumnIndexOrThrow(CarrierId.All.SPN));
        if (p != null) { if (!p.equalsIgnoreCase(spn)) return -1; s += SCORE_SPN; }
        return s;
    }
    /** imsiPrefixMatch: 'x' stands for any digit. */
    private static boolean imsiPrefix(String pattern, String imsi) {
        if (imsi.length() < pattern.length()) return false;
        for (int i = 0; i < pattern.length(); i++) if (pattern.charAt(i) != 'x' && pattern.charAt(i) != 'X' && pattern.charAt(i) != imsi.charAt(i)) return false;
        return true;
    }
}
