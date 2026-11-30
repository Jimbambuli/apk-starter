package com.android.internal.appwidget;
public interface IAppWidgetService extends android.os.IInterface {
    int[] getAppWidgetIds(android.content.ComponentName provider) throws android.os.RemoteException;
    int[] getAppWidgetIdsForHost(String callingPackage, int hostId) throws android.os.RemoteException;
    void updateAppWidgetIds(String callingPackage, int[] ids, android.widget.RemoteViews views) throws android.os.RemoteException;
    void partiallyUpdateAppWidgetIds(String callingPackage, int[] ids, android.widget.RemoteViews views) throws android.os.RemoteException;
    void updateAppWidgetProvider(android.content.ComponentName provider, android.widget.RemoteViews views) throws android.os.RemoteException;
    void notifyAppWidgetViewDataChanged(String packageName, int[] ids, int viewId) throws android.os.RemoteException;
    android.os.Bundle getAppWidgetOptions(String callingPackage, int id) throws android.os.RemoteException;
    android.content.pm.ParceledListSlice getInstalledProvidersForProfile(int categoryFilter, int profileId, String packageName) throws android.os.RemoteException;
    android.appwidget.AppWidgetProviderInfo getAppWidgetInfo(String callingPackage, int id) throws android.os.RemoteException;
    boolean isRequestPinAppWidgetSupported() throws android.os.RemoteException;
    abstract class Stub extends android.os.Binder implements IAppWidgetService {
        public Stub() {}
        public android.os.IBinder asBinder() { return this; }
    }
}
