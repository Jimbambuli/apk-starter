package probe;

import android.view.Surface;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Map;

/**
 * SurfaceControls that are not windows, as SurfaceFlinger keeps them for a SurfaceView: a container layer (child of the
 * window's SurfaceControl: position, relative layer, shown/hidden) and its BLAST layer (child of the container: the
 * BLASTBufferQueue the app's GL/Vulkan/video draws into). Each BLAST layer becomes a wl_subsurface of its window's
 * wl_surface, at the summed positions, below the window for a negative layer (the window shows it through the hole the
 * SurfaceView clears) or above it (setZOrderOnTop). GPU path only: the content is a Mesa EGL/Vulkan window on that
 * subsurface (Gpu.create); frames of other producers (lockCanvas) come through the Surface's queue (wlpost.c). Transactions are recorded per handle
 * (wlwin.c scOp) and applied on the main thread, where the window layer talks Wayland.
 */
final class SurfaceLayer {
    static final int CREATE = 0, POS = 1, LAYER = 2, RELLAYER = 3, FLAGS = 4, REPARENT = 5, APPLY = 6, MERGE = 7, CLEAR = 8;
    static final int SURFACE_HIDDEN = 0x01, HIDDEN = 0x04;   // SurfaceControl: layer flag, Builder flag

    static final class Sc {
        final long h; long parent; float x, y; int layer; boolean hidden;
        long bbq; int bw, bh, minW, minH, id, win; long egl; Surface gs; boolean placed, nocrop; int px, py; boolean below;
        Sc(long h) { this.h = h; }
    }
    static final Map<Long, Sc> scs = new HashMap<>();
    static final Map<Long, Sc> byBbq = new HashMap<>();
    static final Map<Long, ArrayList<Runnable>> txs = new HashMap<>();

    static synchronized long op(int op, long tx, long sc, long a, float x, float y) {
        switch (op) {
            case CREATE: {
                long h = WindowLayer.nextSc += 16;
                Sc s = new Sc(h); s.parent = sc; s.hidden = (a & HIDDEN) != 0; scs.put(h, s);
                return h;
            }
            case POS: record(tx, sc, s -> { s.x = x; s.y = y; }); break;
            case LAYER: case RELLAYER: record(tx, sc, s -> s.layer = (int) a); break;
            case FLAGS: {
                int flags = (int) a, mask = (int) (a >>> 32);
                if ((mask & SURFACE_HIDDEN) != 0) record(tx, sc, s -> s.hidden = (flags & SURFACE_HIDDEN) != 0);
                break;
            }
            case REPARENT: record(tx, sc, s -> s.parent = a); break;
            case APPLY: {
                ArrayList<Runnable> l = txs.remove(tx);
                if (l != null) { for (Runnable r : l) r.run(); WindowLayer.main.post(SurfaceLayer::sync); }
                break;
            }
            case MERGE: { ArrayList<Runnable> o = txs.remove(a); if (o != null) txs.computeIfAbsent(tx, k -> new ArrayList<>()).addAll(o); break; }
            case CLEAR: txs.remove(tx); break;
        }
        return 0;
    }

    interface Op { void on(Sc s); }
    static void record(long tx, long sc, Op o) {
        if (WindowLayer.bySc.containsKey(sc)) return;   // window surfaces: the window layer places them itself
        txs.computeIfAbsent(tx, k -> new ArrayList<>()).add(() -> { Sc s = scs.get(sc); if (s != null) o.on(s); });
    }

    /** BLASTBufferQueue.update for a non-window SurfaceControl; false if sc is not one of ours. */
    static synchronized boolean bbqUpdate(long bbq, long sc, int w, int h) {
        Sc s = scs.get(sc);
        if (s == null) return false;
        if (s.bbq != bbq) { byBbq.remove(s.bbq); s.bbq = bbq; byBbq.put(bbq, s); }
        if (s.bw != w || s.bh != h) {
            A3.log("SURFACE " + Long.toHexString(sc) + " buffer " + w + "x" + h + (s.bw > 0 ? " (was " + s.bw + "x" + s.bh + ")" : ""));
            // a frame already begun still comes in the old size: until that is over, only what both sizes have may be cropped to
            s.minW = s.bw > 0 ? Math.min(s.bw, w) : w; s.minH = s.bh > 0 ? Math.min(s.bh, h) : h;
            WindowLayer.main.postDelayed(() -> { synchronized (SurfaceLayer.class) { if (s.bw == w && s.bh == h) { s.minW = w; s.minH = h; } } sync(); }, 1000);
            s.bw = w; s.bh = h;
            if (s.egl != 0) Gpu.resize(s.egl, w, h);
        }
        WindowLayer.main.post(SurfaceLayer::sync);
        return true;
    }

