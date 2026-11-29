package org.wegc.systest;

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
 * MediaPlayer ogg/mp3, AudioRecord, AudioManager volume/focus) and background work (JobScheduler, AlarmManager).
 * Public SDK only; every result is a "SYS ..." line on stderr. Steps are selected by the intent extra
 * "org.wegc.steps" (default: all) so a single run of the smoke test covers everything.
 */
public class Main extends Activity {
    static void log(String s) { System.err.println("SYS " + s); }

    @Override protected void onCreate(Bundle b) {
        super.onCreate(b);
        String steps = getIntent().getStringExtra("org.wegc.steps");
        final String st = steps == null ? "net,audio,jobs" : steps;
        final Context app = getApplicationContext();
        log("start " + st);
        if (st.contains("jobs")) jobs(app);   // first: they run while the other steps work
        new Thread(() -> {
            if (st.contains("net")) try { net(app); } catch (Throwable e) { log("net FAILED " + e); }
            if (st.contains("audio")) try { audio(app); } catch (Throwable e) { log("audio FAILED " + e); }
            log("done");
        }, "systest").start();
    }

    @Override protected void onResume() {
        super.onResume();
        if (getIntent().getBooleanExtra("org.wegc.headless", false)) finish();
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
            @Override public void onAvailable(Network net) { log("net callback onAvailable " + net); avail.countDown(); }
            @Override public void onCapabilitiesChanged(Network net, NetworkCapabilities nc) { log("net callback onCapabilitiesChanged " + caps(nc)); }
            @Override public void onLinkPropertiesChanged(Network net, LinkProperties l) { log("net callback onLinkPropertiesChanged iface=" + l.getInterfaceName()); }
            @Override public void onLost(Network net) { log("net callback onLost " + net); }
        });
        log("net callback registered, available " + avail.await(5, java.util.concurrent.TimeUnit.SECONDS));
        String host = System.getProperty("wegc.systest.host", "example.org");
        long t = SystemClock.elapsedRealtime();
        java.net.InetAddress[] a = java.net.InetAddress.getAllByName(host);
        log("net dns " + host + " -> " + a.length + " addresses in " + (SystemClock.elapsedRealtime() - t) + " ms");
        if (n != null) log("net dns via network " + n.getAllByName(host).length + " addresses");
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

    static void audio(Context c) throws Exception {
        AudioManager am = c.getSystemService(AudioManager.class);
        int max = am.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
        am.setStreamVolume(AudioManager.STREAM_MUSIC, max / 2, 0);
        log("audio volume music " + am.getStreamVolume(AudioManager.STREAM_MUSIC) + "/" + max);
        AudioAttributes attrs = new AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA).setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build();
        android.media.AudioFocusRequest fr = new android.media.AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN).setAudioAttributes(attrs)
                .setOnAudioFocusChangeListener(f -> log("audio focus change " + f)).build();
        log("audio focus request " + am.requestAudioFocus(fr));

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

        // 3. AudioRecord: 1 s from the default source, RMS of the samples (without RECORD_AUDIO: not initialized, as on Android)
        int rmin = AudioRecord.getMinBufferSize(rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT);
        AudioRecord rec = new AudioRecord(MediaRecorder.AudioSource.MIC, rate, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, Math.max(rmin, 9600));
        log("audio record state " + rec.getState() + " min " + rmin + " permission "
                + (c.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == android.content.pm.PackageManager.PERMISSION_GRANTED));
        if (rec.getState() != AudioRecord.STATE_INITIALIZED) { rec.release(); am.abandonAudioFocusRequest(fr); return; }
        rec.startRecording();
        short[] in = new short[rate];
        int got = 0;
        while (got < in.length) { int r = rec.read(in, got, in.length - got); if (r <= 0) { log("audio record read " + r); break; } got += r; }
        rec.stop(); rec.release();
        double sum = 0; int zc = 0;
        for (int i = 0; i < got; i++) { sum += (double) in[i] * in[i]; if (i > 0 && (in[i - 1] < 0) != (in[i] < 0)) zc++; }
        log("audio record got " + got + " rms " + Math.round(Math.sqrt(sum / Math.max(1, got))) + " zero-crossings " + zc);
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
}
