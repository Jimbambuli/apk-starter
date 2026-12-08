package io.github.jimbambuli.ahl.systest;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.PendingIntent;
import android.app.job.JobInfo;
import android.app.job.JobScheduler;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.media.AudioAttributes;
import android.media.AudioFormat;
import android.media.AudioManager;
import android.media.AudioRecord;
import android.media.AudioTrack;
import android.media.MediaPlayer;
import android.media.MediaRecorder;
import android.net.ConnectivityManager;
import android.net.LinkProperties;
import android.net.Network;
import android.net.NetworkCapabilities;
import android.os.Bundle;
import android.os.SystemClock;

/**
 * System test app (broker smoke "sys"): network (ConnectivityManager, DNS, HTTPS), audio (AudioTrack tone,
 * MediaPlayer ogg/mp3, SoundPool, ToneGenerator, audio effects, AudioRecord, AudioManager volume/focus), background work (JobScheduler, AlarmManager) and the
 * AndroidKeyStore (AES-GCM, HMAC, EC and RSA keys of the broker's keystore2).
 * Public SDK only; every result is a "SYS ..." line on stderr. Steps are selected by the intent extra
 * "io.github.jimbambuli.ahl.steps" (default: all, with "hold") so a single run of the smoke test covers everything.
 */
public class Main extends Activity {
    static void log(String s) { System.err.println("SYS " + s); }
    static String devs(android.media.AudioDeviceInfo[] d) {
        StringBuilder b = new StringBuilder();
        for (android.media.AudioDeviceInfo i : d)
            b.append('[').append(i.getType()).append(' ').append(i.isSink() ? "sink" : "source").append(" '").append(i.getProductName())
             .append("' addr '").append(i.getAddress()).append("' ch ").append(java.util.Arrays.toString(i.getChannelCounts()))
             .append(" rates ").append(java.util.Arrays.toString(i.getSampleRates())).append(" enc ").append(java.util.Arrays.toString(i.getEncodings())).append(']');
        return b.toString();
    }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String steps = getIntent().getStringExtra("io.github.jimbambuli.ahl.steps");
        final String st = steps == null ? "net,nsd,audio,jobs,keystore,hold" : steps;
        final Context app = getApplicationContext();
        log("start " + st);
        try { idle(app); } catch (Throwable e) { log("idle FAILED " + e); }
        try { links(app); } catch (Throwable e) { log("links FAILED " + e); }
        if (st.contains("hold")) Hold.start(app);
        if (st.contains("jobs")) jobs(app);   // first: they run while the other steps work
        new Thread(() -> {
            if (("," + st + ",").contains(",net,")) try { net(app); } catch (Throwable e) { log("net FAILED " + e); }
            if (st.contains("multinet")) try { multinet(app); } catch (Throwable e) { log("multinet FAILED " + e); e.printStackTrace(); }
            if (st.contains("vpn")) try { vpn(app); } catch (Throwable e) { log("vpn FAILED " + e); e.printStackTrace(); }
            if (st.contains("nsd")) try { nsd(app); } catch (Throwable e) { log("nsd FAILED " + e); e.printStackTrace(); }
            if (st.contains("audio")) try { audio(app); } catch (Throwable e) { log("audio FAILED " + e); }
            try { localSocket(); } catch (Throwable e) { log("localsocket FAILED " + e); e.printStackTrace(); }
            if (st.contains("keystore")) try { keystore(); } catch (Throwable e) { log("keystore FAILED " + e); e.printStackTrace(); }
            if (st.contains("audio")) try { ringtonePlayer(app); } catch (Throwable e) { log("ringtone FAILED " + e); e.printStackTrace(); }
            log("done");
        }, "systest").start();
    }

    @Override protected void onResume() {
        super.onResume();
        if (getIntent().getBooleanExtra("io.github.jimbambuli.ahl.headless", false)) finish();
    }

    // the desktop's pointer and keyboard in the app's window (smoke part e2e)
    @Override public boolean dispatchTouchEvent(android.view.MotionEvent e) {
        if (e.getActionMasked() != android.view.MotionEvent.ACTION_MOVE)
            log("touch " + android.view.MotionEvent.actionToString(e.getActionMasked()) + " task " + getTaskId());
        return super.dispatchTouchEvent(e);
    }

    @Override public boolean dispatchKeyEvent(android.view.KeyEvent e) {
        log("key " + (e.getAction() == android.view.KeyEvent.ACTION_DOWN ? "down " : "up ") + android.view.KeyEvent.keyCodeToString(e.getKeyCode()) + " task " + getTaskId());
        return super.dispatchKeyEvent(e);
    }

    /** Doze: the app is not exempt, sees no one who is and cannot make itself so; methods the hidden API policy keeps from
     *  an app of its target SDK are "hidden" (getMethod fails), as on a device. */
    static void idle(Context c) throws Exception {
        android.os.PowerManager pm = c.getSystemService(android.os.PowerManager.class);
        Object d = Class.forName("android.os.ServiceManager").getMethod("getService", String.class).invoke(null, "deviceidle");
        Object s = Class.forName("android.os.IDeviceIdleController$Stub").getMethod("asInterface", android.os.IBinder.class).invoke(null, d);
        Class<?> k = Class.forName("android.os.IDeviceIdleController");
        String r = "";
        for (String m : new String[] {"addPowerSaveWhitelistApp", "removePowerSaveWhitelistApp", "exitIdle"})
            r += " " + call(k, s, m, new Class<?>[] {String.class}, c.getPackageName());
        r += " " + call(k, s, "whitelistAppTemporarily", new Class<?>[] {String.class, int.class, int.class, String.class}, c.getPackageName(), 0, 0, "");
        String list;
        try { list = "" + ((String[]) k.getMethod("getFullPowerWhitelist").invoke(s)).length; }
        catch (NoSuchMethodException e) { list = "hidden"; }
        log("idle ignoring " + pm.isIgnoringBatteryOptimizations(c.getPackageName()) + " mode " + pm.isDeviceIdleMode() + " list " + list + r);
    }

    static String call(Class<?> k, Object s, String m, Class<?>[] types, Object... args) {
        try { k.getMethod(m, types).invoke(s, args); return "allowed"; }
        catch (NoSuchMethodException e) { return "hidden"; }
        catch (java.lang.reflect.InvocationTargetException e) { return e.getCause().getClass().getSimpleName(); }
        catch (IllegalAccessException e) { return "IllegalAccessException"; }
    }

    /** Web links: the app's hosts, none verified or selected; no state of a package that is not there. */
    static void links(Context c) throws Exception {
        android.content.pm.verify.domain.DomainVerificationManager m = c.getSystemService(android.content.pm.verify.domain.DomainVerificationManager.class);
        android.content.pm.verify.domain.DomainVerificationUserState s = m.getDomainVerificationUserState(c.getPackageName());
        String none = "found";
        try { m.getDomainVerificationUserState("org.example.none"); } catch (android.content.pm.PackageManager.NameNotFoundException e) { none = "not found"; }
        log("links allowed " + s.isLinkHandlingAllowed() + " " + s.getHostToStateMap() + " " + s.getPackageName() + " other " + none);
    }

    static String caps(NetworkCapabilities nc) {
        if (nc == null) return "null";
        return "wifi=" + nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) + " ethernet=" + nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)
                + " internet=" + nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)
                + " validated=" + nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)
                + " notMetered=" + nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_METERED);
    }

    static void net(Context c) throws Exception {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        Network n = cm.getActiveNetwork();
        log("net active " + n + " " + caps(cm.getNetworkCapabilities(n)));
        android.net.NetworkInfo ni = cm.getActiveNetworkInfo();
        log("net info " + (ni == null ? "null" : ni.getTypeName() + " connected=" + ni.isConnected()) + " metered=" + cm.isActiveNetworkMetered());
        LinkProperties lp = cm.getLinkProperties(n);
        log("net link " + (lp == null ? "null" : "iface=" + lp.getInterfaceName() + " addrs=" + lp.getLinkAddresses().size()
                + " dns=" + lp.getDnsServers().size() + " routes=" + lp.getRoutes().size()));
        final java.util.concurrent.CountDownLatch avail = new java.util.concurrent.CountDownLatch(1);
        cm.registerDefaultNetworkCallback(new ConnectivityManager.NetworkCallback() {
            boolean lost;
            @Override public void onAvailable(Network net) { log("net callback onAvailable " + net); avail.countDown(); if (lost) Hold.release("network back"); }
            @Override public void onCapabilitiesChanged(Network net, NetworkCapabilities nc) { log("net callback onCapabilitiesChanged " + caps(nc)); }
            @Override public void onLinkPropertiesChanged(Network net, LinkProperties l) { log("net callback onLinkPropertiesChanged iface=" + l.getInterfaceName()); }
            @Override public void onLost(Network net) { log("net callback onLost " + net); lost = true; }
        });
        log("net callback registered, available " + avail.await(5, java.util.concurrent.TimeUnit.SECONDS));
        // every network with internet, as a listen gets them: one per interface of the host
        cm.registerNetworkCallback(new android.net.NetworkRequest.Builder().build(), new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network net) { log("net listen onAvailable " + net + " " + caps(cm.getNetworkCapabilities(net)) + " all=" + cm.getAllNetworks().length); }
            @Override public void onLost(Network net) { log("net listen onLost " + net + " all=" + cm.getAllNetworks().length); }
        });
        String host = System.getProperty("ahl.systest.host", "example.org");
        long t = SystemClock.elapsedRealtime();
        java.net.InetAddress[] a = java.net.InetAddress.getAllByName(host);
        log("net dns " + host + " -> " + a.length + " addresses in " + (SystemClock.elapsedRealtime() - t) + " ms");
        if (n != null) log("net dns via network " + n.getAllByName(host).length + " addresses");
        // DnsResolver: the raw answer of a query (AAAA and A as InetAddresses)
        java.util.concurrent.CountDownLatch dq = new java.util.concurrent.CountDownLatch(2);
        android.net.DnsResolver.Callback<byte[]> raw = new android.net.DnsResolver.Callback<byte[]>() {
            @Override public void onAnswer(byte[] answer, int rcode) { log("net dnsresolver raw rcode " + rcode + " answer " + (answer.length > 12) + " " + ((answer[6] << 8) | (answer[7] & 0xff)) + " records"); dq.countDown(); }
            @Override public void onError(android.net.DnsResolver.DnsException e) { log("net dnsresolver raw error " + e.code + " " + e); dq.countDown(); }
        };
        android.net.DnsResolver.getInstance().rawQuery(n, host, android.net.DnsResolver.CLASS_IN, android.net.DnsResolver.TYPE_A, android.net.DnsResolver.FLAG_EMPTY, Runnable::run, null, raw);
        android.net.DnsResolver.getInstance().query(n, host, android.net.DnsResolver.FLAG_EMPTY, Runnable::run, null, new android.net.DnsResolver.Callback<java.util.List<java.net.InetAddress>>() {
            @Override public void onAnswer(java.util.List<java.net.InetAddress> answer, int rcode) { log("net dnsresolver query rcode " + rcode + " " + answer.size() + " addresses"); dq.countDown(); }
            @Override public void onError(android.net.DnsResolver.DnsException e) { log("net dnsresolver query error " + e.code + " " + e); dq.countDown(); }
        });
        log("net dnsresolver answered " + dq.await(10, java.util.concurrent.TimeUnit.SECONDS));
        java.net.URL u = new java.net.URL("https://" + host + "/");
        javax.net.ssl.HttpsURLConnection h = (javax.net.ssl.HttpsURLConnection) (n != null ? n.openConnection(u) : u.openConnection());
        h.setConnectTimeout(10000); h.setReadTimeout(10000);
        int code = h.getResponseCode();
        byte[] buf = new byte[65536]; int len = 0, r;
        java.io.InputStream in = h.getInputStream();
        while ((r = in.read(buf)) > 0) len += r;
        log("net https " + u + " -> " + code + " " + len + " bytes cipher " + h.getCipherSuite());
        h.disconnect();
    }

    static short[] sine(int rate, double freq, double secs) {
        short[] s = new short[(int) (rate * secs)];
        for (int i = 0; i < s.length; i++) s[i] = (short) (12000 * Math.sin(2 * Math.PI * freq * i / rate));
        return s;
    }

    /** The system's ringtone player (AudioManager.getRingtonePlayer, SystemUI's RingtonePlayer): another process, the
     *  title of a URI without a provider, nothing playing for a new token, asynchronous playback for the system only (stopAsync
     *  is oneway: the player refuses it, the caller sees no exception). */
    static void ringtonePlayer(Context c) throws Exception {
        Object p = AudioManager.class.getMethod("getRingtonePlayer").invoke(c.getSystemService(AudioManager.class));
        if (p == null) { log("ringtone player null"); return; }
        Class<?> k = Class.forName("android.media.IRingtonePlayer");
        android.os.IBinder b = (android.os.IBinder) k.getMethod("asBinder").invoke(p);
        String title = (String) k.getMethod("getTitle", android.net.Uri.class).invoke(p, android.net.Uri.parse("file:///ahl/ringtones/tone660.ogg"));
        boolean playing = (Boolean) k.getMethod("isPlaying", android.os.IBinder.class).invoke(p, new android.os.Binder());
        String async;
        try { k.getMethod("stopAsync").invoke(p); async = "allowed"; }
        catch (java.lang.reflect.InvocationTargetException e) { async = e.getCause().getClass().getSimpleName(); }
        log("ringtone player remote " + (b.queryLocalInterface("android.media.IRingtonePlayer") == null) + " title " + title + " playing " + playing + " async " + async);
    }

    static void audio(Context c) throws Exception {
        AudioManager am = c.getSystemService(AudioManager.class);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        am.setStreamVolume(AudioManager.STREAM_MUSIC, max / 2, 0);
        log("audio volume music " + am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + max);
        AudioAttributes attrs = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        android.media.AudioFocusRequest fr = new android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(f -> log("audio focus change " + f)).build();
        log("audio focus request " + am.requestAudioFocus(fr));

        // 0. devices (audio ports of the sound server): what is there, then one plugged in and out (sys.sh, pactl) through an AudioDeviceCallback
        log("audio devices out " + devs(am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)) + " in " + devs(am.getDevices(AudioManager.GET_DEVICES_INPUTS)));
        log("audio devices for media " + devs(am.getAudioDevicesForAttributes(attrs).toArray(new android.media.AudioDeviceInfo[0])));   // where the policy routes it
        final java.util.concurrent.CountDownLatch plugged = new java.util.concurrent.CountDownLatch(1), unplugged = new java.util.concurrent.CountDownLatch(1);
        android.os.HandlerThread cbt = new android.os.HandlerThread("devcb"); cbt.start();
        android.media.AudioDeviceCallback cb = new android.media.AudioDeviceCallback() {
            @Override public void onAudioDevicesAdded(android.media.AudioDeviceInfo[] d) { log("audio devcb added " + devs(d)); if (plugged.getCount() == 1 && unplugged.getCount() == 1 && d.length == 1) plugged.countDown(); }
            @Override public void onAudioDevicesRemoved(android.media.AudioDeviceInfo[] d) { log("audio devcb removed " + devs(d)); unplugged.countDown(); }
        };
        am.registerAudioDeviceCallback(cb, new android.os.Handler(cbt.getLooper()));
        SystemClock.sleep(300);   // the first onAudioDevicesAdded (all devices) before the plug
        log("audio devcb registered");
        log("audio devcb plug " + plugged.await(10, java.util.concurrent.TimeUnit.SECONDS) + " unplug " + unplugged.await(10, java.util.concurrent.TimeUnit.SECONDS));
        am.unregisterAudioDeviceCallback(cb); cbt.quitSafely();

        // 0b. communication route (AudioDeviceBroker): the outputs that may carry a call, the one in use, choosing and clearing
        // one; Bluetooth SCO without a headset (CONNECTING, then DISCONNECTED); settings of a device without a vibrator
        java.util.List<android.media.AudioDeviceInfo> comm = am.getAvailableCommunicationDevices();
        StringBuilder ct = new StringBuilder();
        for (android.media.AudioDeviceInfo d : comm) ct.append(ct.length() == 0 ? "" : ",").append(d.getType());
        android.media.AudioDeviceInfo cd0 = am.getCommunicationDevice();
        boolean cset = !comm.isEmpty() && am.setCommunicationDevice(comm.get(0));
        android.media.AudioDeviceInfo cd1 = am.getCommunicationDevice();
        boolean speaker = am.isSpeakerphoneOn();
        am.clearCommunicationDevice();
        log("audio comm types [" + ct + "] current " + (cd0 == null ? 0 : cd0.getType()) + " set " + cset + " now " + (cd1 == null ? 0 : cd1.getType())
                + " speaker " + speaker + " cleared " + am.isSpeakerphoneOn());
        java.util.List<Integer> sco = new java.util.concurrent.CopyOnWriteArrayList<>();
        java.util.concurrent.CountDownLatch scoEnd = new java.util.concurrent.CountDownLatch(1);
        android.os.HandlerThread rt = new android.os.HandlerThread("sco"); rt.start();
        android.content.BroadcastReceiver scoRcv = new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context x, Intent i) {
                int v = i.getIntExtra(AudioManager.EXTRA_SCO_AUDIO_STATE, -2);
                sco.add(v);
                if (v == AudioManager.SCO_AUDIO_STATE_DISCONNECTED) scoEnd.countDown();
            }
        };
        c.registerReceiver(scoRcv, new android.content.IntentFilter(AudioManager.ACTION_SCO_AUDIO_STATE_UPDATED), null, new android.os.Handler(rt.getLooper()), Context.RECEIVER_EXPORTED);
        am.startBluetoothSco();
        boolean scoDone = scoEnd.await(5, java.util.concurrent.TimeUnit.SECONDS);
        am.stopBluetoothSco();
        c.unregisterReceiver(scoRcv); rt.quitSafely();
        log("audio sco states " + sco + " done " + scoDone + " on " + am.isBluetoothScoOn());
        log("audio vibrate ringer " + am.getVibrateSetting(AudioManager.VIBRATE_TYPE_RINGER) + " should " + am.shouldVibrate(AudioManager.VIBRATE_TYPE_RINGER)
                + " surround ac3 " + am.isSurroundFormatEnabled(AudioFormat.ENCODING_AC3));

        // 1. AudioTrack, streaming mode: 440 Hz, 1.5 s
        int rate = 48000;
        int min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioTrack t = new AudioTrack.Builder().setAudioAttributes(attrs)
                .setAudioFormat(new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build())
                .setBufferSizeInBytes(Math.max(min, 9600)).setTransferMode(AudioTrack.MODE_STREAM).build();
        log("audio track state " + t.getState() + " min " + min + " rate " + t.getSampleRate());
        t.play();
        short[] s = sine(rate, 440, 1.5);
        int w = t.write(s, 0, s.length);
        SystemClock.sleep(300);
        log("audio track wrote " + w + " head " + t.getPlaybackHeadPosition());
        t.stop(); t.release();

        // 2. MediaPlayer: ogg (660 Hz) and mp3 (880 Hz) from the APK's assets
        for (String f : new String[] {"tone660.ogg", "tone880.mp3"}) {
            final java.util.concurrent.CountDownLatch done = new java.util.concurrent.CountDownLatch(1);
            MediaPlayer mp = new MediaPlayer();
            mp.setAudioAttributes(attrs);
            android.content.res.AssetFileDescriptor afd = c.getAssets().openFd(f);
            mp.setDataSource(afd.getFileDescriptor(), afd.getStartOffset(), afd.getLength());
            mp.setOnCompletionListener(p -> done.countDown());
            mp.setOnErrorListener((p, what, extra) -> { log("audio player error " + what + " " + extra); done.countDown(); return true; });
            mp.prepare();
            log("audio player " + f + " duration " + mp.getDuration() + " ms");
            mp.start();
            boolean ok = done.await(5, java.util.concurrent.TimeUnit.SECONDS);
            log("audio player " + f + " completed " + ok + " position " + mp.getCurrentPosition());
            mp.release();
        }

        // 2b. SoundPool: the 660 Hz ogg at rate 2 (1320 Hz, 0.75 s), loaded asynchronously (OnLoadComplete)
        android.media.SoundPool sp = new android.media.SoundPool.Builder().setMaxStreams(4).setAudioAttributes(attrs).build();
        final java.util.concurrent.CountDownLatch loaded = new java.util.concurrent.CountDownLatch(1);
        final int[] st = {-1};
        sp.setOnLoadCompleteListener((pool, id, status) -> { st[0] = status; loaded.countDown(); });
        int sid = sp.load(c.getAssets().openFd("tone660.ogg"), 1);
        boolean lok = loaded.await(5, java.util.concurrent.TimeUnit.SECONDS);
        int stream = sp.play(sid, 1f, 1f, 1, 0, 2f);
        log("audio soundpool sample " + sid + " loaded " + lok + " status " + st[0] + " stream " + stream
                + " unloaded-play " + sp.play(sid + 99, 1f, 1f, 1, 0, 1f));
        SystemClock.sleep(1000);
        sp.release();

        // 2c. ToneGenerator: the dial tone of the default table (425 Hz), 0.6 s
        android.media.ToneGenerator tg = new android.media.ToneGenerator(AudioManager.STREAM_MUSIC, 100);
        log("audio tone started " + tg.startTone(android.media.ToneGenerator.TONE_SUP_DIAL, 600) + " session " + (tg.getAudioSessionId() != 0));
        SystemClock.sleep(900);
        tg.release();

        // 2d. audio effects: AOSP's software effects as on a device (queryEffects, isAvailable). Measured: an Equalizer on a
        // track's session with all bands at their minimum, as the Visualizer after it in the chain sees it (RMS in mB), and an
        // echo canceller on a record session whose far end plays the source's own 330 Hz (RMS of the recording)
        android.media.audiofx.AudioEffect.Descriptor[] fx = android.media.audiofx.AudioEffect.queryEffects();
        String vis;
        try { new android.media.audiofx.Visualizer(0).release(); vis = "created"; } catch (Throwable e) { vis = e.getClass().getSimpleName(); }
        log("audio effects " + (fx == null ? "null" : fx.length) + " ns " + android.media.audiofx.NoiseSuppressor.isAvailable()
                + " aec " + android.media.audiofx.AcousticEchoCanceler.isAvailable() + " agc " + android.media.audiofx.AutomaticGainControl.isAvailable()
                + " visualizer " + vis);
        AudioFormat mono = new AudioFormat.Builder().setSampleRate(rate).setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build();
        AudioTrack et = new AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(mono).setBufferSizeInBytes(Math.max(min, 9600))
                .setTransferMode(AudioTrack.MODE_STREAM).build();
        android.media.audiofx.Equalizer eq = new android.media.audiofx.Equalizer(0, et.getAudioSessionId());
        android.media.audiofx.Visualizer v = new android.media.audiofx.Visualizer(et.getAudioSessionId());
        v.setMeasurementMode(android.media.audiofx.Visualizer.MEASUREMENT_MODE_PEAK_RMS);
        v.setEnabled(true);
        android.media.audiofx.Visualizer.MeasurementPeakRms peakRms = new android.media.audiofx.Visualizer.MeasurementPeakRms();
        short[] k = sine(rate, 1000, 0.5);
        et.play();   // each measurement after 1.5 s of the tone: the Visualizer's window has the tone only
        for (int i = 0; i < 3; i++) et.write(k, 0, k.length);
        v.getMeasurementPeakRms(peakRms);
        int before = peakRms.mRms;
        short low = eq.getBandLevelRange()[0];
        for (short b = 0; b < eq.getNumberOfBands(); b++) eq.setBandLevel(b, low);
        eq.setEnabled(true);
        for (int i = 0; i < 3; i++) et.write(k, 0, k.length);
        v.getMeasurementPeakRms(peakRms);
        log("audio effects equalizer bands " + eq.getNumberOfBands() + " level " + low + " rms " + before + " -> " + peakRms.mRms + " mB");
        et.stop(); v.release(); eq.release(); et.release();
        if (c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED) {
            AudioRecord er = new AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate, AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT, 9600);
            android.media.audiofx.AcousticEchoCanceler aec = android.media.audiofx.AcousticEchoCanceler.create(er.getAudioSessionId());
            AudioTrack far = new AudioTrack.Builder().setAudioAttributes(attrs).setAudioFormat(mono).setBufferSizeInBytes(9600)
                    .setTransferMode(AudioTrack.MODE_STREAM).build();
            short[] tone = sine(rate, 330, 0.1), got = new short[rate / 10];
            long[] rms = new long[2];
            for (int pass = 0; pass < 2; pass++) {   // 4 s each, without and with the echo canceller; the last second counts
                aec.setEnabled(pass == 1);
                er.startRecording(); far.play();
                double sum = 0; int n = 0;
                for (int i = 0; i < 40; i++) {
                    far.write(tone, 0, tone.length);
                    int r = er.read(got, 0, got.length);
                    if (i >= 30) for (int j = 0; j < r; j++) { sum += (double) got[j] * got[j]; n++; }
                }
                far.stop(); er.stop();
                rms[pass] = Math.round(Math.sqrt(sum / Math.max(1, n)));
            }
            log("audio effects echo canceller rms " + rms[0] + " -> " + rms[1]);
            aec.release(); far.release(); er.release();
        }

        // 3. AudioRecord: 1 s from the default source, RMS of the samples (without RECORD_AUDIO: not initialized, as on Android)
        int rmin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(rmin, 9600));
        log("audio record state " + rec.getState() + " min " + rmin + " permission "
                + (c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED));
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) { rec.release(); am.abandonAudioFocusRequest(fr); return; }
        // recording configurations (AudioRecordingMonitor): the callback sees this record start, the active ones include it
        java.util.List<Integer> recCb = new java.util.concurrent.CopyOnWriteArrayList<>();
        android.os.HandlerThread rct = new android.os.HandlerThread("rec"); rct.start();
        AudioManager.AudioRecordingCallback rcb = new AudioManager.AudioRecordingCallback() {
            @Override public void onRecordingConfigChanged(java.util.List<android.media.AudioRecordingConfiguration> l) { recCb.add(l.size()); }
        };
        am.registerAudioRecordingCallback(rcb, new android.os.Handler(rct.getLooper()));
        rec.startRecording();
        for (int i = 0; i < 50 && am.getActiveRecordingConfigurations().isEmpty(); i++) SystemClock.sleep(10);   // a oneway report
        android.media.AudioRecordingConfiguration mine = rec.getActiveRecordingConfiguration();
        log("audio recording configs " + am.getActiveRecordingConfigurations().size() + " mine " + (mine == null ? "null" : mine.getClientAudioSource()
                + " " + mine.getClientFormat().getSampleRate() + " session " + (mine.getClientAudioSessionId() == rec.getAudioSessionId())));
        // 1.5 s read; analysed: 1 s from the first sound (a capture stream may begin with silence: PipeWire gives 4096
        // zero frames before the source's first, also to parec)
        short[] in = new short[rate * 3 / 2];
        int got = 0;
        while (got < in.length) { int r = rec.read(in, got, in.length - got); if (r <= 0) { log("audio record read " + r); break; } got += r; }
        rec.stop();
        for (int i = 0; i < 50 && (!am.getActiveRecordingConfigurations().isEmpty() || recCb.size() < 2); i++) SystemClock.sleep(10);
        log("audio recording configs after stop " + am.getActiveRecordingConfigurations().size() + " callbacks " + recCb);
        am.unregisterAudioRecordingCallback(rcb); rct.quitSafely();
        // the microphone muted (AudioManager.setMicrophoneMute): the record stream is silent
        am.setMicrophoneMute(true);
        boolean muted = am.isMicrophoneMute();
        rec.startRecording();
        short[] mute = new short[rate / 2];
        int mg = 0;
        while (mg < mute.length) { int r = rec.read(mute, mg, mute.length - mg); if (r <= 0) break; mg += r; }
        rec.stop(); rec.release();
        am.setMicrophoneMute(false);
        double ms = 0; for (int i = mg / 2; i < mg; i++) ms += (double) mute[i] * mute[i];
        log("audio mic muted " + muted + " then " + am.isMicrophoneMute() + " rms " + Math.round(Math.sqrt(ms / Math.max(1, mg - mg / 2))));
        int lead = 0;
        while (lead < got && in[lead] == 0) lead++;
        int end = Math.min(got, lead + rate);
        double sum = 0; int zc = 0;
        for (int i = lead; i < end; i++) { sum += (double) in[i] * in[i]; if (i > lead && (in[i - 1] < 0) != (in[i] < 0)) zc++; }
        log("audio record lead silence " + lead + " frames");
        log("audio record got " + (end - lead) + " rms " + Math.round(Math.sqrt(sum / Math.max(1, end - lead))) + " zero-crossings " + zc);
        am.abandonAudioFocusRequest(fr);
    }

    static void jobs(Context c) {
        JobScheduler js = c.getSystemService(JobScheduler.class);
        int r = js.schedule(new JobInfo.Builder(7, new ComponentName(c, Job.class)).setMinimumLatency(1000)
                .setRequiredNetworkType(JobInfo.NETWORK_TYPE_ANY).build());
        log("jobs schedule " + r + " pending " + js.getAllPendingJobs().size());
        AlarmManager am = c.getSystemService(AlarmManager.class);
        PendingIntent pi = PendingIntent.getBroadcast(c, 0, new Intent(c, AlarmRcv.class), PendingIntent.FLAG_MUTABLE);   // mutable: gets EXTRA_ALARM_COUNT
        am.set(AlarmManager.ELAPSED_REALTIME, SystemClock.elapsedRealtime() + 1500, pi);
        log("jobs alarm set");
    }

    /** AndroidKeyStore: keys stay in the broker; a key made in an earlier run (same data dir) is found again. */
    /** LocalServerSocket/LocalSocket (abstract and file system): data, descriptor, peer credentials. */
    /** Which address a server of net2.sh saw (the network a connection went over): its answer to a GET. */
    static String who(java.io.InputStream in) throws Exception {
        String r = new String(in.readAllBytes(), java.nio.charset.StandardCharsets.UTF_8);
        return r.substring(r.lastIndexOf('\n') + 1);
    }
    static String who(java.net.Socket s) throws Exception {
        if (!s.isConnected()) s.connect(new java.net.InetSocketAddress("203.0.113.1", 7000), 5000);
        s.setSoTimeout(5000);
        s.getOutputStream().write("GET / HTTP/1.0\r\n\r\n".getBytes());
        String r = who(s.getInputStream());
        s.close();
        return r;
    }

    /** A VPN of the host (vpn.sh): each network "iface transports [notvpn] [internet]", sorted; the default network's
     *  interface and the legacy type of getActiveNetworkInfo. */
    static void vpn(Context c) throws Exception {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        java.util.List<String> all = new java.util.ArrayList<>();
        for (int i = 0; i < 50 && all.size() < 2; i++) {
            all.clear();
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                StringBuilder t = new StringBuilder(cm.getLinkProperties(n).getInterfaceName());
                for (int x = 0; x <= 10; x++) if (nc.hasTransport(x)) t.append(' ').append(x == NetworkCapabilities.TRANSPORT_VPN ? "vpn" : x == NetworkCapabilities.TRANSPORT_ETHERNET ? "ethernet" : String.valueOf(x));
                if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_NOT_VPN)) t.append(" notvpn");
                if (nc.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) t.append(" internet");
                if (nc.getTransportInfo() != null) t.append(" info=").append(nc.getTransportInfo().getClass().getSimpleName());
                all.add(t.toString());
            }
            if (all.size() < 2) Thread.sleep(100);
        }
        java.util.Collections.sort(all);
        log("vpn networks " + all);
        Network d = cm.getActiveNetwork();
        log("vpn default " + (d == null ? null : cm.getLinkProperties(d).getInterfaceName()) + " info " + cm.getActiveNetworkInfo().getTypeName());
    }

    /** One network of several (net2.sh: ethernet the default, Wi-Fi beside it, each with its own DNS server): a socket,
     *  a lookup, a connection and the process on the Wi-Fi network; a request for Wi-Fi without INTERNET. */
    static void multinet(Context c) throws Exception {
        ConnectivityManager cm = c.getSystemService(ConnectivityManager.class);
        Network w = null, e = null;
        for (int i = 0; i < 50 && (w == null || e == null); i++) {
            for (Network n : cm.getAllNetworks()) {
                NetworkCapabilities nc = cm.getNetworkCapabilities(n);
                if (nc.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) w = n; else if (nc.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET)) e = n;
            }
            if (w == null || e == null) Thread.sleep(100);
        }
        log("multinet networks wifi " + w + " ethernet " + e + " default " + cm.getActiveNetwork());
        log("multinet dns wifi " + w.getAllByName("who.test")[0].getHostAddress() + " ethernet " + e.getAllByName("who.test")[0].getHostAddress());
        log("multinet default peer " + who(new java.net.Socket()));
        log("multinet socket wifi peer " + who(w.getSocketFactory().createSocket("203.0.113.1", 7000)));
        java.net.Socket x = new java.net.Socket();
        w.bindSocket(x);
        try { e.bindSocket(x); log("multinet rebind allowed peer " + who(x)); } catch (java.io.IOException ex) { log("multinet rebind " + ex.getMessage()); }
        try (java.net.ServerSocket lo = new java.net.ServerSocket(0, 1, java.net.InetAddress.getLoopbackAddress()); java.net.Socket y = new java.net.Socket()) {
            w.bindSocket(y);   // a socket of a network still reaches this machine (Android: the local table before the networks' rules)
            y.connect(lo.getLocalSocketAddress(), 5000);
            log("multinet loopback from wifi " + y.isConnected());
        } catch (java.io.IOException ex) { log("multinet loopback from wifi " + ex); }
        java.net.HttpURLConnection h = (java.net.HttpURLConnection) w.openConnection(new java.net.URL("http://who.test:7000/"));
        log("multinet connection wifi peer " + who(h.getInputStream()));
        log("multinet process bound " + cm.bindProcessToNetwork(w) + " " + cm.getBoundNetworkForProcess());
        log("multinet process wifi peer " + who(new java.net.Socket()) + " lookup " + java.net.InetAddress.getByName("who.test").getHostAddress());
        cm.bindProcessToNetwork(null);
        log("multinet process none peer " + who(new java.net.Socket()));
        java.util.concurrent.LinkedBlockingQueue<Network> got = new java.util.concurrent.LinkedBlockingQueue<>();
        ConnectivityManager.NetworkCallback cb = new ConnectivityManager.NetworkCallback() {
            @Override public void onAvailable(Network n) { got.add(n); }
        };
        cm.requestNetwork(new android.net.NetworkRequest.Builder().addTransportType(NetworkCapabilities.TRANSPORT_WIFI)
                .removeCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET).build(), cb);
        Network r = got.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        log("multinet request wifi " + (r != null && r.equals(w)) + " peer " + who(r.getSocketFactory().createSocket("203.0.113.1", 7000)));
        cm.unregisterNetworkCallback(cb);
        // mDNS: a device in the Wi-Fi network (not the default one) is found on all networks and on the Wi-Fi network, not on ethernet
        log("multinet nsd all " + nsdFind(c, null) + " ethernet " + nsdFind(c, e) + " wifi " + nsdFind(c, w));
        // WifiManager's view is the Wi-Fi network's, not the default network's (ethernet here)
        android.net.wifi.WifiManager wm = c.getSystemService(android.net.wifi.WifiManager.class);
        android.net.wifi.WifiInfo wi = (android.net.wifi.WifiInfo) cm.getNetworkCapabilities(w).getTransportInfo();
        log("multinet wifi dhcp " + v4(wm.getDhcpInfo().ipAddress) + " info " + v4(wm.getConnectionInfo().getIpAddress()) + " ssid " + wi.getSSID()
                + " transport " + wi.getClass().getSimpleName() + " ethernet " + cm.getNetworkCapabilities(e).getTransportInfo());
        // test networks are for the shell's instrumentation only (MANAGE_TEST_NETWORKS)
        try { c.getSystemService("test_network"); log("multinet testnet allowed"); } catch (SecurityException se) { log("multinet testnet denied " + se.getMessage()); }
        // an app targeting Q or later: no saved networks, no radio switch (as AOSP); VpnService.prepare: the confirmation intent (no VPN)
        log("multinet wifi saved " + wm.getConfiguredNetworks().size() + " enable " + wm.setWifiEnabled(false) + " vpn " + android.net.VpnService.prepare(c).getComponent().flattenToShortString());
    }
    static String v4(int a) { return (a & 255) + "." + (a >> 8 & 255) + "." + (a >> 16 & 255) + "." + (a >>> 24); }
    /** The services _ahltest._tcp found within 4 s (on one network, or on all), each "name@netId", the first resolved. */
    static String nsdFind(Context c, Network on) throws Exception {
        android.net.nsd.NsdManager nm = c.getSystemService(android.net.nsd.NsdManager.class);
        java.util.List<android.net.nsd.NsdServiceInfo> found = java.util.Collections.synchronizedList(new java.util.ArrayList<>());
        android.net.nsd.NsdManager.DiscoveryListener dl = new android.net.nsd.NsdManager.DiscoveryListener() {
            @Override public void onStartDiscoveryFailed(String t, int e) { log("multinet nsd start failed " + e); }
            @Override public void onStopDiscoveryFailed(String t, int e) { }
            @Override public void onDiscoveryStarted(String t) { }
            @Override public void onDiscoveryStopped(String t) { }
            @Override public void onServiceFound(android.net.nsd.NsdServiceInfo s) { found.add(s); }
            @Override public void onServiceLost(android.net.nsd.NsdServiceInfo s) { }
        };
        nm.discoverServices("_ahltest._tcp", android.net.nsd.NsdManager.PROTOCOL_DNS_SD, on, Runnable::run, dl);
        Thread.sleep(4000);
        nm.stopServiceDiscovery(dl);
        StringBuilder b = new StringBuilder("[");
        for (android.net.nsd.NsdServiceInfo s : new java.util.ArrayList<>(found)) b.append(s.getServiceName()).append('@').append(s.getNetwork()).append(' ');
        if (found.isEmpty()) return b.append(']').toString();
        java.util.concurrent.LinkedBlockingQueue<String> res = new java.util.concurrent.LinkedBlockingQueue<>();
        nm.resolveService(found.get(0), new android.net.nsd.NsdManager.ResolveListener() {
            @Override public void onResolveFailed(android.net.nsd.NsdServiceInfo s, int e) { res.add("failed " + e); }
            @Override public void onServiceResolved(android.net.nsd.NsdServiceInfo s) { res.add(s.getHostAddresses() + ":" + s.getPort()); }
        });
        String rs = res.poll(5, java.util.concurrent.TimeUnit.SECONDS);
        return b.toString().trim() + "] resolved " + rs;
    }

    /** NsdManager: a discovery starts and stops, a service registers (its callback, either way) and unregisters. */
    static void nsd(Context c) throws Exception {
        android.net.nsd.NsdManager nm = c.getSystemService(android.net.nsd.NsdManager.class);
        log("nsd manager " + (nm != null));
        final java.util.concurrent.LinkedBlockingQueue<String> ev = new java.util.concurrent.LinkedBlockingQueue<>();
        android.net.nsd.NsdManager.DiscoveryListener dl = new android.net.nsd.NsdManager.DiscoveryListener() {
            @Override public void onDiscoveryStarted(String t) { ev.add("discovery started " + t); }
            @Override public void onDiscoveryStopped(String t) { ev.add("discovery stopped " + t); }
            @Override public void onStartDiscoveryFailed(String t, int e) { ev.add("discovery start failed " + e); }
            @Override public void onStopDiscoveryFailed(String t, int e) { ev.add("discovery stop failed " + e); }
            @Override public void onServiceFound(android.net.nsd.NsdServiceInfo i) { ev.add("found " + i.getServiceName()); }
            @Override public void onServiceLost(android.net.nsd.NsdServiceInfo i) { ev.add("lost " + i.getServiceName()); }
        };
        nm.discoverServices("_ahltest._tcp", android.net.nsd.NsdManager.PROTOCOL_DNS_SD, dl);
        log("nsd " + ev.poll(10, java.util.concurrent.TimeUnit.SECONDS));
        nm.stopServiceDiscovery(dl);
        log("nsd " + ev.poll(10, java.util.concurrent.TimeUnit.SECONDS));
        android.net.nsd.NsdServiceInfo si = new android.net.nsd.NsdServiceInfo();
        si.setServiceName("ahl-systest"); si.setServiceType("_ahltest._tcp"); si.setPort(4242);
        android.net.nsd.NsdManager.RegistrationListener rl = new android.net.nsd.NsdManager.RegistrationListener() {
            @Override public void onServiceRegistered(android.net.nsd.NsdServiceInfo i) { ev.add("registered " + i.getServiceName()); }
            @Override public void onRegistrationFailed(android.net.nsd.NsdServiceInfo i, int e) { ev.add("registration failed " + e); }
            @Override public void onServiceUnregistered(android.net.nsd.NsdServiceInfo i) { ev.add("unregistered " + i.getServiceName()); }
            @Override public void onUnregistrationFailed(android.net.nsd.NsdServiceInfo i, int e) { ev.add("unregistration failed " + e); }
        };
        nm.registerService(si, android.net.nsd.NsdManager.PROTOCOL_DNS_SD, rl);
        String r = ev.poll(3, java.util.concurrent.TimeUnit.SECONDS);   // registered once probed on a network; none in the test
        log("nsd register " + (r != null ? r : "pending"));
        nm.unregisterService(rl);
        log("nsd " + ev.poll(10, java.util.concurrent.TimeUnit.SECONDS));
    }

    static void localSocket() throws Exception {
        android.net.LocalServerSocket ss = new android.net.LocalServerSocket("io.github.jimbambuli.ahl.systest.ls");
        Thread t = new Thread(() -> {
            try (android.net.LocalSocket c = new android.net.LocalSocket()) {
                c.connect(new android.net.LocalSocketAddress("io.github.jimbambuli.ahl.systest.ls"));
                android.os.ParcelFileDescriptor[] p = android.os.ParcelFileDescriptor.createPipe();
                p[1].close();
                c.setFileDescriptorsForSend(new java.io.FileDescriptor[] {p[0].getFileDescriptor()});
                c.getOutputStream().write("ahl local".getBytes());
                p[0].close();
            } catch (Exception e) { log("localsocket client " + e); }
        });
        t.start();
        android.net.LocalSocket a = ss.accept();
        byte[] b = new byte[64];
        int n = a.getInputStream().read(b);
        java.io.FileDescriptor[] f = a.getAncillaryFileDescriptors();
        log("localsocket got '" + new String(b, 0, n) + "' fds " + (f == null ? 0 : f.length) + " uid ok " + (a.getPeerCredentials().getUid() == android.os.Process.myUid())
                + " eof " + a.getInputStream().read());
        a.close(); ss.close(); t.join();
    }
    static void keystore() throws Exception {
        java.security.KeyStore ks = java.security.KeyStore.getInstance("AndroidKeyStore");
        ks.load(null);
        log("keystore aliases before " + java.util.Collections.list(ks.aliases()));
        javax.crypto.KeyGenerator kg = javax.crypto.KeyGenerator.getInstance("AES", "AndroidKeyStore");
        kg.init(new android.security.keystore.KeyGenParameterSpec.Builder("aes", android.security.keystore.KeyProperties.PURPOSE_ENCRYPT
                | android.security.keystore.KeyProperties.PURPOSE_DECRYPT).setBlockModes("GCM").setEncryptionPaddings("NoPadding").setKeySize(256).build());
        javax.crypto.SecretKey k = kg.generateKey();
        javax.crypto.Cipher c = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        c.init(javax.crypto.Cipher.ENCRYPT_MODE, k);
        byte[] ct = c.doFinal("ahl keystore".getBytes());
        javax.crypto.Cipher d = javax.crypto.Cipher.getInstance("AES/GCM/NoPadding");
        d.init(javax.crypto.Cipher.DECRYPT_MODE, ks.getKey("aes", null), new javax.crypto.spec.GCMParameterSpec(128, c.getIV()));
        String pt = new String(d.doFinal(ct));
        boolean tamper = false;
        ct[0] ^= 1;
        try { d.init(javax.crypto.Cipher.DECRYPT_MODE, k, new javax.crypto.spec.GCMParameterSpec(128, c.getIV())); d.doFinal(ct); }
        catch (javax.crypto.AEADBadTagException e) { tamper = true; }
        log("keystore aes-gcm iv " + c.getIV().length + " ct " + ct.length + " decrypted '" + pt + "' tamper-detected " + tamper
                + " provider " + c.getProvider().getName());
        javax.crypto.KeyGenerator hg = javax.crypto.KeyGenerator.getInstance("HmacSHA256", "AndroidKeyStore");
        hg.init(new android.security.keystore.KeyGenParameterSpec.Builder("hmac", android.security.keystore.KeyProperties.PURPOSE_SIGN).build());
        javax.crypto.Mac m = javax.crypto.Mac.getInstance("HmacSHA256"); m.init(hg.generateKey());
        log("keystore hmac " + m.doFinal("x".getBytes()).length);
        java.security.KeyPairGenerator eg = java.security.KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
        eg.initialize(new android.security.keystore.KeyGenParameterSpec.Builder("ec", android.security.keystore.KeyProperties.PURPOSE_SIGN
                | android.security.keystore.KeyProperties.PURPOSE_VERIFY).setDigests("SHA-256").build());
        java.security.KeyPair kp = eg.generateKeyPair();
        java.security.Signature sg = java.security.Signature.getInstance("SHA256withECDSA"); sg.initSign(kp.getPrivate()); sg.update("y".getBytes());
        byte[] sig = sg.sign();
        java.security.Signature v = java.security.Signature.getInstance("SHA256withECDSA"); v.initVerify(ks.getCertificate("ec").getPublicKey()); v.update("y".getBytes());
        log("keystore ec sign " + sig.length + " verify " + v.verify(sig));
        java.security.KeyPairGenerator rg = java.security.KeyPairGenerator.getInstance("RSA", "AndroidKeyStore");
        rg.initialize(new android.security.keystore.KeyGenParameterSpec.Builder("rsa", android.security.keystore.KeyProperties.PURPOSE_DECRYPT
                | android.security.keystore.KeyProperties.PURPOSE_ENCRYPT).setKeySize(2048).setEncryptionPaddings("PKCS1Padding").build());
        java.security.KeyPair rp = rg.generateKeyPair();
        javax.crypto.Cipher re = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding"); re.init(javax.crypto.Cipher.ENCRYPT_MODE, rp.getPublic());
        byte[] rct = re.doFinal("z".getBytes());
        javax.crypto.Cipher rd = javax.crypto.Cipher.getInstance("RSA/ECB/PKCS1Padding"); rd.init(javax.crypto.Cipher.DECRYPT_MODE, rp.getPrivate());
        log("keystore rsa decrypted '" + new String(rd.doFinal(rct)) + "'");
        android.security.keystore.KeyInfo ki = (android.security.keystore.KeyInfo) javax.crypto.SecretKeyFactory.getInstance(k.getAlgorithm(), "AndroidKeyStore").getKeySpec(k, android.security.keystore.KeyInfo.class);
        log("keystore keyinfo size " + ki.getKeySize() + " securityLevel " + ki.getSecurityLevel() + " aliases " + java.util.Collections.list(ks.aliases()));
        boolean att = false;
        try {
            java.security.KeyPairGenerator ag = java.security.KeyPairGenerator.getInstance("EC", "AndroidKeyStore");
            ag.initialize(new android.security.keystore.KeyGenParameterSpec.Builder("att", android.security.keystore.KeyProperties.PURPOSE_SIGN)
                    .setDigests("SHA-256").setAttestationChallenge(new byte[16]).build());
            ag.generateKeyPair();
        } catch (Exception e) { att = true; log("keystore attestation refused: " + e.getClass().getSimpleName() + ": " + e.getMessage()); }
        log("keystore attestation refused " + att + " done");
    }
}
