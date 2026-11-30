package probe;

import android.hardware.input.IInputDeviceBatteryListener;
import android.hardware.input.IInputDeviceBatteryState;
import android.hardware.lights.Light;
import android.hardware.lights.LightState;
import android.os.*;
import android.os.vibrator.PrebakedSegment;
import android.os.vibrator.StepSegment;
import android.os.vibrator.VibrationEffectSegment;
import android.util.SparseArray;
import java.util.*;

/**
 * Vibration, lights and battery of input devices (the parts of AOSP's InputManagerService and BatteryController that need
 * the reader) and VibratorManagerService ("vibrator_manager"), whose one vibrator is an input device that only vibrates
 * (a phone's vibra: evdev force feedback without keys); without one there is no vibrator, as on a device without.
 */
final class Vibrations {
    static final int DEFAULT_MAGNITUDE = 192;   // InputManagerService.DEFAULT_VIBRATION_MAGNITUDE
    static final Map<IBinder, Token> TOKENS = new HashMap<>();
    static int nextToken = 1;

    static final class Token implements IBinder.DeathRecipient {
        final int device, value; final IBinder token;
        Token(int device, int value, IBinder token) { this.device = device; this.value = value; this.token = token; }
        @Override public void binderDied() { synchronized (TOKENS) { TOKENS.remove(token); } Input.nCancelVibrate(device, value); }
    }
    static Token token(int device, IBinder b) {
        synchronized (TOKENS) {
            Token t = TOKENS.get(b);
            if (t == null) {
                t = new Token(device, nextToken++, b);
                try { b.linkToDeath(t, 0); } catch (RemoteException e) { throw new IllegalStateException(e); }
                TOKENS.put(b, t);
            }
            return t;
        }
    }

    /** InputManagerService.VibrationInfo: steps only; prebaked effects as VibratorManagerService's fallbacks for devices without them. */
    static final class Info {
        long[] pattern = {}; int[] amplitudes = {}; int repeat = -1;
        Info(VibrationEffect effect) {
            if (!(effect instanceof VibrationEffect.Composed)) return;
            VibrationEffect.Composed c = (VibrationEffect.Composed) effect;
            List<Long> p = new ArrayList<>(); List<Integer> a = new ArrayList<>();
            int rep = c.getRepeatIndex(), at = -1;
            for (int i = 0; i < c.getSegments().size(); i++) {
                VibrationEffectSegment s = c.getSegments().get(i);
                if (rep == i) at = p.size();
                if (s instanceof StepSegment) {
                    float f = ((StepSegment) s).getAmplitude();
                    p.add(s.getDuration());
                    a.add(Float.compare(f, VibrationEffect.DEFAULT_AMPLITUDE) == 0 ? DEFAULT_MAGNITUDE : (int) (f * VibrationEffect.MAX_AMPLITUDE));
                } else if (s instanceof PrebakedSegment) {
                    long[] t = fallback(((PrebakedSegment) s).getEffectId());
                    for (int k = 0; k < t.length; k++) { p.add(t[k]); a.add(k % 2 == 0 ? 0 : DEFAULT_MAGNITUDE); }   // off, on, off ...
                } else { D.log("broker: vibration: segment " + s + " not supported"); return; }
            }
            pattern = new long[p.size()]; amplitudes = new int[p.size()]; repeat = at;
            for (int i = 0; i < pattern.length; i++) { pattern[i] = p.get(i); amplitudes[i] = a.get(i); }
        }
        /** VibrationSettings.getFallbackEffect */
        static long[] fallback(int id) {
            if (id == VibrationEffect.EFFECT_DOUBLE_CLICK) return new long[] {0, 30, 100, 30};
            int res = id == VibrationEffect.EFFECT_HEAVY_CLICK ? com.android.internal.R.array.config_longPressVibePattern
                    : id == VibrationEffect.EFFECT_TICK ? com.android.internal.R.array.config_clockTickVibePattern : com.android.internal.R.array.config_virtualKeyVibePattern;
            int[] r = android.content.res.Resources.getSystem().getIntArray(res);
            long[] t = new long[r.length];
            for (int i = 0; i < r.length; i++) t[i] = r[i];
            return t;
        }
    }

    static void vibrate(int device, VibrationEffect e, IBinder b) {
        Info i = new Info(e);
        Token t = token(device, b);
        if (i.pattern.length == 0) return;
        Input.nVibrate(device, i.pattern, null, new int[][] {i.amplitudes}, i.repeat, t.value);
    }
    static void vibrateCombined(int device, CombinedVibration v, IBinder b) {
        if (v instanceof CombinedVibration.Mono) { vibrate(device, ((CombinedVibration.Mono) v).getEffect(), b); return; }
        if (!(v instanceof CombinedVibration.Stereo)) { D.log("broker: vibration: only Mono and Stereo effects are supported"); return; }
        SparseArray<VibrationEffect> effects = ((CombinedVibration.Stereo) v).getEffects();
        int n = effects.size();
        int[] ids = new int[n]; int[][] amps = new int[n][];
        Info first = null;
        for (int k = 0; k < n; k++) {
            Info i = new Info(effects.valueAt(k));
            if (first == null) first = i;   // the pattern of all effects should be the same
            ids[k] = effects.keyAt(k); amps[k] = i.amplitudes;
        }
        if (first != null) Input.nVibrate(device, first.pattern, ids, amps, first.repeat, token(device, b).value);
    }
    static void cancel(int device, IBinder b) {
        Token t;
        synchronized (TOKENS) { t = TOKENS.get(b); }
        if (t != null && t.device == device) Input.nCancelVibrate(device, t.value);
    }

