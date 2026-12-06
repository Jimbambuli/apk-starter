#!/usr/bin/python3 -I
"""Smoke test driver for the window layer (run inside the private KWin session by run.sh).
Real input through the compositor (fakein: org_kde_kwin_fake_input), window geometry from KWin scripting (D-Bus),
view positions from the window layer's dump (OUTDIR/views.txt). Steps: dialog (in-window layer), popup menu
(xdg_popup), primary selection + middle click, resize -> configuration change, second activity (own toplevel),
desktop close -> finish. Writes OUTDIR/drive.txt; exit 0 if every step passed."""
import os, re, subprocess, sys, time
O, FAKEIN = sys.argv[1], sys.argv[2]
LOG = O + "/art.log"
res = []
nscript = [0]

def log_has(pat, since=0):
    with open(LOG, errors="replace") as f:
        return re.search(pat, f.read()[since:]) is not None
def log_len():
    return os.path.getsize(LOG)
def wait_log(pat, since, t=8.0):
    end = time.time() + t
    while time.time() < end:
        if log_has(pat, since): return True
        time.sleep(0.05)
    return False
def step(name, ok, info=""):
    res.append((name, ok)); print(("PASS " if ok else "FAIL ") + name + (" " + info if info else ""), flush=True)

def kwin_js(js):
    nscript[0] += 1
    p = "%s/kwin-script-%d.js" % (O, nscript[0])
    open(p, "w").write(js)
    out = subprocess.run(["dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting",
                          "org.kde.kwin.Scripting.loadScript", "string:" + p, "string:ahl%d" % nscript[0]],
                         capture_output=True, text=True).stdout
    m = re.search(r"int32 (-?\d+)", out)
    if not m or int(m.group(1)) < 0: print("kwin script not loaded:", out); return
    r = subprocess.run(["dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting/Script" + m.group(1),
                        "org.kde.kwin.Script.run"], capture_output=True, text=True)
    if r.returncode: print("kwin script run:", r.stderr.strip())

MON = O + "/kwin-dbus.log"
def geometry():
    """client geometry (logical) of our toplevels by caption: a KWin script sends it by callDBus (seen by dbus-monitor)"""
    tag = "AHLGEO%d" % (nscript[0] + 1)
    kwin_js('let s = "%s"; for (const w of workspace.windowList()) if (w.resourceClass == "org.example.ahl.demo") '
            's += "|" + w.caption + "|" + w.clientGeometry.x + "|" + w.clientGeometry.y + "|" + w.clientGeometry.width + "|" + w.clientGeometry.height; '
            'callDBus("io.github.jimbambuli.ahl.drive", "/drive", "io.github.jimbambuli.ahl.Drive", "geo", s);' % tag)
    for _ in range(60):
        for l in open(MON, errors="replace"):
            if '"' + tag in l:
                p = l.strip()[len('string "'):-1].split("|")[1:]
                return {p[i]: tuple(float(v) for v in p[i + 1:i + 5]) for i in range(0, len(p) - 4, 5)}
        time.sleep(0.05)
    return {}

def dump():
    v = O + "/views.txt"
    old = os.path.getmtime(v) if os.path.exists(v) else 0
    open(O + "/dump", "w").close()
    for _ in range(100):
        if os.path.exists(v) and os.path.getmtime(v) != old: break
        time.sleep(0.03)
    wins, views = {}, []
    for l in open(v):
        p = l.split()
        if p[0] == "win":
            fr = [int(x) for x in re.findall(r"-?\d+", p[6])]
            wins[int(p[1])] = {"role": p[2], "task": int(p[4]), "frame": fr, "scale": int(p[10]) / 120.0, "title": l.split(" title ", 1)[1].strip()}
        elif p[0] == "view":
            views.append((int(p[1]), float(p[2]), float(p[3]), p[4], " ".join(p[5:])))
    return wins, views

def popup_pos(wid):
    m = None
    for m in re.finditer(r"WIN %d popup configured \d+x\d+ at (-?\d+),(-?\d+)" % wid, open(LOG, errors="replace").read()): pass
    return (int(m.group(1)), int(m.group(2))) if m else (0, 0)

def origin(wid, wins, geo):
    """global logical position of a window's surface origin"""
    w = wins[wid]
    root = [k for k, x in wins.items() if x["task"] == w["task"] and x["role"] == "toplevel"][0]
    gx, gy = geo[wins[root]["title"]][:2]
    if w["role"] == "layer": return gx + w["frame"][0] / w["scale"], gy + w["frame"][1] / w["scale"]
    if w["role"] == "popup":
        px, py = popup_pos(wid); return gx + px, gy + py
    return gx, gy

def find(text, wins, views):
    for (wid, x, y, cls, t) in reversed(views):
        if t == text and wid in wins: return wid, x, y
    return None

def click(text, btn=0x110, n=1):
    wins, views = dump(); geo = geometry(); f = find(text, wins, views)
    if not f or not geo: print("no target", text, f, geo); return False
    ox, oy = origin(f[0], wins, geo)
    cmd = [FAKEIN, "abs", str(ox + f[1]), str(oy + f[2]), "sleep", "60"]
    for _ in range(n): cmd += ["btn", str(btn), "1", "sleep", "40", "btn", str(btn), "0", "sleep", "60"]
    subprocess.run(cmd); return True

