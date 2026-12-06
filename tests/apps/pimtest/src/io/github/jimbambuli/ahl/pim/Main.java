package io.github.jimbambuli.ahl.pim;

import android.app.Activity;
import android.content.ContentProviderOperation;
import android.content.ContentResolver;
import android.content.ContentUris;
import android.content.ContentValues;
import android.content.Intent;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.provider.CalendarContract;
import android.provider.CallLog;
import android.provider.ContactsContract;
import android.provider.ContactsContract.CommonDataKinds.Phone;
import android.provider.ContactsContract.CommonDataKinds.StructuredName;
import java.util.ArrayList;
import java.util.TimeZone;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * Contacts, call log and calendar as apps use them (public SDK only). Extra "url", comma separated commands, run one after
 * the other: cadd, cread, cupd, cdel (a local contact: insert, read, change, delete), calllog, calcal (a local calendar,
 * inserted as its sync adapter, as apps without an account do), calev (an event in 70 s with a reminder 1 minute before),
 * calwait (the reminder: EVENT_REMINDER and its CalendarAlerts row), calread, caldel, deny (what an app without the
 * permissions gets), pick (ACTION_PICK of a contact), then "next:PKG" starts PKG with what follows. Every result is a line "PIM ..." in the app's log.
 */
public class Main extends Activity {
    static void log(String s) { System.err.println("PIM " + s); }
    static final CountDownLatch REMINDED = new CountDownLatch(1);
    static final String NAME = "Anna Muster", NAME2 = "Anna Beispiel", PHONE = "+41790000001", TITLE = "AHL Termin";
    long rawId = -1, calId = -1, eventId = -1;
    CountDownLatch result;
    Intent resultData; int resultCode;

    interface X { Object run() throws Exception; }
    static void try_(String n, X x) {
        String r;
        try { r = String.valueOf(x.run()); } catch (Throwable e) { r = e.getClass().getSimpleName() + " " + e.getMessage(); }
        log(n + " = " + r);
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String cmd = getIntent().getStringExtra("url");
        log(getPackageName() + " cmd " + cmd);
        if (cmd == null) return;
        new Thread(() -> run(cmd.split(",")), "pim").start();
    }