    // ---- lights
    static final Map<IBinder, Session> SESSIONS = new LinkedHashMap<>();
    static final class Session implements IBinder.DeathRecipient {
        final int device; final IBinder token; int[] ids; LightState[] states;
        Session(int device, IBinder token) { this.device = device; this.token = token; }
        @Override public void binderDied() { close(device, token); }
    }
    static List<Light> lights(int device) {
        int[] v = Input.nLights(device);
        List<Light> l = new ArrayList<>();
        int[] type = {Light.LIGHT_TYPE_INPUT, Light.LIGHT_TYPE_PLAYER_ID, Light.LIGHT_TYPE_KEYBOARD_BACKLIGHT, Light.LIGHT_TYPE_KEYBOARD_MIC_MUTE, Light.LIGHT_TYPE_KEYBOARD_VOLUME_MUTE};
        for (int i = 0; i < v.length; i += 4)
            l.add(new Light(v[i], Input.nLightName(device, v[i]), v[i + 2], type[v[i + 1]],
                    ((v[i + 3] & 1) != 0 ? Light.LIGHT_CAPABILITY_BRIGHTNESS : 0) | ((v[i + 3] & 2) != 0 ? Light.LIGHT_CAPABILITY_COLOR_RGB : 0)));
        return l;
    }
    static void apply(int device, int[] ids, LightState[] states) {
        for (Light l : lights(device))
            for (int i = 0; i < ids.length; i++) {
                if (ids[i] != l.getId()) continue;
                boolean player = l.getType() == Light.LIGHT_TYPE_PLAYER_ID;
                Input.nSetLight(device, ids[i], player, player ? states[i].getPlayerId() : states[i].getColor());
            }
    }
    static void open(int device, IBinder b) throws RemoteException {
        synchronized (SESSIONS) {
            if (SESSIONS.containsKey(b)) throw new IllegalStateException("already registered");
            Session s = new Session(device, b);
            b.linkToDeath(s, 0);
            SESSIONS.put(b, s);
        }
    }
    static void set(int device, int[] ids, LightState[] states, IBinder b) {
        if (ids.length != states.length) throw new IllegalArgumentException("lights and light states are not same length");
        synchronized (SESSIONS) {
            Session s = SESSIONS.get(b);
            if (s == null) throw new IllegalArgumentException("not registered");
            if (s.device != device) throw new IllegalStateException("Incorrect device ID");
            s.ids = ids; s.states = states;
        }
        apply(device, ids, states);
    }
    /** The session's lights go off; the next session's request applies (InputManagerService.closeLightSession). */
    static void close(int device, IBinder b) {
        synchronized (SESSIONS) {
            Session s = SESSIONS.remove(b);
            if (s == null) return;
            if (s.ids != null) {
                LightState[] off = new LightState[s.ids.length];
                Arrays.fill(off, new LightState(0));
                apply(device, s.ids, off);
            }
            if (!SESSIONS.isEmpty()) { Session n = SESSIONS.values().iterator().next(); if (n.ids != null) apply(n.device, n.ids, n.states); }
        }
    }

    // ---- battery (sysfs power_supply of the device, read by the reader)
    static final Map<IBinder, Object[]> BATTERY = new HashMap<>();   // listener -> {IInputDeviceBatteryListener, device -> last state}
    static IInputDeviceBatteryState battery(int device) {
        int[] v = Input.nBattery(device);
        IInputDeviceBatteryState s = new IInputDeviceBatteryState();
        s.deviceId = device; s.updateTime = SystemClock.uptimeMillis(); s.isPresent = v[0] >= 0;
        s.status = v[0] >= 0 ? v[1] : BatteryManager.BATTERY_STATUS_UNKNOWN;
        s.capacity = v[0] >= 0 ? v[0] / 100f : Float.NaN;
        return s;
    }
    static void addBattery(int device, IInputDeviceBatteryListener l) throws RemoteException {
        IInputDeviceBatteryState s = battery(device);
        synchronized (BATTERY) {
            Object[] e = BATTERY.get(l.asBinder());
            if (e == null) {
                BATTERY.put(l.asBinder(), e = new Object[] {l, new HashMap<Integer, IInputDeviceBatteryState>()});
                l.asBinder().linkToDeath(() -> { synchronized (BATTERY) { BATTERY.remove(l.asBinder()); } }, 0);
                if (poll == null) poll = Scheduling.TIMER.scheduleWithFixedDelay(Vibrations::pollBattery, 10, 10, java.util.concurrent.TimeUnit.SECONDS);   // POLLING_PERIOD_MILLIS
            }
            devices(e).put(device, s);
        }
        l.onBatteryStateChanged(s);
    }
    static java.util.concurrent.ScheduledFuture<?> poll;
    @SuppressWarnings("unchecked") static Map<Integer, IInputDeviceBatteryState> devices(Object[] e) { return (Map<Integer, IInputDeviceBatteryState>) e[1]; }
    static void removeBattery(int device, IInputDeviceBatteryListener l) {
        synchronized (BATTERY) {
            Object[] e = BATTERY.get(l.asBinder());
            if (e != null) { devices(e).remove(device); if (devices(e).isEmpty()) BATTERY.remove(l.asBinder()); }
        }
    }
    static void pollBattery() {
        synchronized (BATTERY) {
            for (Object[] e : new ArrayList<>(BATTERY.values()))
                for (Map.Entry<Integer, IInputDeviceBatteryState> d : devices(e).entrySet()) {
                    IInputDeviceBatteryState n = battery(d.getKey()), o = d.getValue();
                    if (n.isPresent == o.isPresent && n.status == o.status && Float.compare(n.capacity, o.capacity) == 0) continue;
                    d.setValue(n);
                    try { ((IInputDeviceBatteryListener) e[0]).onBatteryStateChanged(n); } catch (RemoteException x) { }
                }
            if (BATTERY.isEmpty() && poll != null) { poll.cancel(false); poll = null; }
        }
    }

