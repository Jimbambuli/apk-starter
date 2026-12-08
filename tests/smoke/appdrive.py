#!/usr/bin/python3 -I
"""Drive one broker-started app through the compositor (fakein: org_kde_kwin_fake_input). Window geometry from KWin
scripting (D-Bus), view positions from the window layer's dump of the app process (HOOKS/views-PACKAGE.txt).
usage: appdrive.py OUTDIR APPLOG HOOKS FAKEIN RESOURCECLASS ACTION...
  click:TEXT[=>LOGPATTERN]  click the (last) view showing TEXT; PASS if LOGPATTERN (regex) appears in APPLOG afterwards
  dclick:TEXT[=>LOGPATTERN] the same with a double click
  type:STRING[=>LOGPATTERN] type ASCII letters/digits/space/.+-*/= via evdev keys
  see:TEXT                 PASS if a view shows TEXT   dump: list views with text
  notify-click:SUMMARY[=>LOGPATTERN]  wait for a notification SUMMARY (notifyd.py, OUTDIR/notify.log), click it
  waitlog:REGEX            PASS if REGEX appears in APPLOG within 60 s (from the start of the log)
  tap:REGEX[@DX,DY][=>LOGPATTERN]  click at window dp (x, y) = groups 1, 2 of the last APPLOG line matching REGEX, moved by DX, DY dp (e.g. a WebView
                           page's element positions the test app logs)
  scroll:N[@X,Y][=>LOGPATTERN]  N mouse wheel steps down (negative: up) at the window centre (or window pixel X,Y)
  scrollto:TEXT            mouse wheel steps (one at a time, down up to 40, then up) at the window centre until TEXT lies inside the window, as a user scrolls to it
  color:RRGGBB=PERCENT     PASS if at least PERCENT % of a screenshot's pixels have that colour (+-8 per channel)
  rss:                     RSS/VmHWM, PSS/USS (smaps_rollup) of every process (dalvikvm "ahl.D") of this run, from /proc of the host; their smaps in OUTDIR/smaps-NSPID-N.txt
  tapxy:X,Y[,MS][=>LOGPATTERN]  press at a window-relative point in pixels (GL surfaces have no views), held MS (default 50)
  app:PACKAGE              later actions go to that package's windows, log and dump (e.g. a picker another app started)
  scale:F[=>LOGPATTERN]    the desktop's display scale becomes F (kscreen-doctor, as its display settings)
  resize:W,H[=>LOGPATTERN] the desktop resizes the app's newest window to a client area of W x H (KWin scripting)
  move:X,Y                 the desktop moves the app's newest window: its frame's top left to X, Y (KWin scripting)
  minimize:0|1             the desktop minimises (1) or shows the app's windows again
  maximize:0|1             the desktop maximises (1) or restores the app's windows
  dragcolor:C1,C2[=>PAT]   a drag with the left button from the middle of color C1 (RRGGBB) to that of C2
  tdragcolor:C1,C2[=>PAT]  the same with a finger
  dragin:RC,X,Y[=>PAT]     a drag from the window of the other client RC (e.g. testdnd) to X, Y of the app's window (as fake's at)
  output:N[=>LOGPATTERN]   the desktop moves the app's windows to its output N (KWin scripting, virtual output Virtual-(N-1); gui.sh AHL_OUTPUT2)
  close:[=>LOGPATTERN]     the desktop closes the app's windows
  quiet:SECONDS,CPU,WAKES  PASS if the app uses at most CPU ms and its vsync thread wakes at most WAKES times meanwhile
  fake:STEP,...[=>LOGPATTERN]  fakein steps at the window centre: btn CODE 1|0, key CODE 1|0, axis V, haxis V, sleep MS
                           tdown ID X Y, tmove ID X Y (dp from the window's top left), tup ID, tframe, tcancel: touch; rel DX DY: relative motion;
                           at X Y: the pointer there (from the window's top left, X < 0: from its right edge)
  classes:                 every window's resource class and desktop file name (CLASSES line)
  key:CODE                 one evdev key   stack: main thread stack into APPLOG   shot:NAME   screenshot OUTDIR/shot-NAME.png   wait:SECONDS"""
