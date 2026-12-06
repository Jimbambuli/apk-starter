package ahl;

import android.content.ComponentName;
import android.content.Intent;
import android.content.ServiceConnection;
import android.os.Bundle;
import android.os.IBinder;
import android.os.PersistableBundle;
import android.os.RemoteException;
import android.os.ResultReceiver;
import android.service.carrier.CarrierIdentifier;
import android.service.carrier.CarrierService;
import android.service.carrier.ICarrierService;
import android.telephony.CarrierConfigManager;
import android.telephony.SubscriptionManager;
import android.telephony.TelephonyManager;
import com.android.internal.telephony.ICarrierConfigChangeListener;

import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/**
 * CarrierConfigLoader for the one slot: the configuration of the SIM (or of no SIM) from the default carrier config app
 * (com.android.carrierconfig, its CarrierService), asked when the SIM changes and merged over the platform defaults.
 * When an answer is in, ACTION_CARRIER_CONFIG_CHANGED goes out and the carrier config change listeners hear it.
 * Overrides (overrideConfig) are kept while the broker runs. No carrier app (carrier privileges come from the UICC
 * access rules, which ModemManager does not give).
 */
final class CarrierConfigs {
    static final String DEFAULT_APP = "com.android.carrierconfig";
    private static final long BIND_TIMEOUT_S = 30;   // CarrierConfigLoader.BIND_TIMEOUT_MILLIS

    private final CarrierPrivileges privileges;
    CarrierConfigs(CarrierPrivileges privileges) { this.privileges = privileges; }
    private final ExecutorService loader = Executors.newSingleThreadExecutor();
    private final ConcurrentHashMap<IBinder, ICarrierConfigChangeListener> listeners = new ConcurrentHashMap<>();
    private String key;                    // the identity the configuration was asked for ("" for no SIM)
    private PersistableBundle fromApp;     // its answer; null while asking or without the app
    private PersistableBundle overrides;   // overrideConfig (CTS, carrier tests): over everything, for the SIM's slot
    private CarrierIds.Carrier carrier = CarrierIds.UNKNOWN;
    private CarrierIdentifier asked;       // what the configuration was asked for (null: no SIM)

    /** getConfigForSubIdWithFeature: the defaults, the default app's configuration, KEY_CARRIER_CONFIG_APPLIED_BOOL. */
    synchronized PersistableBundle config(boolean sim) {
        PersistableBundle r = CarrierConfigManager.getDefaultConfig();
        boolean simLoaded = key != null && !key.isEmpty();   // the answer is the SIM's, else the one for no SIM
        PersistableBundle a = sim == simLoaded ? fromApp : null;
        if (a != null) r.putAll(a);
        if (sim && overrides != null) r.putAll(overrides);
        if (sim) r.putBoolean(CarrierConfigManager.KEY_CARRIER_CONFIG_APPLIED_BOOL, a != null);
        return r;
    }

    /** The SIM or its records changed: ask the default app again when the identity is another one. */
    void update(Modem.State s) {
        boolean sim = s.loaded();
        CarrierIds.Carrier c = sim ? CarrierIds.resolve(s.simOperator(), s.imsi(), s.iccId(), s.simName()) : CarrierIds.UNKNOWN;
        CarrierIdentifier id = null;
        if (sim) {   // getCarrierIdentifierForPhoneId
            String op = s.simOperator();
            id = new CarrierIdentifier(op.length() >= 3 ? op.substring(0, 3) : "", op.length() >= 3 ? op.substring(3) : "", s.simName(),
                    s.imsi(), "", "", c.id, c.specificId);
        }
        String k = id == null ? "" : id.toString() + "/" + s.imsi();
        synchronized (this) {
            if (k.equals(key)) return;
            key = k; fromApp = null; carrier = c; asked = id;
        }
        final CarrierIdentifier ask = id;
        loader.execute(() -> load(k, ask, c));
    }

    /** CarrierConfigLoader.notifyConfigChangedForSubId (updateConfigForPhoneId): the default app is asked again for the
     *  same SIM, then the change is told (ACTION_CARRIER_CONFIG_CHANGED, the listeners). */
    void reload() {
        String k; CarrierIdentifier id; CarrierIds.Carrier c;
        synchronized (this) {
            if (key == null) return;   // not asked yet: the first answer is told anyway
            k = key; id = asked; c = carrier; fromApp = null;
        }
        loader.execute(() -> load(k, id, c));
    }