def keys(*codes):
    cmd = [FAKEIN]
    for c in codes: cmd += ["key", str(c), "1", "sleep", "20"]
    for c in reversed(codes): cmd += ["key", str(c), "0", "sleep", "20"]
    subprocess.run(cmd)

def shot(name):
    subprocess.run(["spectacle", "-b", "-n", "-f", "-o", O + "/" + name], capture_output=True)

def main():
    mon = subprocess.Popen(["dbus-monitor", "--session", "type='method_call',interface='io.github.jimbambuli.ahl.Drive'"], stdout=open(MON, "w"), stderr=subprocess.DEVNULL)
    time.sleep(0.3)
    try: return steps()
    finally: mon.terminate()

def steps():
    wins, views = dump(); geo = geometry()
    main_win = [k for k, w in wins.items() if w["role"] == "toplevel"]
    step("toplevel title", geo.get("AHL demo") is not None, str(geo))
    step("server-side decoration", log_has(r"WIN 1 decoration server_side"))
    s = log_len(); click("Show dialog")
    step("dialog as layer", wait_log(r"DEMO dialog shown", s) and wait_log(r"as wl_subsurface", s), "")
    time.sleep(0.5); shot("shot-dialog.png")
    s = log_len(); click("OK")
    step("dialog button", wait_log(r"DEMO dialog OK", s) and wait_log(r"WIN remove \d+\(layer", s))
    s = log_len(); click("Show menu")
    step("menu as xdg_popup", wait_log(r"DEMO menu shown", s) and wait_log(r"as xdg_popup", s))
    time.sleep(0.5); shot("shot-menu.png")
    s = log_len(); click("Menu item 2")
    step("menu item", wait_log(r"DEMO menu Menu item 2", s) and wait_log(r"WIN remove \d+\(popup", s))
    s = log_len(); click("Show menu"); wait_log(r"as xdg_popup", s); time.sleep(0.3)
    subprocess.run([FAKEIN, "abs", "5", "5", "sleep", "50", "btn", "0x110", "1", "sleep", "40", "btn", "0x110", "0"])
    step("menu outside click", wait_log(r"popup_done", s) and wait_log(r"DEMO menu dismissed", s))
    s = log_len(); click("Primary selection text"); keys(29, 30)   # Ctrl+A
    ok = wait_log(r"PRIMARY offer \"Primary selection text\"", s)
    pr = subprocess.run(["wl-paste", "--primary", "-n"], capture_output=True, text=True, timeout=5).stdout
    step("primary offer", ok and pr == "Primary selection text", repr(pr))
    s = log_len(); click("Middle click pastes here", btn=0x112)
    step("middle click paste", wait_log(r"DEMO dst text \"Primary selection text\"", s))
    s = log_len()
    kwin_js('for (const w of workspace.windowList()) if (w.caption == "AHL demo") '
            '{ const g = w.frameGeometry; w.frameGeometry = {x: g.x, y: g.y, width: g.width + 200, height: g.height - 100}; }')
    step("resize -> configuration change", wait_log(r"DEMO config changed 680x5\d\d dp", s) and wait_log(r"WIN 1 buffer 680x", s))
    time.sleep(0.5); shot("shot-resized.png")
    s = log_len(); click("Second activity")
    step("second activity toplevel", wait_log(r"DEMO resumed second", s) and wait_log(r"WIN \d+\(toplevel type=1 \S+SecondActivity\) first frame", s))
    time.sleep(0.8); shot("shot-two.png")
    g = geometry()
    step("two toplevels", "AHL demo" in g and "AHL second" in g, str(g))
    s = log_len()
    kwin_js('for (const w of workspace.windowList()) if (w.caption == "AHL second") w.closeWindow();')
    step("desktop close -> finish", wait_log(r"DEMO second destroyed", s) and wait_log(r"WIN remove", s))
    s = log_len()   # desktop scale 1.5 at runtime: preferred fractional scale -> density 240, buffer in device pixels
    r = subprocess.run(["kscreen-doctor", "output.1.scale.1.5"], capture_output=True, text=True, timeout=20)
    step("fractional scale -> density", wait_log(r"WIN 1 fractional scale 180/120 -> density 240", s)
         and wait_log(r"DEMO config changed 680x\d+ dp, density 240", s) and wait_log(r"WIN 1 buffer 1020x\d+", s), r.stderr.strip()[:200])
    # the height is the compositor's: from KWin 6.8.4 a window that no longer fits the output at 1.5 (800 px = 533 logical)
    # is made smaller on the scale change; the density and the width in device pixels (680 x 1.5) are what is checked
    time.sleep(0.5); shot("shot-scale15.png")
    open(O + "/drive.txt", "w").write("".join(("PASS " if ok else "FAIL ") + n + "\n" for n, ok in res))
    return 0 if all(ok for _, ok in res) else 1

sys.exit(main())
