package io.github.jimbambuli.ahl.hello;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.database.MatrixCursor;
import android.net.Uri;
import android.os.Binder;
import android.os.Bundle;

/** Content provider of the test app io.github.jimbambuli.ahl.prov: one row (name, value, calling uid) and call("ping"). */
public class Prov extends ContentProvider {
    public static class Private extends Prov {}
    @Override public boolean onCreate() { System.err.println("PROV onCreate " + getClass().getSimpleName()); return true; }
    @Override public Cursor query(Uri uri, String[] proj, String sel, String[] args, String sort) {
        MatrixCursor c = new MatrixCursor(new String[] {"name", "value", "caller"});
        c.addRow(new Object[] {"answer", 42, Binder.getCallingUid()});
        return c;
    }
    @Override public Bundle call(String method, String arg, Bundle extras) {
        Bundle b = new Bundle(); b.putString("reply", method + "/" + arg + " from uid " + Binder.getCallingUid() + " pid " + Binder.getCallingPid()
                + " (own pid " + android.os.Process.myPid() + ")"); return b;
    }
    @Override public String getType(Uri uri) { return "vnd.android.cursor.item/vnd.ahl.answer"; }
    @Override public Uri insert(Uri uri, ContentValues v) { return null; }
    @Override public int delete(Uri uri, String s, String[] a) { return 0; }
    @Override public int update(Uri uri, ContentValues v, String s, String[] a) { return 0; }
}
