package io.github.jimbambuli.ahl.appconfig;

import android.content.ContentProvider;
import android.content.ContentValues;
import android.database.Cursor;
import android.net.Uri;
import android.os.Bundle;
import android.os.IBinder;
import android.os.Parcel;
import android.os.RemoteException;
import android.os.ServiceManager;

/**
 * The starter's settings of an app (content://io.github.jimbambuli.apkstarter.config, call() only). Each call goes to the
 * service ahl.app_config of this process (AHL's broker) with the caller's identity: method, argument and extras in, the
 * result Bundle or the exception out. Who may call and what a method does is decided there.
 */
public final class ConfigProvider extends ContentProvider {
    private static final String SERVICE = "ahl.app_config";

    @Override
    public Bundle call(String method, String arg, Bundle extras) {
        IBinder b = ServiceManager.getService(SERVICE);
        if (b == null) throw new IllegalStateException("no service " + SERVICE);
        Parcel data = Parcel.obtain(), reply = Parcel.obtain();
        try {
            data.writeString(method);
            data.writeString(arg);
            data.writeBundle(extras);
            b.transact(IBinder.FIRST_CALL_TRANSACTION, data, reply, 0);
            reply.readException();
            return reply.readBundle(getClass().getClassLoader());
        } catch (RemoteException e) {
            throw e.rethrowAsRuntimeException();
        } finally {
            data.recycle();
            reply.recycle();
        }
    }

    @Override public boolean onCreate() { return true; }
    @Override public String getType(Uri uri) { return null; }
    @Override public Cursor query(Uri uri, String[] projection, String selection, String[] args, String order) { return null; }
    @Override public Uri insert(Uri uri, ContentValues values) { return null; }
    @Override public int update(Uri uri, ContentValues values, String selection, String[] args) { return 0; }
    @Override public int delete(Uri uri, String selection, String[] args) { return 0; }
}
