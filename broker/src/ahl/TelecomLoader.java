package ahl;

import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.IBinder;
import android.os.Looper;
import android.os.RemoteException;
import android.os.UserHandle;
import com.android.internal.telecom.IDeviceIdleControllerAdapter;
import com.android.internal.telecom.IInternalServiceRetriever;
import com.android.internal.telecom.ITelecomLoader;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/**
 * TelecomLoaderService: Telecom is AOSP's unchanged Telecom app (com.android.server.telecom, android.uid.system), whose
 * TelecomService runs in the system process, which is the broker (Am.inSystemProcess). The loader binds that service,
 * asks its ITelecomLoader for the ITelecomService (TelecomSystem is made then, on the main thread) and publishes it as
 * "telecom". As in AOSP the connection is made at the start when calls can come without an app (Telephony.startCalls);
 * otherwise on the first lookup of "telecom".
 */
final class TelecomLoader {
    private static final ComponentName SERVICE = new ComponentName("com.android.server.telecom", "com.android.server.telecom.components.TelecomService");
    private static final String ACTION = "com.android.ITelecomService";
    private static final long WAIT_MS = 30_000;
    private static final CountDownLatch PUBLISHED = new CountDownLatch(1);
    private static volatile IBinder telecom;
    private static boolean bound;

    private TelecomLoader() {}

    /** connectToTelecom: bind Telecom's service (BIND_IMPORTANT | BIND_FOREGROUND_SERVICE | BIND_AUTO_CREATE); returns at once. */
    static synchronized void connect() {
        if (bound) return;
        Intent i = new Intent(ACTION).setComponent(SERVICE);
        bound = Broker.context.bindServiceAsUser(i, new Connection(),
                Context.BIND_IMPORTANT | Context.BIND_FOREGROUND_SERVICE | Context.BIND_AUTO_CREATE, UserHandle.SYSTEM);
        if (!bound) D.log("broker: telecom: " + SERVICE.flattenToShortString() + " not found");
    }

    /** The lookup of "telecom": the published service, waited for (Telecom is made on the main thread, which cannot wait for itself). */
    static IBinder service() {
        connect();
        if (telecom == null && bound && Looper.myLooper() != Looper.getMainLooper()) {
            try { PUBLISHED.await(WAIT_MS, TimeUnit.MILLISECONDS); } catch (InterruptedException e) { Thread.currentThread().interrupt(); }
        }
        return telecom;
    }

    /** TelecomServiceConnection: on the main thread, as the loader in system_server. */
    private static final class Connection implements ServiceConnection {
        @Override public void onServiceConnected(ComponentName name, IBinder service) {
            try {
                publish(ITelecomLoader.Stub.asInterface(service));
            } catch (RemoteException | RuntimeException | LinkageError e) {   // not the end of the main thread
                D.log("broker: telecom: not started: " + android.util.Log.getStackTraceString(e));
            }
        }
        @Override public void onServiceDisconnected(ComponentName name) { D.log("broker: telecom: disconnected"); }
    }
    private static void publish(ITelecomLoader loader) throws RemoteException {
        // PackageManagerInternal.getSystemUiServiceComponent: the package of config_systemUIServiceComponent (none is installed here)
        String sysUi = ComponentName.unflattenFromString(Broker.context.getString(com.android.internal.R.string.config_systemUIServiceComponent)).getPackageName();
        IBinder b = loader.createTelecomService(new InternalServices(), sysUi).asBinder();
        telecom = b;
        Broker.SERVICES.put(Context.TELECOM_SERVICE, b);   // ServiceManager.addService
        D.log("broker: telecom: published");
        PUBLISHED.countDown();
    }

    /** InternalServiceRepository: what Telecom asks of the system server. Without Doze a temporary exemption from it changes nothing. */
    private static final class InternalServices extends IInternalServiceRetriever.Stub {
        private final IDeviceIdleControllerAdapter idle = new IDeviceIdleControllerAdapter.Stub() {
            @Override public void exemptAppTemporarilyForEvent(String pkg, long duration, int user, String reason) {}
        };
        @Override public IDeviceIdleControllerAdapter getDeviceIdleController() {
            if (android.os.Binder.getCallingUid() != android.os.Process.SYSTEM_UID) throw new SecurityException("SYSTEM ONLY API.");
            return idle;
        }
    }
}
