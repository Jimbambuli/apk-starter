#!/usr/bin/env python3
"""Defaults of a fresh AOSP SettingsProvider database -> broker/settings-defaults.txt ("table name value" per line).
Reads DatabaseHelper.java (load*Setting calls of loadVolumeLevels .. loadGlobalSettings, i.e. what onCreate inserts),
res/values/defaults.xml of SettingsProvider and android/provider/Settings.java for the key names.
usage: settings-defaults.py DatabaseHelper.java defaults.xml Settings.java > broker/settings-defaults.txt
Calls whose value is not a literal or a resource (device-dependent expressions) are skipped and listed on stderr."""
import re, sys, xml.etree.ElementTree as ET

dbh, dxml, sjava = sys.argv[1:4]
src = open(dbh).read()
a = src.index("    private void loadVolumeLevels("); b = src.index("    private void loadSetting(SQLiteStatement")
body = src[a:b]

res = {}
for e in ET.parse(dxml).getroot():
    if e.get("name"): res[(e.tag, e.get("name"))] = (e.text or "").strip()

# Settings.java: constants per nested class (System/Secure/Global), with "@Readable" etc. ignored
cls = {}; cur = None; depth = 0; stack = []
for line in open(sjava):
    m = re.match(r"\s*public static (?:final )?class (\w+)", line)
    if m: stack.append((m.group(1), depth))
    depth += line.count("{") - line.count("}")
    while stack and depth <= stack[-1][1]: stack.pop()
    m = re.match(r'\s*public static final String (\w+)\s*=\s*"([^"]*)";', line)
    if m and stack: cls.setdefault(stack[-1][0], {})[m.group(1)] = m.group(2)
alias = {"Settings.System": "System", "Settings.Secure": "Secure", "Settings.Global": "Global",
         "System": "System", "Secure": "Secure", "Global": "Global"}

helpers = [(h.start(), h.group(1)) for h in re.finditer(r"private void (\w+)\(SQLiteStatement stmt\)", body)]
def table_of(pos):
    # table of the INSERT statement in force: last "INTO x(" before the call; inside a helper taking the statement
    # (loadDefaultAnimationSettings(stmt) ...) the one before the helper's call site
    inside = [n for p, n in helpers if p < pos and not re.search(r"\n    private void ", body[p + 1:pos])]
    if inside: pos = body.index(inside[-1] + "(stmt);")
    m = list(re.finditer(r"INTO (\w+)\(", body[:pos]))
    return m[-1].group(1) if m else None

out = []; skipped = []
for m in re.finditer(r"load(Boolean|Integer|String|Fraction|)Setting\(stmt,\s*([\w.]+),\s*([^;]*?)\);", body, re.S):
    kind, key, val = m.group(1), m.group(2), " ".join(m.group(3).split())
    t = table_of(m.start())
    c, _, k = key.rpartition(".")
    name = cls.get(alias.get(c, c), {}).get(k) if c else None
    if name is None:
        for d in ("System", "Secure", "Global"):
            if k in cls.get(d, {}): name = cls[d][k]; break
    v = None
    r = re.fullmatch(r"R\.(\w+)\.(\w+)(?:,\s*(\d+))?", val)
    if r:
        tag = {"bool": "bool", "integer": "integer", "string": "string", "fraction": "fraction"}.get(r.group(1))
        x = res.get((tag, r.group(2)))
        if x is not None:
            if kind == "Boolean": v = "1" if x == "true" else "0"
            elif kind == "Fraction": v = str(float(x.rstrip("%")) / 100 * int(r.group(3) or 1))
            else: v = x.strip('"')
    elif re.fullmatch(r"-?\d+(\.\d+)?f?", val): v = val.rstrip("f")
    elif re.fullmatch(r'"[^"]*"', val): v = val[1:-1]
    elif val in ("true", "false"): v = "1" if val == "true" else "0"
    if name is None or v is None or t is None: skipped.append(f"{t} {key} = {val}"); continue
    out.append((t, name, v))

seen = set()
for t, n, v in out:
    if (t, n) in seen: continue
    seen.add((t, n)); print(f"{t} {n} {v}")
for s in skipped: print("skipped:", s, file=sys.stderr)