    void run(String[] cs) {
        ContentResolver r = getContentResolver();
        for (int i = 0; i < cs.length; i++) {
            String c = cs[i];
            try {
                switch (c) {
                    case "cadd": cadd(r); break;
                    case "cread": cread(r, "cread"); break;
                    case "cupd": cupd(r); break;
                    case "cdel": cdel(r); break;
                    case "calllog": try_("calllog rows", () -> count(r.query(CallLog.Calls.CONTENT_URI, null, null, null, null))); break;
                    case "calcal": calcal(r); break;
                    case "calev": calev(r); break;
                    case "calwait": calwait(r); break;
                    case "calread": calread(r); break;
                    case "caldel": try_("caldel rows", () -> r.delete(ContentUris.withAppendedId(CalendarContract.Events.CONTENT_URI, eventId), null, null)); calread(r); break;
                    case "deny": deny(r); break;
                    case "pick": pick(r); break;
                    default:
                        if (c.startsWith("next:")) {
                            String rest = String.join(",", java.util.Arrays.copyOfRange(cs, i + 1, cs.length));
                            startActivity(new Intent().setClassName(c.substring(5), Main.class.getName()).putExtra("url", rest).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                            log("next " + c.substring(5));
                            return;
                        } else if (c.matches("[0-9]+")) Thread.sleep(Integer.parseInt(c));
                        else log("unknown " + c);
                }
            } catch (Throwable e) { log(c + " FAILED " + android.util.Log.getStackTraceString(e)); }
            log("done " + c);
        }
        log("done " + getPackageName());
    }

    static int count(Cursor c) { try (c) { return c == null ? -1 : c.getCount(); } }

    /** A contact without an account (local), as an app adds one: a raw contact with name and phone in one batch. */
    void cadd(ContentResolver r) throws Exception {
        ArrayList<ContentProviderOperation> ops = new ArrayList<>();
        ops.add(ContentProviderOperation.newInsert(ContactsContract.RawContacts.CONTENT_URI)
                .withValue(ContactsContract.RawContacts.ACCOUNT_TYPE, null).withValue(ContactsContract.RawContacts.ACCOUNT_NAME, null).build());
        ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI).withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, StructuredName.CONTENT_ITEM_TYPE).withValue(StructuredName.DISPLAY_NAME, NAME).build());
        ops.add(ContentProviderOperation.newInsert(ContactsContract.Data.CONTENT_URI).withValueBackReference(ContactsContract.Data.RAW_CONTACT_ID, 0)
                .withValue(ContactsContract.Data.MIMETYPE, Phone.CONTENT_ITEM_TYPE).withValue(Phone.NUMBER, PHONE).withValue(Phone.TYPE, Phone.TYPE_MOBILE).build());
        android.content.ContentProviderResult[] res = r.applyBatch(ContactsContract.AUTHORITY, ops);
        rawId = ContentUris.parseId(res[0].uri);
        log("cadd raw " + rawId + " results " + res.length);
    }

    /** The contact as apps read it: Phone (name, number), its contact through the lookup Uri, and a phone lookup. */
    void cread(ContentResolver r, String what) {
        try (Cursor c = r.query(Phone.CONTENT_URI, new String[] {Phone.DISPLAY_NAME, Phone.NUMBER, Phone.LOOKUP_KEY, Phone.CONTACT_ID},
                Phone.RAW_CONTACT_ID + "=?", new String[] {String.valueOf(rawId)}, null)) {
            if (c == null || !c.moveToFirst()) { log(what + " rows 0"); return; }
            Uri lookup = ContactsContract.Contacts.getLookupUri(c.getLong(3), c.getString(2));
            log(what + " " + c.getString(0) + " " + c.getString(1) + " lookup " + count(r.query(lookup, null, null, null, null))
                    + " phonelookup " + count(r.query(Uri.withAppendedPath(ContactsContract.PhoneLookup.CONTENT_FILTER_URI, Uri.encode(PHONE)), null, null, null, null)));
        }
    }

    void cupd(ContentResolver r) {
        int n = r.update(ContactsContract.Data.CONTENT_URI, values(StructuredName.DISPLAY_NAME, NAME2),
                ContactsContract.Data.RAW_CONTACT_ID + "=? AND " + ContactsContract.Data.MIMETYPE + "=?", new String[] {String.valueOf(rawId), StructuredName.CONTENT_ITEM_TYPE});
        log("cupd rows " + n);
        cread(r, "cupd read");
    }

    void cdel(ContentResolver r) {
        log("cdel rows " + r.delete(ContentUris.withAppendedId(ContactsContract.RawContacts.CONTENT_URI, rawId), null, null));
        cread(r, "cdel read");
    }

    static ContentValues values(Object... kv) {
        ContentValues v = new ContentValues();
        for (int i = 0; i < kv.length; i += 2) {
            Object o = kv[i + 1];
            if (o instanceof Long) v.put((String) kv[i], (Long) o); else if (o instanceof Integer) v.put((String) kv[i], (Integer) o); else v.put((String) kv[i], (String) o);
        }
        return v;
    }

    static Uri asSyncAdapter(Uri u) {
        return u.buildUpon().appendQueryParameter(CalendarContract.CALLER_IS_SYNCADAPTER, "true")
                .appendQueryParameter(CalendarContract.Calendars.ACCOUNT_NAME, "ahl").appendQueryParameter(CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL).build();
    }

    /** A local calendar (ACCOUNT_TYPE_LOCAL), inserted as its sync adapter. */
    void calcal(ContentResolver r) {
        Uri u = r.insert(asSyncAdapter(CalendarContract.Calendars.CONTENT_URI), values(CalendarContract.Calendars.ACCOUNT_NAME, "ahl",
                CalendarContract.Calendars.ACCOUNT_TYPE, CalendarContract.ACCOUNT_TYPE_LOCAL, CalendarContract.Calendars.NAME, "ahl",
                CalendarContract.Calendars.CALENDAR_DISPLAY_NAME, "AHL", CalendarContract.Calendars.CALENDAR_ACCESS_LEVEL, CalendarContract.Calendars.CAL_ACCESS_OWNER,
                CalendarContract.Calendars.OWNER_ACCOUNT, "ahl", CalendarContract.Calendars.VISIBLE, 1, CalendarContract.Calendars.SYNC_EVENTS, 1,
                CalendarContract.Calendars.CALENDAR_TIME_ZONE, TimeZone.getDefault().getID()));
        calId = ContentUris.parseId(u);
        log("calcal " + calId + " calendars " + count(r.query(CalendarContract.Calendars.CONTENT_URI, null, null, null, null)));
    }

    /** An event in 70 s for 30 minutes with a reminder (alert) 1 minute before it. */
    void calev(ContentResolver r) {
        long start = System.currentTimeMillis() + 70_000;
        Uri e = r.insert(CalendarContract.Events.CONTENT_URI, values(CalendarContract.Events.CALENDAR_ID, calId, CalendarContract.Events.TITLE, TITLE,
                CalendarContract.Events.DTSTART, start, CalendarContract.Events.DTEND, start + 30 * 60_000L,
                CalendarContract.Events.EVENT_TIMEZONE, TimeZone.getDefault().getID(), CalendarContract.Events.HAS_ALARM, 1));
        eventId = ContentUris.parseId(e);
        Uri m = r.insert(CalendarContract.Reminders.CONTENT_URI, values(CalendarContract.Reminders.EVENT_ID, eventId,
                CalendarContract.Reminders.MINUTES, 1, CalendarContract.Reminders.METHOD, CalendarContract.Reminders.METHOD_ALERT));
        log("calev event " + eventId + " reminder " + ContentUris.parseId(m));
    }

    /** The reminder: EVENT_REMINDER (Reminder) within 60 s, and the event's row in CalendarAlerts. */
    void calwait(ContentResolver r) throws Exception {
        log("calwait broadcast " + REMINDED.await(60, TimeUnit.SECONDS));
        try (Cursor c = r.query(CalendarContract.CalendarAlerts.CONTENT_URI, new String[] {CalendarContract.CalendarAlerts.TITLE, CalendarContract.CalendarAlerts.MINUTES},
                CalendarContract.CalendarAlerts.EVENT_ID + "=?", new String[] {String.valueOf(eventId)}, null)) {
            log("calwait alerts " + c.getCount() + (c.moveToFirst() ? " " + c.getString(0) + " minutes " + c.getInt(1) : ""));
        }
    }

    /** The event as calendar apps read it: Instances of the next hour. */
    void calread(ContentResolver r) {
        long now = System.currentTimeMillis();
        Uri.Builder b = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(b, now); ContentUris.appendId(b, now + 3_600_000L);
        StringBuilder s = new StringBuilder();
        try (Cursor c = r.query(b.build(), new String[] {CalendarContract.Instances.TITLE, CalendarContract.Instances.EVENT_ID}, null, null, null)) {
            while (c.moveToNext()) s.append(" ").append(c.getString(0)).append("#").append(c.getLong(1) == eventId ? "mine" : "other");
            log("calread instances " + c.getCount() + s);
        }
    }

    /** Without READ/WRITE_CONTACTS and READ/WRITE_CALENDAR: what the providers answer. */
    void deny(ContentResolver r) {
        try_("deny contacts read", () -> count(r.query(ContactsContract.Contacts.CONTENT_URI, null, null, null, null)));
        try_("deny contacts write", () -> r.insert(ContactsContract.RawContacts.CONTENT_URI, new ContentValues()));
        try_("deny calllog read", () -> count(r.query(CallLog.Calls.CONTENT_URI, null, null, null, null)));
        try_("deny calendar read", () -> count(r.query(CalendarContract.Calendars.CONTENT_URI, null, null, null, null)));
        try_("deny calendar write", () -> r.insert(CalendarContract.Events.CONTENT_URI, values(CalendarContract.Events.TITLE, "x")));
    }

    /** startActivityForResult on the UI thread; waits up to 60 s for onActivityResult. */
    boolean forResult(Intent i) throws Exception {
        result = new CountDownLatch(1);
        runOnUiThread(() -> {
            try { startActivityForResult(i, 1); } catch (Throwable e) { log("start FAILED " + e); result.countDown(); }
        });
        return result.await(60, TimeUnit.SECONDS);
    }

    @Override protected void onActivityResult(int q, int code, Intent data) {
        resultCode = code; resultData = data;
        log("result " + q + " " + code + " " + (data == null ? null : data.getData()));
        if (result != null) result.countDown();
    }

    /** ACTION_PICK of a contact (the Contacts app); the picked contact is read through the returned Uri (its grant). */
    void pick(ContentResolver r) throws Exception {
        log("pick returned " + forResult(new Intent(Intent.ACTION_PICK, ContactsContract.Contacts.CONTENT_URI)));
        if (resultData == null || resultData.getData() == null) return;
        try (Cursor c = r.query(resultData.getData(), new String[] {ContactsContract.Contacts.DISPLAY_NAME}, null, null, null)) {
            log("picked " + resultData.getData() + " name " + (c != null && c.moveToFirst() ? c.getString(0) : null));
        }
    }
}