import os, re, subprocess, sys, time
O, LOG, HK, FAKEIN, RC = sys.argv[1:6]   # RC (resource class = package) and LOG change with app:PACKAGE
nscript = [0]
nrss = [0]
def log_len(): return os.path.getsize(LOG)
def wait_log(pat, since, t=6.0):
    end = time.time() + t
    while time.time() < end:
        if re.search(pat, open(LOG, errors="replace").read()[since:]): return True
        time.sleep(0.05)
    return False
def kwin_js(js):
    nscript[0] += 1
    # a package's windows: resource class = app_id, the package (in a Flatpak ID.package, the starter's the ID: WindowLayer.appId)
    js = ('function ours(w, p) { const f = "io.github.Jimbambuli.ApkStarter"; return w.resourceClass == p || w.resourceClass == f + "." + p'
          ' || (p.startsWith("io.github.jimbambuli.apkstarter") && w.resourceClass == f); }\n') + js
    p = "%s/kwin-script-%d.js" % (O, nscript[0]); open(p, "w").write(js)
    out = subprocess.run(["dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting",
                          "org.kde.kwin.Scripting.loadScript", "string:" + p, "string:ahl%d_%d" % (os.getpid(), nscript[0])], capture_output=True, text=True).stdout
    m = re.search(r"int32 (-?\d+)", out)
    if m and int(m.group(1)) >= 0:
        subprocess.run(["dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting/Script" + m.group(1),
                        "org.kde.kwin.Script.run"], capture_output=True)
def vm_cmd(pid):   # the VM's command line: a process that is named (Process.setArgV0) shows its name, the zygote it is forked from has it
    cmd = open("/proc/%s/cmdline" % pid, "rb").read().split(b"\0")
    if b"ahl.D" in cmd: return cmd
    parent = re.search(r"^PPid:\s+(\d+)", open("/proc/%s/status" % pid).read(), re.M).group(1)
    return open("/proc/%s/cmdline" % parent, "rb").read().split(b"\0")
def ours(pid):   # a process of this run: a descendant of the shell that started the broker and this script (gui.sh's inner.sh)
    while pid not in ("0", "1"):
        pid = re.search(r"^PPid:\s+(\d+)", open("/proc/%s/status" % pid).read(), re.M).group(1)
        if pid == str(os.getppid()): return True
    return False
def usage():   # CPU time (ms) of the app processes with a window (thread "vsync"), wake-ups of that thread
    cpu = wakes = 0
    for pid in filter(str.isdigit, os.listdir("/proc")):
        try:
            cmd = vm_cmd(pid)
            if b"ahl.D" not in cmd or RC.encode() not in cmd or not ours(pid): continue
            for t in os.listdir("/proc/%s/task" % pid):
                st = open("/proc/%s/task/%s/status" % (pid, t)).read()
                if not st.startswith("Name:\tvsync\n"): continue
                wakes += int(re.search(r"\nvoluntary_ctxt_switches:\t(\d+)", st).group(1))
                cpu += sum(int(x) for x in open("/proc/%s/stat" % pid).read().rsplit(")", 1)[1].split()[11:13])
        except OSError: pass
    return cpu * 1000 // os.sysconf("SC_CLK_TCK"), wakes
MON = O + "/kwin-dbus.log"
def geometry(rc=None):
    tag = "AHLGEO%d" % (nscript[0] + 1)
    kwin_js('let s = "%s"; for (const w of workspace.windowList()) if (ours(w, "%s")) '
            's += "|" + w.caption + "|" + w.clientGeometry.x + "|" + w.clientGeometry.y + "|" + w.clientGeometry.width + "|" + w.clientGeometry.height; '
            'callDBus("io.github.jimbambuli.ahl.drive", "/drive", "io.github.jimbambuli.ahl.Drive", "geo", s);' % (tag, rc or RC))
    for _ in range(60):
        for l in open(MON, errors="replace"):
            if '"' + tag in l:
                p = l.strip()[len('string "'):-1].split("|")[1:]
                return [tuple(float(v) for v in p[i + 1:i + 5]) for i in range(0, len(p) - 4, 5)]
        time.sleep(0.05)
    return []
