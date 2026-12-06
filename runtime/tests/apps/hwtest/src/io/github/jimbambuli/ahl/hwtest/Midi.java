package io.github.jimbambuli.ahl.hwtest;

import android.media.midi.*;
import android.os.Handler;
import android.os.Looper;

/** MidiManager: the desktop's MIDI devices (hw.sh: a test program's ALSA sequencer port, ahl-echo; the others are only listed),
 *  a note to the test port and its echo, a semitone higher. */
final class Midi {
    static void start(Main m) {
        MidiManager mm = m.getSystemService(MidiManager.class);
        MidiDeviceInfo echo = null;
        for (MidiDeviceInfo d : mm.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM)) {
            String name = d.getProperties().getString(MidiDeviceInfo.PROPERTY_NAME);
            if ("ahl-echo".equals(name)) {
                echo = d;
                Main.log("midi device " + name + " type " + d.getType() + " in " + d.getInputPortCount() + " out " + d.getOutputPortCount()
                        + " port " + d.getPorts()[0].getName());
            }
        }
        Main.log("midi " + mm.getDevicesForTransport(MidiManager.TRANSPORT_MIDI_BYTE_STREAM).size() + " devices");
        if (echo == null) { Main.log("midi no echo device"); return; }
        mm.openDevice(echo, dev -> {
            if (dev == null) { Main.log("midi open failed"); return; }
            MidiOutputPort out = dev.openOutputPort(0);
            MidiInputPort in = dev.openInputPort(0);
            out.connect(new MidiReceiver() {
                @Override public void onSend(byte[] b, int off, int n, long t) {
                    StringBuilder s = new StringBuilder();
                    for (int i = 0; i < n; i++) s.append(String.format(" %02x", b[off + i]));
                    Main.log("midi got" + s);
                }
            });
            new Handler(Looper.getMainLooper()).postDelayed(() -> {   // the subscription is made as the port opens (broker)
                try { in.send(new byte[] {(byte) 0x90, 60, 100}, 0, 3); Main.log("midi sent 90 3c 64"); }
                catch (java.io.IOException e) { Main.log("midi send " + e); }
            }, 500);
        }, new Handler(Looper.getMainLooper()));
    }
}
