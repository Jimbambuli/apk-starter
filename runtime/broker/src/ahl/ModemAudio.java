package ahl;

import java.io.*;
import java.nio.file.*;
import java.util.*;

/**
 * The voice of the modem's calls to and from the desktop's sound server while a call is up (the in-call audio path a phone's
 * audio HAL sets up for MODE_IN_CALL). Two kinds of modem have one: those whose call names a PCM port (ModemManager's
 * Call.AudioPort, a TTY, with Call.AudioFormat), streamed with pw-cat; and those with a USB audio function, a sound card
 * below the modem's device (Modem.Device in sysfs), looped with alsaloop to and from the desktop's default devices. Mute
 * stops the way to the modem. Without either the modem plays the call on its own outputs, if it has any.
 */
final class ModemAudio {
    private final Modem modem;
    private final List<Process> running = new ArrayList<>();
    private boolean up, muted;
    ModemAudio(Modem modem) { this.modem = modem; }

    /** A call is up (dialing, active or held) or the last one ended. */
    synchronized void calls(boolean up) {
        if (up == this.up) return;
        this.up = up;
        if (up) start(); else stop();
    }
    synchronized void muted(boolean m) {
        if (m == muted) return;
        muted = m;
        if (up) { stop(); start(); }
    }
    private String port = ""; private Map<?, ?> format = Map.of();
    /** The call's AudioPort and AudioFormat ("" and empty: none). */
    synchronized void port(String port, Map<?, ?> format) { this.port = port; this.format = format; }
    private void start() {
        try {
            String card = card(modem.state.device());
            if (!port.isEmpty()) pcm("/dev/" + port, format);
            else if (card != null) loop(card);
            else D.log("broker: phone: call audio: the modem has no audio port or sound card");
        } catch (IOException e) { D.log("broker: phone: call audio: " + e.getMessage()); stop(); }
    }
    private void stop() { for (Process p : running) p.destroy(); running.clear(); }

    /** The sound card whose sysfs device is the modem's USB device or below it: "hw:N". */
    static String card(String device) {
        if (device.isEmpty()) return null;
        try (DirectoryStream<Path> d = Files.newDirectoryStream(Paths.get("/sys/class/sound"), "card*")) {
            for (Path c : d) {
                Path dev = c.resolve("device");
                if (Files.exists(dev) && dev.toRealPath().startsWith(Paths.get(device).toRealPath())) return "hw:" + c.getFileName().toString().substring(4);
            }
        } catch (IOException e) { /* no sysfs */ }
        return null;
    }
    private void loop(String card) throws IOException {
        D.log("broker: phone: call audio through " + card);
        running.add(new ProcessBuilder("alsaloop", "-C", card, "-P", "default", "-t", "40000").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
        if (!muted) running.add(new ProcessBuilder("alsaloop", "-C", "default", "-P", card, "-t", "40000").redirectErrorStream(true).redirectOutput(ProcessBuilder.Redirect.DISCARD).start());
    }
    /** AudioFormat: encoding "pcm", resolution "s16le", rate 8000 (one channel), as ModemManager's plugins report it. */
    private void pcm(String tty, Map<?, ?> format) throws IOException {
        Object r = format.get("rate"), res = format.get("resolution");
        String rate = String.valueOf(r instanceof Number ? ((Number) r).intValue() : 8000), fmt = "s16".equals(res) || "s16le".equals(res) || res == null ? "s16" : String.valueOf(res);
        D.log("broker: phone: call audio through " + tty + " " + fmt + " " + rate);
        List<String> cat = List.of("--format", fmt, "--rate", rate, "--channels", "1", "-");
        List<String> play = new ArrayList<>(List.of("pw-cat", "--playback")); play.addAll(cat);
        Process p = new ProcessBuilder(play).redirectInput(new File(tty)).redirectOutput(ProcessBuilder.Redirect.DISCARD).redirectErrorStream(true).start();
        running.add(p);
        if (muted) return;
        List<String> rec = new ArrayList<>(List.of("pw-cat", "--record")); rec.addAll(cat);
        running.add(new ProcessBuilder(rec).redirectOutput(ProcessBuilder.Redirect.appendTo(new File(tty))).start());
    }
}