    static synchronized boolean owns(long bbq) { return byBbq.containsKey(bbq); }

    /** BLASTBufferQueue.createSurface: a Mesa EGL window on the layer's wl_subsurface (created now if not yet placed). */
    static Surface bbqSurface(long bbq) {
        Sc s;
        synchronized (SurfaceLayer.class) { s = byBbq.get(bbq); }
        if (s == null) return null;
        if (!Gpu.ON) { A3.log("SURFACE " + Long.toHexString(s.h) + ": SurfaceView content needs the GPU path"); return null; }
        if (s.gs == null) {
            if (!(Thread.currentThread() == WindowLayer.main.getLooper().getThread())) {
                java.util.concurrent.FutureTask<Surface> f = new java.util.concurrent.FutureTask<>(() -> bbqSurface(bbq));
                WindowLayer.main.post(f);
                try { return f.get(); } catch (Exception e) { throw new RuntimeException(e); }
            }
            sync();
            if (s.id == 0) { A3.log("SURFACE " + Long.toHexString(s.h) + ": no window"); return null; }
            if (!s.placed) { Win.nSurfaceChild(s.id, s.win, 0, 0, true); Win.nUnmap(s.id); }   // hidden so far: its wl_surface, kept
            long p = Gpu.create(s.id, Math.max(1, s.bw), Math.max(1, s.bh));
            if (p == 0) return null;
            try { s.gs = Gpu.surface(p); } catch (ReflectiveOperationException e) { throw new RuntimeException(e); }
            s.egl = p;
            A3.log("SURFACE " + Long.toHexString(s.h) + " EGL window " + s.bw + "x" + s.bh + " on wl_subsurface " + s.id);
        }
        return s.gs;
    }

    /** Main thread: every BLAST layer to its window at its summed position, shown only if all its ancestors are. */
    static synchronized void sync() {
        for (Sc s : scs.values()) {
            if (s.bbq == 0) continue;
            float x = 0, y = 0; boolean shown = !s.hidden; int layer = 0; long p = s.h; Sc c = s;
            WindowLayer.Wnd w = null;
            for (int depth = 0; depth < 16 && c != null; depth++) {
                x += c.x; y += c.y; shown &= !c.hidden; if (c.layer != 0) layer = c.layer;
                p = c.parent; w = WindowLayer.bySc.get(p);
                if (w != null) break;
                c = scs.get(p);
            }
            if (w == null || !w.created) {   // detached (Transaction.remove: reparent to null)
                if (s.placed) { Win.nUnmap(s.id); s.placed = false; }
                continue;
            }
            if (s.id == 0) s.id = WindowLayer.nextId++;
            s.win = w.id;
            int lx = w.task.logical(Math.round(x)), ly = w.task.logical(Math.round(y));
            boolean below = layer < 0;
            // what lies outside the window is not shown (a layer is cropped by its parents on Android)
            int lw = w.task.logical(s.bw), lh = w.task.logical(s.bh), cx = Math.max(lx, 0), cy = Math.max(ly, 0);
            int cw = Math.min(lx + lw, w.shownLw) - cx, ch = Math.min(ly + lh, w.shownLh) - cy, sx = 0, sy = 0, sw = 0, sh = 0;
            if (!s.nocrop && s.bw > 0 && w.shownLw > 0 && (cw < lw || ch < lh)) {
                sx = (cx - lx) * s.bw / lw; sy = (cy - ly) * s.bh / lh;
                sw = Math.min(cw * s.bw / lw, s.minW - sx); sh = Math.min(ch * s.bh / lh, s.minH - sy);
                if (sw <= 0 || sh <= 0) { shown = false; sx = sy = sw = sh = 0; }
                else { lx = cx; ly = cy; lw = Math.max(1, sw * lw / s.bw); lh = Math.max(1, sh * lh / s.bh); }
            }
            if (shown && (!s.placed || lx != s.px || ly != s.py || below != s.below)) {
                Win.nSurfaceChild(s.id, w.id, lx, ly, below);
                s.placed = true; s.px = lx; s.py = ly; s.below = below;
                A3.log("SURFACE " + Long.toHexString(s.h) + " on window " + w.id + " at " + lx + "," + ly + (below ? " below" : " above")
                        + (sw > 0 ? " cropped to " + sw + "x" + sh + "+" + sx + "+" + sy : ""));
            } else if (!shown && s.placed) { Win.nUnmap(s.id); s.placed = false; }
            if (s.bw > 0 && s.placed && !Win.nSurfaceChildSize(s.id, lw, lh, sx, sy, sw, sh)) { s.nocrop = true; WindowLayer.main.post(SurfaceLayer::sync); }
        }
    }
}