    /** VibratorManagerService with the phone's vibra. */
    static final class Manager extends IVibratorManagerService.Stub {
        static final int ID = 0;
        Manager() { super(Broker.ENF); }
        @Override public boolean onTransact(int code, Parcel d, Parcel r, int f) throws RemoteException {
            try { return super.onTransact(code, d, r, f); } catch (AbstractMethodError e) { throw Broker.unimplemented(this, code); }
        }
        static int device() {
            Broker.service("input");
            for (android.view.InputDevice d : Input.devices) if (d.getSources() == 0 && Input.nVibratorIds(d.getId()).length > 0) return d.getId();
            return -1;
        }
        static void enforce() {
            if (Am.checkComponentPermission(android.Manifest.permission.VIBRATE, Binder.getCallingPid(), Binder.getCallingUid(), 0, -1, true) != 0)
                throw new SecurityException("uid " + Binder.getCallingUid() + " does not have android.permission.VIBRATE.");
        }
        public int[] getVibratorIds() { return device() < 0 ? new int[0] : new int[] {ID}; }
        public int getCapabilities() { return 0; }
        public VibratorInfo getVibratorInfo(int id) {
            return id != ID || device() < 0 ? null : new VibratorInfo.Builder(ID).setCapabilities(android.hardware.vibrator.IVibrator.CAP_AMPLITUDE_CONTROL).build();
        }
        public boolean isVibrating(int id) { int d = device(); return d >= 0 && Input.nIsVibrating(d); }
        public boolean registerVibratorStateListener(int id, IVibratorStateListener l) { return false; }
        public boolean unregisterVibratorStateListener(int id, IVibratorStateListener l) { return false; }
        public void vibrate(int uid, int deviceId, String pkg, CombinedVibration v, VibrationAttributes a, String reason, IBinder token) {
            enforce();
            int d = device();
            if (d < 0) return;
            D.log("broker: vibration from " + pkg);
            VibrationEffect e = v instanceof CombinedVibration.Mono ? ((CombinedVibration.Mono) v).getEffect()
                    : v instanceof CombinedVibration.Stereo ? ((CombinedVibration.Stereo) v).getEffects().valueAt(0) : null;
            if (e != null) Vibrations.vibrate(d, e, token);
        }
        public void cancelVibrate(int usageFilter, IBinder token) { enforce(); int d = device(); if (d >= 0) Vibrations.cancel(d, token); }
        public void performHapticFeedback(int uid, int deviceId, String pkg, int constant, int usage, String reason, int flags, int priv) {
            int d = device();
            if (d < 0 || constant == android.view.HapticFeedbackConstants.NO_HAPTICS) return;
            // HapticFeedbackVibrationProvider: long press is heavy, the clock and text ticks light, the rest clicks
            boolean heavy = constant == android.view.HapticFeedbackConstants.LONG_PRESS || constant == android.view.HapticFeedbackConstants.REJECT;
            boolean tick = constant == android.view.HapticFeedbackConstants.CLOCK_TICK || constant == android.view.HapticFeedbackConstants.TEXT_HANDLE_MOVE
                    || constant == android.view.HapticFeedbackConstants.SEGMENT_TICK || constant == android.view.HapticFeedbackConstants.SEGMENT_FREQUENT_TICK;
            Vibrations.vibrate(d, VibrationEffect.createPredefined(heavy ? VibrationEffect.EFFECT_HEAVY_CLICK : tick ? VibrationEffect.EFFECT_TICK : VibrationEffect.EFFECT_CLICK), this);
        }
        public void performHapticFeedbackForInputDevice(int uid, int deviceId, String pkg, int constant, int inputDevice, int source, String reason, int flags, int priv) {
            performHapticFeedback(uid, deviceId, pkg, constant, 0, reason, flags, priv);
        }
    }
}
