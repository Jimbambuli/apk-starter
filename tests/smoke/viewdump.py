#!/usr/bin/python3 -I
"""The views of the visible windows from WindowManager's dump (`cmd window dump-visible-window-views`: a zip, one entry per
window, each AOSP's ViewHierarchyEncoder stream of ViewDebug.dumpEncoded), as lines "WINDOW CLASS ID X Y W H" with the view's
place on the display in pixels (the window's place plus each ancestor's offset, scroll and translation). Only views shown
(visibility VISIBLE up to the root) are listed.
usage: viewdump.py ZIP [WINDOW-REGEX]          the lines
       viewdump.py --pick SELECTOR < LINES     "X Y" of the selected view's middle; exit 1 if there is none
SELECTOR: id/NAME or PACKAGE:id/NAME (its resource id; the last match), or CLASS[#N] (the N-th view, default 1, whose class
name ends with .CLASS or is CLASS, in the window's order)."""
import re, struct, sys, zipfile

def parse(data):
    """The stream: top-level properties (window:left, window:top), the root view's map, the property name table."""
    pos = [0]
    def take(n):
        b = data[pos[0]:pos[0] + n]; pos[0] += n; return b
    def value():
        sig = take(1)
        if sig == b"M":
            m = {}
            while True:
                assert take(1) == b"S"; k = struct.unpack(">h", take(2))[0]
                if k == 0: return m
                m[k] = value()
        if sig == b"S": return struct.unpack(">h", take(2))[0]
        if sig == b"I": return struct.unpack(">i", take(4))[0]
        if sig == b"J": return struct.unpack(">q", take(8))[0]
        if sig == b"F": return struct.unpack(">f", take(4))[0]
        if sig == b"D": return struct.unpack(">d", take(8))[0]
        if sig == b"Z": return take(1) != b"\0"
        if sig == b"B": return take(1)[0]
        if sig == b"R": n = struct.unpack(">h", take(2))[0]; return take(n).decode("utf-8", "replace")
        raise ValueError("signature %r at %d" % (sig, pos[0] - 1))
    top, maps = {}, []
    while pos[0] < len(data):
        if data[pos[0]:pos[0] + 1] == b"S":
            take(1); k = struct.unpack(">h", take(2))[0]; top[k] = value()
        else:
            maps.append(value())
    names = {k: v for k, v in maps[-1].items() if isinstance(v, str)}   # index -> name (its own "__name__" entry aside)
    named = lambda m: {names.get(k, k): (named(v) if isinstance(v, dict) else v) for k, v in m.items()}
    return named(top), named(maps[0])

def walk(win, v, x, y, out):
    if v.get("misc:visibility", 0) not in (0, "VISIBLE"): return
    left = x + v.get("layout:left", 0) + v.get("drawing:translationX", 0)
    top = y + v.get("layout:top", 0) + v.get("drawing:translationY", 0)
    w, h = v.get("layout:width", 0), v.get("layout:height", 0)
    out.append("%s %s %s %d %d %d %d" % (win, v.get("meta:__name__", "?"), v.get("id", "NO_ID") or "NO_ID", left, top, w, h))
    cx, cy = left - v.get("scrolling:scrollX", 0), top - v.get("scrolling:scrollY", 0)
    for k in sorted((k for k in v if isinstance(k, str) and k.startswith("meta:__child__")), key=lambda k: int(k[14:])):
        walk(win, v[k], cx, cy, out)

def pick(sel, lines):
    rows = [l.split() for l in lines if len(l.split()) == 7]
    if "id/" in sel:
        hits = [r for r in rows if r[2] == sel or r[2].endswith(":" + sel) or ("id/" + r[2].split("id/")[-1]) == sel]
    else:
        c, n = (sel.split("#") + ["1"])[:2]
        hits = [r for r in rows if r[1] == c or r[1].endswith("." + c)][int(n) - 1:int(n)]
    hits = [r for r in hits if int(r[5]) > 0 and int(r[6]) > 0]
    if not hits: return None
    x, y, w, h = map(int, hits[-1][3:7]); return "%d %d" % (x + w // 2, y + h // 2)

if __name__ == "__main__":
    if sys.argv[1] == "--pick":
        p = pick(sys.argv[2], sys.stdin.read().splitlines())
        if p is None: sys.exit(1)
        print(p); sys.exit(0)
    out = []
    try: z = zipfile.ZipFile(sys.argv[1])
    except (zipfile.BadZipFile, OSError) as e: print("no dump: %s" % e, file=sys.stderr); sys.exit(1)
    for e in z.namelist():
        if not re.search(sys.argv[2] if len(sys.argv) > 2 else ".", e): continue
        try: top, root = parse(z.read(e))
        except Exception as ex: print("%s: %s" % (e, ex), file=sys.stderr); continue
        walk(e.replace(" ", "_"), root, top.get("window:left", 0), top.get("window:top", 0), out)
    print("\n".join(out))