def color_at(hexc):   # the middle of what shows RRGGBB in a screenshot (within 5 s), in the desktop's logical pixels, or None
    from PIL import Image, ImageChops, ImageFilter
    want = tuple(int(hexc[i:i + 2], 16) for i in (0, 2, 4)); p = "%s/shot-color.png" % O; box = None
    for _ in range(10):
        subprocess.run(["spectacle", "-b", "-n", "-f", "-o", p], capture_output=True)
        im = Image.open(p).convert("RGB")
        r, g, b = ImageChops.difference(im, Image.new("RGB", im.size, want)).split()
        box = ImageChops.lighter(ImageChops.lighter(r, g), b).point(lambda v: 255 if v <= 8 else 0).filter(ImageFilter.MinFilter(9)).getbbox()
        if box: break
        time.sleep(0.4)
    if not box: return None
    s = max([w["scale"] for w in dump()[0].values()] or [1])
    print("color %s: %s scale %s" % (hexc, box, s), flush=True)
    return ((box[0] + box[2]) / 2 / s, (box[1] + box[3]) / 2 / s)
def dump():
    v = HK + "/views-%s.txt" % RC
    old = os.path.getmtime(v) if os.path.exists(v) else 0
    open(HK + "/dump-" + RC, "w").close()
    for _ in range(100):
        if os.path.exists(v) and os.path.getmtime(v) != old: break
        time.sleep(0.03)
    wins, views = {}, []
    for l in open(v):
        p = l.split()
        if p[0] == "win": wins[int(p[1])] = {"role": p[2], "task": int(p[4]), "frame": [int(x) for x in re.findall(r"-?\d+", p[6])], "scale": int(p[10]) / 120.0}
        elif p[0] == "view": views.append((int(p[1]), float(p[2]), float(p[3]), p[4], " ".join(p[5:])))
    return wins, views
def popup_pos(wid):
    m = None
    for m in re.finditer(r"WIN %d popup configured \d+x\d+ at (-?\d+),(-?\d+)" % wid, open(LOG, errors="replace").read()): pass
    return (int(m.group(1)), int(m.group(2))) if m else (0, 0)
def target(text, say=True):
    wins, views = dump(); geo = geometry()
    for (wid, x, y, cls, t) in reversed(views):
        if t == text and wid in wins and geo:
            w = wins[wid]; gx, gy = geo[-1][:2]   # newest toplevel of the app (popups/layers hang on it)
            # views laid out off screen (e.g. the next page of a ViewPager) are in the dump too: only views inside the window
            fw, fh = (w["frame"][2] - w["frame"][0]) / w["scale"], (w["frame"][3] - w["frame"][1]) / w["scale"]
            if fw > 0 and fh > 0 and not (0 <= x < fw and 0 <= y < fh): continue
            if w["role"] == "layer": gx += w["frame"][0] / w["scale"]; gy += w["frame"][1] / w["scale"]
            if w["role"] == "popup": px, py = popup_pos(wid); gx += px; gy += py
            return gx + x, gy + y
    if say: print("no target %r, views: %s" % (text, [v[4] for v in views][:40]), flush=True)
    return None
