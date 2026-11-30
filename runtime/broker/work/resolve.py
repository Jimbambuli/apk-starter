# Resolve the transitive static_libs of a module from the Android.bp files of the AOSP prebuilts.
# usage: resolve.py X MODULE  -> lines "KIND<TAB>NAME<TAB>PATH" (KIND: aar, jar, src, kt, missing)
import os, re, sys
X, root = sys.argv[1], sys.argv[2]
BPS = ["prebuilts/tools/common/m2/Android.bp", "external/kotlinc/Android.bp",
       "external/jspecify/Android.bp", "external/kotlinx.coroutines/Android.bp"]
for d, _, fs in os.walk(os.path.join(X, "prebuilts/sdk/current/androidx/m2repository")):
    if "Android.bp" in fs:
        BPS.append(os.path.relpath(os.path.join(d, "Android.bp"), X))
mods = {}
def lst(body, key):
    m = re.search(r'\b' + key + r':\s*\[(.*?)\]', body, re.S)
    return re.findall(r'"([^"]+)"', re.sub(r'//[^\n]*', '', m.group(1))) if m else []
for bp in sorted(BPS):
    p = os.path.join(X, bp)
    if not os.path.exists(p):
        continue
    for m in re.finditer(r'^(\w+) \{\n(.*?)^\}', open(p).read(), re.S | re.M):
        kind, body = m.groups()
        n = re.search(r'\bname:\s*"([^"]+)"', body)
        if n:
            mods[n.group(1)] = (kind, os.path.dirname(p), body)
# modules without a prebuilt: stdlib/coroutines use the jars shipped with kotlinc, jspecify and coroutines-android are built from source
OVERRIDE = {"kotlinx_coroutines_android": ("kt", "external/kotlinx.coroutines/ui/kotlinx-coroutines-android/src"),
            "jspecify": ("src", "external/jspecify/src/main/java"),
            "kotlinx_coroutines": ("jar", "external/kotlinc/lib/kotlinx-coroutines-core-jvm.jar")}
seen, order = set(), []
def visit(n):
    if n in seen:
        return
    seen.add(n)
    if n in OVERRIDE:
        order.append(OVERRIDE[n] + (n,)); return
    if n not in mods:
        order.append(("missing", "", n)); return
    kind, d, body = mods[n]
    for f in lst(body, "aars"):
        order.append(("aar", os.path.relpath(os.path.join(d, f), X), n))
    for f in lst(body, "jars"):
        order.append(("jar", os.path.relpath(os.path.join(d, f), X), n))
    for s in lst(body, "static_libs"):
        visit(s)
visit(root)
for k, p, n in order:
    print(k, n, p, sep="\t")
