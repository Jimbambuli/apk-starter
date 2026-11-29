#!/usr/bin/python3 -I
"""Drive one broker-started app through the compositor (fakein: org_kde_kwin_fake_input). Window geometry from KWin
scripting (D-Bus), view positions from the window layer's dump (HOOKS/views.txt).
usage: appdrive.py OUTDIR APPLOG HOOKS FAKEIN RESOURCECLASS ACTION...
  click:TEXT[=>LOGPATTERN]  click the (last) view showing TEXT; PASS if LOGPATTERN (regex) appears in APPLOG afterwards
  type:STRING[=>LOGPATTERN] type ASCII letters/digits/space/.+-*/= via evdev keys
  see:TEXT                 PASS if a view shows TEXT   dump: list views with text
  notify-click:SUMMARY[=>LOGPATTERN]  wait for a notification SUMMARY (notifyd.py, OUTDIR/notify.log), click it
  key:CODE                 one evdev key   stack: main thread stack into APPLOG   shot:NAME   screenshot OUTDIR/shot-NAME.png   wait:SECONDS"""
import os, re, subprocess, sys, time
O, LOG, HK, FAKEIN, RC = sys.argv[1:6]
nscript = [0]
def log_len(): return os.path.getsize(LOG)
def wait_log(pat, since, t=6.0):
    end = time.time() + t
    while time.time() < end:
        if re.search(pat, open(LOG, errors="replace").read()[since:]): return True
        time.sleep(0.05)
    return False
def kwin_js(js):
    nscript[0] += 1
    p = "%s/kwin-script-%d.js" % (O, nscript[0]); open(p, "w").write(js)
    out = subprocess.run(["dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting",
                          "org.kde.kwin.Scripting.loadScript", "string:" + p, "string:wegc%d" % nscript[0]], capture_output=True, text=True).stdout
    m = re.search(r"int32 (-?\d+)", out)
    if m and int(m.group(1)) >= 0:
        subprocess.run(["dbus-send", "--session", "--print-reply", "--dest=org.kde.KWin", "/Scripting/Script" + m.group(1),
                        "org.kde.kwin.Script.run"], capture_output=True)
MON = O + "/kwin-dbus.log"
def geometry():
    tag = "WEGCGEO%d" % (nscript[0] + 1)
    kwin_js('let s = "%s"; for (const w of workspace.windowList()) if (w.resourceClass == "%s") '
            's += "|" + w.caption + "|" + w.clientGeometry.x + "|" + w.clientGeometry.y + "|" + w.clientGeometry.width + "|" + w.clientGeometry.height; '
            'callDBus("org.wegc.drive", "/drive", "org.wegc.Drive", "geo", s);' % (tag, RC))
    for _ in range(60):
        for l in open(MON, errors="replace"):
            if '"' + tag in l:
                p = l.strip()[len('string "'):-1].split("|")[1:]
                return [tuple(float(v) for v in p[i + 1:i + 5]) for i in range(0, len(p) - 4, 5)]
        time.sleep(0.05)
    return []
def dump():
    v = HK + "/views.txt"
    old = os.path.getmtime(v) if os.path.exists(v) else 0
    open(HK + "/dump", "w").close()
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
def target(text):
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
    print("no target %r, views: %s" % (text, [v[4] for v in views][:40]), flush=True)
    return None
KEYS = {c: 2 + i for i, c in enumerate("1234567890")}
KEYS.update({c: k for c, k in zip("qwertyuiop", range(16, 26))}); KEYS.update({c: k for c, k in zip("asdfghjkl", range(30, 39))})
KEYS.update({c: k for c, k in zip("zxcvbnm", range(44, 51))}); KEYS.update({" ": 57, ".": 52, "-": 12, "=": 13, "/": 53})
SHIFTED = {"+": 13, "*": 9}
res = []
def step(name, ok): res.append(ok); print(("PASS " if ok else "FAIL ") + name, flush=True)
def main():
    mon = subprocess.Popen(["dbus-monitor", "--session", "type='method_call',interface='org.wegc.Drive'"], stdout=open(MON, "w"), stderr=subprocess.DEVNULL)
    time.sleep(0.3)
    for a in sys.argv[6:]:
        kind, _, arg = a.partition(":")
        arg, _, pat = arg.partition("=>") if kind in ("click", "type", "notify-click") else (arg, "", "")
        since = log_len()
        if kind == "click":
            p = target(arg)
            if p: subprocess.run([FAKEIN, "abs", str(p[0]), str(p[1]), "sleep", "80", "btn", "272", "1", "sleep", "50", "btn", "272", "0", "sleep", "80"])
            step(a, p is not None and (not pat or wait_log(pat, since)))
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
                                    "/org/freedesktop/Notifications", "--method", "org.wegc.TestNotify.Click", nid], capture_output=True)
            step(a, nid is not None and (not pat or wait_log(pat, since)))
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
        elif kind == "dump": print("VIEWS " + " | ".join("%s:%s" % (v[3], v[4]) for v in dump()[1] if v[4]), flush=True)
        elif kind == "wait": time.sleep(float(arg))
        elif kind == "stack": open(HK + "/stack", "w").close(); time.sleep(0.5)   # main thread Java stack into APPLOG
    mon.terminate()
    return 0 if all(res) else 1
sys.exit(main())