KEYS = {c: 2 + i for i, c in enumerate("1234567890")}
KEYS.update({c: k for c, k in zip("qwertyuiop", range(16, 26))}); KEYS.update({c: k for c, k in zip("asdfghjkl", range(30, 39))})
KEYS.update({c: k for c, k in zip("zxcvbnm", range(44, 51))}); KEYS.update({" ": 57, ".": 52, "-": 12, "=": 13, "/": 53})
SHIFTED = {"+": 13, "*": 9}
res = []
def step(name, ok): res.append(ok); print(("PASS " if ok else "FAIL ") + name, flush=True)
def main():
    global RC, LOG
    mon = subprocess.Popen(["dbus-monitor", "--session", "type='method_call',interface='io.github.jimbambuli.ahl.Drive'"], stdout=open(MON, "w"), stderr=subprocess.DEVNULL)
    time.sleep(0.3)
    for a in sys.argv[6:]:
        kind, _, arg = a.partition(":")
        arg, _, pat = arg.partition("=>") if kind in ("click", "dclick", "type", "notify-click", "tap", "tapxy", "scroll", "scale", "resize", "close", "clickcolor", "fake", "output", "dragin", "dragcolor", "tdragcolor") else (arg, "", "")
        since = log_len()
        if kind == "app":
            RC, LOG = arg, os.path.join(os.path.dirname(LOG), arg + ".log")
            step(a, os.path.exists(LOG))
        elif kind == "click":   # the view may be in the dump before its window is laid out on screen: up to 10 s
            p, until = target(arg, False), time.time() + 10
            while p is None and time.time() < until: time.sleep(0.2); p = target(arg, time.time() >= until)
            if p: subprocess.run([FAKEIN, "abs", str(p[0]), str(p[1]), "sleep", "80", "btn", "272", "1", "sleep", "50", "btn", "272", "0", "sleep", "80"])
            step(a, p is not None and (not pat or wait_log(pat, since)))
        elif kind == "clickcolor":   # the middle of what shows RRGGBB in a screenshot (within 5 s)
            c = color_at(arg)
            if c: subprocess.run([FAKEIN, "abs", str(c[0]), str(c[1]), "sleep", "80", "btn", "272", "1", "sleep", "50", "btn", "272", "0", "sleep", "80"])
            step(a, c is not None and (not pat or wait_log(pat, since)))
        elif kind in ("dragcolor", "tdragcolor"):   # RRGGBB,RRGGBB: pressed in the middle of the first color, moved in steps to the second's, released
            c1, c2 = color_at(arg.split(",")[0]), color_at(arg.split(",")[1])
            if c1 and c2 and kind == "dragcolor":
                cmd = [FAKEIN, "abs", str(c1[0]), str(c1[1]), "sleep", "100", "btn", "272", "1", "sleep", "150"]
                for k in range(1, 9): cmd += ["abs", str(c1[0] + (c2[0] - c1[0]) * k / 8), str(c1[1] + (c2[1] - c1[1]) * k / 8), "sleep", "80"]
                subprocess.run(cmd + ["sleep", "300", "btn", "272", "0", "sleep", "300"])
            elif c1 and c2:   # a finger: down, moved in steps (each a frame), up
                cmd = [FAKEIN, "abs", str(c1[0]), str(c1[1]), "sleep", "100", "tdown", "0", str(c1[0]), str(c1[1]), "tframe", "sleep", "150"]   # (the touch device of fakein comes first)
                for k in range(1, 9): cmd += ["tmove", "0", str(c1[0] + (c2[0] - c1[0]) * k / 8), str(c1[1] + (c2[1] - c1[1]) * k / 8), "tframe", "sleep", "80"]
                subprocess.run(cmd + ["sleep", "300", "tup", "0", "tframe", "sleep", "300"])
            step(a, bool(c1 and c2) and (not pat or wait_log(pat, since, 10.0)))
        elif kind == "edge":   # N: the window's right edge dragged by N logical pixels, in steps
            n = int(arg); geo = geometry()
            if geo:
                gx, gy, gw, gh = geo[-1]; cmd = [FAKEIN, "abs", str(gx + gw + 2), str(gy + gh / 2), "sleep", "200", "btn", "272", "1", "sleep", "100"]
                for i in range(1, 31): cmd += ["abs", str(gx + gw + 2 + n * i / 30), str(gy + gh / 2), "sleep", "25"]
                subprocess.run(cmd + ["btn", "272", "0", "sleep", "300"])
            step(a, bool(geo))
        elif kind == "dclick":   # double click (DocumentsUI with a mouse: a click selects, a double click opens)
            p = target(arg)
            if p: subprocess.run([FAKEIN, "abs", str(p[0]), str(p[1]), "sleep", "80", "btn", "272", "1", "sleep", "40", "btn", "272", "0",
                                  "sleep", "60", "btn", "272", "1", "sleep", "40", "btn", "272", "0", "sleep", "80"])
            step(a, p is not None and (not pat or wait_log(pat, since)))
        elif kind == "scale":
            ok = subprocess.run(["kscreen-doctor", "output.1.scale." + arg], capture_output=True).returncode == 0
            step(a, ok and (not pat or wait_log(pat, since)))
        elif kind == "resize":   # W,H: client area in logical pixels; the frame keeps its decoration around it
            w, h = [int(x) for x in arg.split(",")]
            kwin_js('const l = workspace.windowList().filter(w => ours(w, "%s")); const w = l[l.length - 1]; '
                    'if (w) { const f = w.frameGeometry, c = w.clientGeometry; '
                    'w.frameGeometry = {x: f.x, y: f.y, width: %d + f.width - c.width, height: %d + f.height - c.height}; }' % (RC, w, h))
            step(a, not pat or wait_log(pat, since))
        elif kind == "move":   # X,Y: the frame's top left in logical pixels
            x, y = [int(v) for v in arg.split(",")]
            kwin_js('const l = workspace.windowList().filter(w => ours(w, "%s")); const w = l[l.length - 1]; '
                    'if (w) { const f = w.frameGeometry; w.frameGeometry = {x: %d, y: %d, width: f.width, height: f.height}; }' % (RC, x, y))
            step(a, bool(geometry()))
        elif kind == "minimize":
            kwin_js('for (const w of workspace.windowList()) if (ours(w, "%s")) { w.minimized = %s; if (!w.minimized) workspace.activeWindow = w; }' % (RC, "true" if arg == "1" else "false"))
            step(a, True)
        elif kind == "dragin":   # RC,X,Y: a drag from the desktop: the other client's window RC to the top left, in front; the
            # left button pressed in its middle (it starts the drag), the pointer in steps to X, Y of the app's window (as at), released
            rc, tx, ty = arg.split(",")
            kwin_js('for (const w of workspace.windowList()) if (ours(w, "%s")) { w.frameGeometry = {x: 0, y: 0, width: w.frameGeometry.width, height: w.frameGeometry.height}; workspace.activeWindow = w; }' % rc)
            time.sleep(0.5)
            src, geo = geometry(rc), geometry()
            if src and geo:
                sx, sy, sw, sh = src[-1]; gx, gy, gw, gh = geo[-1]
                x = gw * float(tx[:-1]) / 100 if tx.endswith("%") else float(tx); y = float(ty)
                x, y = gx + x + (gw if x < 0 else 0), gy + y + (gh if y < 0 else 0)
                cmd = [FAKEIN, "abs", str(sx + sw / 2), str(sy + sh / 2), "sleep", "150", "btn", "272", "1", "sleep", "200"]
                for k in range(1, 7): cmd += ["abs", str(sx + sw / 2 + (x - sx - sw / 2) * k / 6), str(sy + sh / 2 + (y - sy - sh / 2) * k / 6), "sleep", "100"]
                subprocess.run(cmd + ["sleep", "300", "btn", "272", "0", "sleep", "300"])
            else: print("dragin: no window %s or app window (%s, %s)" % (rc, src, geo), flush=True)
            step(a, bool(src and geo) and (not pat or wait_log(pat, since, 10.0)))
        elif kind == "maximize":   # 0|1: the desktop maximizes the app's windows (1) or restores them
            kwin_js('for (const w of workspace.windowList()) if (ours(w, "%s")) w.setMaximize(%s, %s);' % (RC, *(["true" if arg == "1" else "false"] * 2)))
            step(a, True)
        elif kind == "output":   # N: the desktop moves the app's windows to its output N (1, 2: gui.sh AHL_OUTPUT2)
            kwin_js('for (const w of workspace.windowList()) if (ours(w, "%s")) workspace.sendClientToScreen(w, workspace.screens.find(s => s.name == "Virtual-%d"));' % (RC, int(arg) - 1))
            step(a, not pat or wait_log(pat, since))
        elif kind == "close":
            kwin_js('for (const w of workspace.windowList()) if (ours(w, "%s")) w.closeWindow();' % RC)
            step(a, not pat or wait_log(pat, since))
        elif kind == "quiet":
            secs, cpu, wakes = [float(x) for x in arg.split(",")]
            u0, w0 = usage(); time.sleep(secs); u1, w1 = usage()
            step("%s: %d ms, %d wakes" % (a, u1 - u0, w1 - w0), u0 > 0 and u1 - u0 <= cpu and w1 - w0 <= wakes)
        elif kind == "tapxy":   # X,Y[,MS]: window-relative point (GL surfaces have no views), button held MS (default 50)
            v = [float(x) for x in arg.split(",")]; geo = geometry()
            if geo: subprocess.run([FAKEIN, "abs", str(geo[-1][0] + v[0]), str(geo[-1][1] + v[1]), "sleep", "80", "btn", "272", "1",
                                    "sleep", str(int(v[2]) if len(v) > 2 else 50), "btn", "272", "0", "sleep", "80"])
            step(a, bool(geo) and (not pat or wait_log(pat, since)))
        elif kind == "type":
            cmd = [FAKEIN]
            for ch in arg:
                if ch in SHIFTED: cmd += ["key", "42", "1", "key", str(SHIFTED[ch]), "1", "sleep", "20", "key", str(SHIFTED[ch]), "0", "key", "42", "0", "sleep", "30"]
                elif ch.lower() in KEYS:
                    k = str(KEYS[ch.lower()]); sh = ch.isupper()
                    cmd += (["key", "42", "1"] if sh else []) + ["key", k, "1", "sleep", "20", "key", k, "0"] + (["key", "42", "0"] if sh else []) + ["sleep", "30"]
            subprocess.run(cmd)
            step(a, not pat or wait_log(pat, since))
        elif kind == "notify-click":
            nid = None
            for _ in range(30):
                try: lines = open(O + "/notify.log").read().splitlines()
                except OSError: lines = []
                ids = [l.split()[1] for l in lines if l.startswith("NOTIFY ") and l.split(" ", 2)[2].split("|")[1] == arg]
                if ids: nid = ids[-1]; break
                time.sleep(0.2)
            if nid: subprocess.run(["gdbus", "call", "--session", "--dest", "org.freedesktop.Notifications", "--object-path",
                                    "/org/freedesktop/Notifications", "--method", "io.github.jimbambuli.ahl.TestNotify.Click", nid], capture_output=True)
            step(a, nid is not None and (not pat or wait_log(pat, since)))
        elif kind == "waitlog":
            step(a, wait_log(arg, 0, 60.0))
        elif kind == "tap":
            m = None; off = re.search(r'@(-?[0-9]+),(-?[0-9]+)$', arg); dx = dy = 0.0
            if off: dx, dy = float(off.group(1)), float(off.group(2)); arg = arg[:off.start()]
            for m in re.finditer(arg, open(LOG, errors="replace").read()): pass
            geo = geometry()
            if m and geo:
                x, y = geo[-1][0] + float(m.group(1)) + dx, geo[-1][1] + float(m.group(2)) + dy
                subprocess.run([FAKEIN, "abs", str(x), str(y), "sleep", "80", "btn", "272", "1", "sleep", "50", "btn", "272", "0", "sleep", "80"])
            else: print("tap: no %s (geometry %s)" % (arg, geo), flush=True)
            step(a, bool(m and geo) and (not pat or wait_log(pat, since, 20.0)))
        elif kind == "fake":   # raw fakein steps at the window centre (btn CODE 1|0, key CODE 1|0, axis V, haxis V, sleep MS), comma-separated
            geo = geometry()
            if geo:
                gx, gy, gw, gh = geo[-1]; st = arg.split(","); i = 0
                while i < len(st):   # tdown/tmove ID X Y: a finger at X, Y (dp) from the window's top left
                    if st[i] in ("tdown", "tmove"):   # (as at: Y < 0 from the bottom, X as N% of the width)
                        x = gw * float(st[i + 2][:-1]) / 100 if st[i + 2].endswith("%") else float(st[i + 2]); y = float(st[i + 3])
                        st[i + 2], st[i + 3] = str(gx + x), str(gy + y + (gh if y < 0 else 0)); i += 3
                    elif st[i] == "at":   # the pointer at X, Y from the top left (X < 0: from the right edge, Y < 0: from the bottom; X as N%: of the width)
                        x = gw * float(st[i + 1][:-1]) / 100 if st[i + 1].endswith("%") else float(st[i + 1]); y = float(st[i + 2])
                        st[i:i + 3] = ["abs", str(gx + x + (gw if x < 0 else 0)), str(gy + y + (gh if y < 0 else 0))]; i += 2
                    i += 1
                subprocess.run([FAKEIN, "abs", str(gx + gw / 2), str(gy + gh / 2), "sleep", "80"] + st + ["sleep", "80"])
            step(a, bool(geo) and (not pat or wait_log(pat, since, 10.0)))
        elif kind == "scroll":
            geo = geometry(); n, _, at = arg.partition("@"); n = int(n)
            if geo:
                gx, gy, gw, gh = geo[-1]
                px, py = (gx + gw / 2, gy + gh / 2) if not at else (gx + float(at.split(",")[0]), gy + float(at.split(",")[1]))
                cmd = [FAKEIN, "abs", str(px), str(py), "sleep", "80"]
                for _ in range(abs(n)): cmd += ["axis", "15" if n > 0 else "-15", "sleep", "60"]
                subprocess.run(cmd)
            step(a, bool(geo) and (not pat or wait_log(pat, since, 10.0)))
        elif kind == "scrollto":
            geo = geometry(); p = target(arg, False)
            for d in ([15] * 40 + [-15] * 80) if geo and not p else []:
                gx, gy, gw, gh = geo[-1]
                subprocess.run([FAKEIN, "abs", str(gx + gw / 2), str(gy + gh / 2), "sleep", "80", "axis", str(d), "sleep", "250"])
                p = target(arg, False)
                if p: break
            step(a, p is not None)
        elif kind == "color":
            want, _, pct = arg.partition("=")
            want = [int(want[i:i + 2], 16) for i in (0, 2, 4)]
            p = "%s/shot-color.png" % O
            subprocess.run(["spectacle", "-b", "-n", "-f", "-o", p], capture_output=True)
            try:
                from PIL import Image
                b = Image.open(p).convert("RGB").tobytes(); total = len(b) // 3
                n = sum(1 for i in range(0, len(b), 3) if abs(b[i] - want[0]) <= 8 and abs(b[i + 1] - want[1]) <= 8 and abs(b[i + 2] - want[2]) <= 8)
                print("color %s: %.1f %% of %d pixels" % (arg, 100.0 * n / total, total), flush=True)
                step(a, 100.0 * n / total >= float(pct))
            except (OSError, ImportError) as e: print("color: %s" % e, flush=True); step(a, False)
        elif kind == "rss":
            nrss[0] += 1
            for pid in os.listdir("/proc"):
                if not pid.isdigit(): continue
                try:
                    cmd = vm_cmd(pid)
                    if not any(c.endswith(b"dalvikvm64") for c in cmd) or b"ahl.D" not in cmd: continue
                    if ("AHL_RUN=%s/run/b" % O).encode() not in open("/proc/%s/environ" % pid, "rb").read().split(b"\0"): continue   # this run only
                    st = dict(l.split(":", 1) for l in open("/proc/%s/status" % pid) if ":" in l)
                    nspid = st.get("NSpid", "").split()[-1] if st.get("NSpid") else pid
                    print("RSS pid %s (ns %s) uid %s rss %s hwm %s args %s" % (pid, nspid, st["Uid"].split()[0], st["VmRSS"].strip(),
                          st["VmHWM"].strip(), b" ".join(cmd[cmd.index(b"ahl.D"):]).decode()), flush=True)
                    r = dict((l.split(":")[0], int(l.split()[1])) for l in open("/proc/%s/smaps_rollup" % pid) if l.split()[-1] == "kB")
                    print("MEM pid %s (ns %s) pss %d uss %d kB" % (pid, nspid, r["Pss"], r["Private_Clean"] + r["Private_Dirty"]), flush=True)
                    if r["Rss"] > 20000: open("%s/smaps-%s-%d.txt" % (O, nspid, nrss[0]), "w").write(open("/proc/%s/smaps" % pid).read())
                except (OSError, KeyError, ValueError): pass
            step(a, True)
        elif kind == "key":
            subprocess.run([FAKEIN, "key", arg, "1", "sleep", "20", "key", arg, "0"]); step(a, True)
        elif kind == "shot":
            time.sleep(0.5); subprocess.run(["spectacle", "-b", "-n", "-f", "-o", "%s/shot-%s.png" % (O, arg)], capture_output=True)
            step(a, os.path.exists("%s/shot-%s.png" % (O, arg)))
        elif kind == "see":   # a view showing TEXT exists (window layer dump), within 3 s
            ok = False
            for _ in range(10):
                if any(v[4] == arg for v in dump()[1]): ok = True; break
                time.sleep(0.3)
            step(a, ok)
        elif kind == "classes":   # every window of the desktop: resource class and desktop file name (the task bar's entry)
            tag = "AHLCLS%d" % (nscript[0] + 1)
            kwin_js('let s = "%s"; for (const w of workspace.windowList()) if (w.caption) s += "|" + w.resourceClass + " " + w.desktopFileName; '
                    'callDBus("io.github.jimbambuli.ahl.drive", "/drive", "io.github.jimbambuli.ahl.Drive", "geo", s);' % tag)
            got = None
            for _ in range(60):
                got = next((l.strip()[len('string "'):-1].split("|")[1:] for l in open(MON, errors="replace") if '"' + tag in l), None)
                if got is not None: break
                time.sleep(0.05)
            print("CLASSES " + " ; ".join(got or []), flush=True); step(a, got is not None)
        elif kind == "dump": print("VIEWS " + " | ".join("%s:%s" % (v[3], v[4]) for v in dump()[1] if v[4]), flush=True)
        elif kind == "wait": time.sleep(float(arg))
        elif kind == "stack": open(HK + "/stack", "w").close(); time.sleep(0.5)   # main thread Java stack into APPLOG
    mon.terminate()
    return 0 if all(res) else 1
sys.exit(main())
