package probe;

import android.graphics.Typeface;
import android.os.ParcelFileDescriptor;
import android.os.SharedMemory;
import java.io.File;
import java.io.FileDescriptor;
import java.io.IOException;
import java.lang.reflect.Method;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.channels.FileChannel;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardOpenOption;
import java.util.Map;

/**
 * The system font map of all processes (as FontManagerService: Typeface.serializeFontMap, given to apps with bindApplication),
 * so that an app opens the fonts it draws with instead of all of them. Made once for each version in a process of its own, in the sandbox
 * that makes the boot image beside it (box.sh bootimage: D fonts): the broker itself loads no fonts. What apps get is a sealed
 * memfd: shared by all, writable by none.
 */
final class FontMap {
    private static final int F_ADD_SEALS = 1033, SEALS = 0xf;   // seal, shrink, grow, write

    /** D fonts FILE: "SHA-256 in hex" and the map (Typeface.serializeFontMap's bytes) */
    static void make(String file) throws Exception {
        Typeface.loadPreinstalledSystemFontMap();
        Map<String, Typeface> m = Typeface.getSystemFontMap();
        long[] p = new long[m.size()];
        java.io.ByteArrayOutputStream names = new java.io.ByteArrayOutputStream();
        Method writeString = Typeface.class.getDeclaredMethod("writeString", java.io.ByteArrayOutputStream.class, String.class);
        writeString.setAccessible(true);
        Method write = Typeface.class.getDeclaredMethod("nativeWriteTypefaces", ByteBuffer.class, int.class, long[].class);
        write.setAccessible(true);
        int i = 0;
        for (Map.Entry<String, Typeface> e : m.entrySet()) {
            p[i++] = e.getValue().getNativeInstance();
            writeString.invoke(null, names, e.getKey());
        }
        int n = (int) write.invoke(null, null, Integer.BYTES, p);
        ByteBuffer b = ByteBuffer.allocateDirect(Integer.BYTES + n + names.size()).order(ByteOrder.BIG_ENDIAN);
        b.putInt(n);
        if ((int) write.invoke(null, b, b.position(), p) != n) throw new IOException("font map: other size");
        b.position(Integer.BYTES + n);
        b.put(names.toByteArray());
        byte[] a = new byte[b.capacity()];
        b.rewind(); b.get(a);
        try (FileChannel c = FileChannel.open(new File(file).toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)) {
            c.write(new ByteBuffer[] {ByteBuffer.wrap(android.util.PackageUtils.computeSha256Digest(a).getBytes(StandardCharsets.US_ASCII)), ByteBuffer.wrap(a)});
            c.force(true);
        }
        D.log("fonts: " + m.size() + " names, " + a.length + " bytes");
    }

    private static SharedMemory map;
    private static boolean tried;
    /** The map for a new process; null (it loads the fonts itself, as without FontManagerService): not made yet, or damaged. */
    static synchronized SharedMemory get() {
        File f = new File(System.getenv("WEGC_DEXOPT") + "/" + System.getenv("WEGC_DEXKEY"), "fontmap");
        if (map != null || tried || !f.exists()) return map;
        tried = true;
        try {
            byte[] a = Files.readAllBytes(f.toPath());
            byte[] b = java.util.Arrays.copyOfRange(a, 64, a.length);
            if (!android.util.PackageUtils.computeSha256Digest(b).equals(new String(a, 0, 64, StandardCharsets.US_ASCII))) throw new IOException("damaged");
            FileDescriptor fd = android.system.Os.memfd_create("fontMap", 3);   // CLOEXEC, ALLOW_SEALING
            for (int n = 0; n < b.length; ) n += android.system.Os.write(fd, b, n, b.length - n);
            android.system.Os.fcntlInt(fd, F_ADD_SEALS, SEALS);
            // through a descriptor that only reads: kernels before 6.7 map no write-sealed memfd shared through the other
            try (ParcelFileDescriptor w = ParcelFileDescriptor.dup(fd);
                    ParcelFileDescriptor p = ParcelFileDescriptor.open(new File("/proc/self/fd/" + w.getFd()), ParcelFileDescriptor.MODE_READ_ONLY)) {
                map = SharedMemory.fromFileDescriptor(p);
            }
            android.system.Os.close(fd);
            D.log("broker: font map, " + b.length + " bytes");
        } catch (IOException | RuntimeException | android.system.ErrnoException e) { D.log("broker: no font map: " + e); }
        return map;
    }
}
