package probe;

/**
 * MidiManager's service: AOSP's MidiService (services.jar) unchanged, started as SystemServiceManager does for user 0. It
 * finds the apps' MidiDeviceService/MidiUmpDeviceService and connects apps to them; the desktop's MIDI ports come from
 * the ALSA sequencer (AlsaMidi).
 */
final class Midi {
    /** The broker's main thread does not run its Looper: the connections to the apps' services come on a thread of their own
     *  (also for AccountManagerService, WegcAccounts). */
    static final class Ctx extends android.content.ContextWrapper {
        final java.util.concurrent.Executor callbacks = java.util.concurrent.Executors.newSingleThreadExecutor(r -> new Thread(r, "midi"));
        Ctx(android.content.Context base) { super(base); }
        @Override public boolean bindServiceAsUser(android.content.Intent service, android.content.ServiceConnection conn, int flags, android.os.UserHandle user) {
            return getBaseContext().bindService(service, flags, callbacks, conn);
        }
        @Override public boolean bindServiceAsUser(android.content.Intent service, android.content.ServiceConnection conn, BindServiceFlags flags, android.os.UserHandle user) {
            return getBaseContext().bindService(service, flags, callbacks, conn);   // AccountManagerService's sessions
        }
    }

    static android.os.IBinder start() {
        try {
            com.android.server.midi.MidiService s = new com.android.server.midi.MidiService(new Ctx(Broker.context));
            java.lang.reflect.Method m = com.android.server.midi.MidiService.class.getDeclaredMethod("onStartOrUnlockUser",
                    com.android.server.SystemService.TargetUser.class, boolean.class);
            m.setAccessible(true);
            com.android.server.SystemService.TargetUser user = new com.android.server.SystemService.TargetUser(
                    new android.content.pm.UserInfo(0, null, android.content.pm.UserInfo.FLAG_PRIMARY | android.content.pm.UserInfo.FLAG_FULL));
            m.invoke(s, user, false);
            m.invoke(s, user, true);
            AlsaMidi.start(s);   // the desktop's MIDI devices (ALSA sequencer), as UsbAlsaManager adds USB ones
            return s;
        } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
    }
}
