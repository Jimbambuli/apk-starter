package ahl;

import android.media.midi.MidiDeviceInfo;
import android.media.midi.MidiDeviceServer;
import android.media.midi.MidiDeviceStatus;
import android.media.midi.MidiReceiver;

/**
 * The desktop's MIDI devices in MidiService, as UsbAlsaManager brings USB MIDI devices there on Android: each client of the
 * ALSA sequencer (a sound card's MIDI ports, a program's ports) is a device, its ports are the device's ports (alsamidi.c).
 * A device of a sound card is TYPE_USB, a program's TYPE_VIRTUAL. Nothing is opened until an app opens an output port (as
 * UsbAlsaMidiDevice opens the card then); devices that come and go follow the sequencer's announcements.
 */
final class AlsaMidi {
    private static native long nOpen();
    private static native String[] nList(long h);
    private static native int nConnect(long h, int client, int port, boolean on);
    private static native int nSend(long h, int client, int port, byte[] b, int off, int len);
    private static native int nRead(long h, byte[] buf, int[] from);

    private static long h;
    private static android.media.midi.MidiManager manager;
    /** client -> its device; client:port -> the output port's receiver */
    private static final java.util.Map<Integer, Dev> DEVICES = new java.util.HashMap<>();

    /** With MidiService (Midi.start): the devices there are now, and a thread for what they send and announce. */
    static void start(android.media.midi.IMidiManager service) {
        try { D.hostLib("ahl_alsamidi", "AlsaMidi: ALSA sequencer"); } catch (Throwable e) { D.log("broker: midi: no ALSA: " + e); return; }
        h = nOpen();
        if (h == 0) { D.log("broker: midi: no ALSA sequencer"); return; }
        manager = new android.media.midi.MidiManager(service);
        update();
        Thread t = new Thread(AlsaMidi::read, "alsa-midi");
        t.setDaemon(true); t.start();
    }

    private static final class Dev implements MidiDeviceServer.Callback {
        final int client; final String key; final int[] inPorts, outPorts; MidiDeviceServer server;
        final boolean[] connected;
        Dev(int client, String key, int[] in, int[] out) { this.client = client; this.key = key; inPorts = in; outPorts = out; connected = new boolean[out.length]; }
        /** an app opened or closed an output port: subscribed to the ALSA port while one has it open */
        @Override public void onDeviceStatusChanged(MidiDeviceServer s, MidiDeviceStatus status) {
            synchronized (AlsaMidi.class) {
                for (int i = 0; i < outPorts.length; i++) {
                    boolean want = status.getOutputPortOpenCount(i) > 0;
                    if (want == connected[i]) continue;
                    int r = nConnect(h, client, outPorts[i], want);
                    D.log("broker: midi: " + (want ? "connected" : "disconnected") + " " + client + ":" + outPorts[i] + (r < 0 ? " failed " + r : ""));
                    connected[i] = want && r >= 0;
                }
            }
        }
        @Override public void onClose() {}
    }