    private void load(String k, CarrierIdentifier id, CarrierIds.Carrier c) {
        PersistableBundle got = null;
        try {
            android.content.Context ctx = D.systemContext();
            PersistableBundle[] answer = new PersistableBundle[1];
            CountDownLatch done = new CountDownLatch(1);
            ExecutorService ex = Executors.newSingleThreadExecutor();
            ServiceConnection sc = new ServiceConnection() {
                @Override public void onServiceConnected(ComponentName n, IBinder b) {
                    try {
                        ICarrierService.Stub.asInterface(b).getCarrierConfig(Modem.SLOT, id, new ResultReceiver(null) {
                            @Override protected void onReceiveResult(int code, Bundle data) {
                                if (code == CarrierService.ICarrierServiceWrapper.RESULT_OK && data != null) answer[0] = data.getParcelable(CarrierService.ICarrierServiceWrapper.KEY_CONFIG_BUNDLE, PersistableBundle.class);
                                done.countDown();
                            }
                        });
                    } catch (RemoteException e) { done.countDown(); }
                }
                @Override public void onServiceDisconnected(ComponentName n) { done.countDown(); }
            };
            Intent i = new Intent(CarrierService.CARRIER_SERVICE_INTERFACE).setPackage(DEFAULT_APP);
            if (ctx.bindService(i, android.content.Context.BIND_AUTO_CREATE, ex, sc)) {
                if (!done.await(BIND_TIMEOUT_S, TimeUnit.SECONDS)) D.log("broker: carrier config: no answer from " + DEFAULT_APP);
                ctx.unbindService(sc);
                got = answer[0];
            } else D.log("broker: carrier config: no " + DEFAULT_APP);
            ex.shutdown();
        } catch (Throwable e) { D.log("broker: carrier config: " + e); }
        synchronized (this) {
            if (!k.equals(key)) return;   // the SIM changed meanwhile: its own load follows
            fromApp = got;
        }
        D.log("broker: carrier config " + (got != null ? got.size() + " keys" : "defaults") + " for " + (id == null ? "no SIM" : id.getMcc() + id.getMnc()));
        changed(id != null, c);
    }

    /** broadcastConfigChangedIntent and TelephonyRegistry.notifyCarrierConfigChanged */
    private void changed(boolean sim, CarrierIds.Carrier c) {
        int sub = sim ? Modem.SUB : SubscriptionManager.INVALID_SUBSCRIPTION_ID;
        Intent i = new Intent(CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED)
                .addFlags(Intent.FLAG_RECEIVER_REGISTERED_ONLY_BEFORE_BOOT | Intent.FLAG_RECEIVER_FOREGROUND);
        if (sim) {
            i.putExtra(TelephonyManager.EXTRA_SPECIFIC_CARRIER_ID, c.specificId);
            SubscriptionManager.putPhoneIdAndSubIdExtra(i, Modem.SLOT, Modem.SUB);
            i.putExtra(TelephonyManager.EXTRA_CARRIER_ID, c.id);
        }
        privileges.config(sim ? config(true) : null);   // its certificate rules: carrier privileges
        i.putExtra(CarrierConfigManager.EXTRA_SLOT_INDEX, Modem.SLOT);
        i.putExtra(CarrierConfigManager.EXTRA_REBROADCAST_ON_UNLOCK, false);
        tell(sub, sim ? c.id : TelephonyManager.UNKNOWN_CARRIER_ID, sim ? c.specificId : TelephonyManager.UNKNOWN_CARRIER_ID);
        BroadcastQueue.system(i, false, Integer.MAX_VALUE);
    }

    /** overrideConfig: null clears the overrides, else they are added to the ones there; then the change is told */
    void override(PersistableBundle o) {
        CarrierIds.Carrier c;
        synchronized (this) {
            if (o == null) overrides = new PersistableBundle(); else if (overrides == null) overrides = o; else overrides.putAll(o);
            c = carrier;
        }
        changed(true, c);
    }
    /** TelephonyRegistry.notifyCarrierConfigChanged: the listeners only */
    void tell(int sub, int carrierId, int specificCarrierId) {
        for (ICarrierConfigChangeListener l : listeners.values()) {
            try { l.onCarrierConfigChanged(Modem.SLOT, sub, carrierId, specificCarrierId); }
            catch (RemoteException e) { listeners.values().remove(l); }
        }
    }
    void addListener(ICarrierConfigChangeListener l) { listeners.put(l.asBinder(), l); }
    void removeListener(ICarrierConfigChangeListener l) { listeners.remove(l.asBinder()); }
}