    /** The sequencer's ports now: new clients become devices, gone ones go (a changed one again). */
    private static synchronized void update() {
        java.util.Map<Integer, java.util.List<String[]>> now = new java.util.TreeMap<>();
        for (String l : nList(h)) {
            if (l == null) break;
            String[] f = l.split("\t", 3);
            now.computeIfAbsent(Integer.parseInt(f[0].split(" ")[0]), k -> new java.util.ArrayList<>()).add(f);
        }
        for (java.util.Iterator<Dev> i = DEVICES.values().iterator(); i.hasNext(); ) {
            Dev d = i.next();
            java.util.List<String[]> p = now.get(d.client);
            if (p != null && key(p).equals(d.key)) continue;
            try { d.server.close(); } catch (java.io.IOException e) { }
            D.log("broker: midi: device " + d.client + " gone");
            i.remove();
        }
        for (java.util.Map.Entry<Integer, java.util.List<String[]>> e : now.entrySet()) {
            if (DEVICES.containsKey(e.getKey())) continue;
            Dev d = add(e.getKey(), e.getValue());
            if (d != null) DEVICES.put(d.client, d);
        }
    }
    private static String key(java.util.List<String[]> ports) {
        StringBuilder s = new StringBuilder();
        for (String[] f : ports) s.append(f[0]).append('\t').append(f[2]).append('\n');
        return s.toString();
    }
    private static Dev add(int client, java.util.List<String[]> ports) {
        java.util.List<Integer> in = new java.util.ArrayList<>(), out = new java.util.ArrayList<>();
        java.util.List<String> inNames = new java.util.ArrayList<>(), outNames = new java.util.ArrayList<>();
        int card = -1; String name = ports.get(0)[1];
        for (String[] f : ports) {
            String[] n = f[0].split(" ");
            int port = Integer.parseInt(n[1]); card = Integer.parseInt(n[4]);
            if (n[2].equals("1")) { in.add(port); inNames.add(f[2]); }
            if (n[3].equals("1")) { out.add(port); outNames.add(f[2]); }
        }
        Dev d = new Dev(client, key(ports), in.stream().mapToInt(Integer::intValue).toArray(), out.stream().mapToInt(Integer::intValue).toArray());
        MidiReceiver[] receivers = new MidiReceiver[d.inPorts.length];
        for (int i = 0; i < receivers.length; i++) {
            final int port = d.inPorts[i];
            receivers[i] = new MidiReceiver() {
                @Override public void onSend(byte[] msg, int offset, int count, long timestamp) throws java.io.IOException {
                    int r;
                    synchronized (AlsaMidi.class) { r = nSend(h, client, port, msg, offset, count); }
                    if (r < 0) throw new java.io.IOException("ALSA sequencer: " + r);
                }
            };
        }
        // the properties UsbAlsaMidiDevice gives a device (name, manufacturer, product; the card for a sound card's)
        android.os.Bundle p = new android.os.Bundle();
        p.putString(MidiDeviceInfo.PROPERTY_NAME, name);
        p.putString(MidiDeviceInfo.PROPERTY_MANUFACTURER, card >= 0 ? "ALSA" : "");
        p.putString(MidiDeviceInfo.PROPERTY_PRODUCT, name);
        if (card >= 0) { p.putInt(MidiDeviceInfo.PROPERTY_ALSA_CARD, card); p.putInt(MidiDeviceInfo.PROPERTY_ALSA_DEVICE, 0); }
        d.server = manager.createDeviceServer(receivers, d.outPorts.length, inNames.toArray(new String[0]), outNames.toArray(new String[0]),
                p, card >= 0 ? MidiDeviceInfo.TYPE_USB : MidiDeviceInfo.TYPE_VIRTUAL, MidiDeviceInfo.PROTOCOL_UNKNOWN, d);
        if (d.server == null) return null;
        D.log("broker: midi: device " + client + " \"" + name + "\" " + d.inPorts.length + " in, " + d.outPorts.length + " out" + (card >= 0 ? ", card " + card : ""));
        return d;
    }

    /** What the connected ports send, to the apps that have them open; announcements: update. */
    private static void read() {
        byte[] buf = new byte[4096]; int[] from = new int[2];
        while (true) {
            int n = nRead(h, buf, from);
            if (n == -2) { D.log("broker: midi: ALSA sequencer closed"); return; }
            if (n == -1) { update(); continue; }
            if (n == 0) continue;
            MidiReceiver r = null;
            synchronized (AlsaMidi.class) {
                Dev d = DEVICES.get(from[0]);
                if (d != null) for (int i = 0; i < d.outPorts.length; i++) if (d.outPorts[i] == from[1]) r = d.server.getOutputPortReceivers()[i];
            }
            if (r != null) try { r.send(buf, 0, n, System.nanoTime()); } catch (java.io.IOException e) { }
        }
    }
}
