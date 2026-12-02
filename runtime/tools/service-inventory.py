# service-inventory.py AOSP TREE JDK OUT: which AIDL methods the public API of the framework calls (statically: the bytecode of
# the public methods and of the hidden code they reach), against what this runtime answers: the broker's and the app side's
# Stub subclasses (TREE/broker/broker.dex, TREE/java/wegc.dex), AOSP services it hosts unchanged, the app-local stand-ins
# (java/src/probe/A3.java). Only the difference is what apps can meet. Nothing is called. Writes OUT (data/service-inventory.txt).
import collections, glob, os, re, subprocess, sys, zipfile

X, T, JDK, OUT = sys.argv[1:5]
R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# AOSP code the broker hosts unchanged (probe.Midi, probe.Nsd, WegcLocation): every method answered
HOSTED = {'android.media.midi.IMidiManager': 'midi', 'android.net.connectivity.android.net.nsd.INsdManager': 'servicediscovery',
          'android.net.connectivity.android.net.nsd.INsdServiceConnector': 'servicediscovery',   # jarjar names of the module
          'android.location.ILocationManager': 'location'}
# app process stand-ins (A3.StandIn): service name -> interface; their answers come from the sources below
LOCAL = {'window': 'android.view.IWindowManager', 'display': 'android.hardware.display.IDisplayManager',
         'input': 'android.hardware.input.IInputManager', 'input_method': 'com.android.internal.view.IInputMethodManager',
         'clipboard': 'android.content.IClipboard', 'session': 'android.view.IWindowSession'}
LOCAL_SRC = ['java/src/probe/A3.java', 'java/src/probe/WindowLayer.java', 'java/src/probe/Apps.java', 'java/src/probe/WlClipboard.java', 'java/src/probe/VirtualDisplays.java',
             'java/src/probe/BrokerInput.java']


def class_jars():
    jars = [os.path.realpath(T + '/system/../sdk/framework-classes.jar')]   # framework.jar's classes (components/aosp.sh)
    for line in open(R + '/data/bootjar-paths.txt'):
        f = line.split()
        if len(f) < 2: continue
        d = os.path.dirname(os.path.dirname(X + '/out/soong/.intermediates/' + f[1][2:]))
        for kind in ('jarjar', 'combined', 'javac'):
            j = glob.glob('%s/%s/*.jar' % (d, kind))
            if j: jars.append(j[0]); break
    return jars


def api():
    names = collections.defaultdict(set)   # class -> public method names
    files = glob.glob(X + '/frameworks/base/core/api/current.txt') + glob.glob(X + '/frameworks/base/*/api/current.txt') \
        + glob.glob(X + '/packages/modules/*/framework*/api/current.txt') + glob.glob(X + '/packages/modules/*/*/framework*/api/current.txt')
    for f in files:
        pkg = cls = None
        for l in open(f, errors='replace'):
            m = re.match(r'package ([\w.]+) \{', l)
            if m: pkg = m[1]; continue
            m = re.match(r'  (?:public|protected) [^(]*?\b(?:class|interface|enum|@interface) ([\w.]+)', l)
            if m: cls = pkg + '.' + m[1].replace('.', '$'); names[cls]; continue
            m = re.match(r'    method .*? (\w+)\(', l)
            if m and cls: names[cls].add(m[1])
    return names


ABSTRACT, FW = set(), set()


def javap(jars):
    """class -> (super, {method: set((owner, name, interface?))}) for android.* and com.android.internal.*"""
    cp = ':'.join(jars)
    classes, stubs = [], set()
    for j in jars:
        for n in zipfile.ZipFile(j).namelist():
            if not n.endswith('.class') or not (n.startswith('android/') or n.startswith('com/android/internal/')): continue
            c = n[:-6].replace('/', '.')
            if c.endswith('$Stub'): stubs.add(c[:-5])
            if re.search(r'\$(Stub|Proxy|Default)(\$|$)', c): continue
            classes.append(c)
    classes = sorted(set(classes))
    info = {}
    for i in range(0, len(classes), 1500):
        p = subprocess.run([JDK + '/bin/javap', '-c', '-p', '-cp', cp] + classes[i:i + 1500], capture_output=True, text=True, errors='replace')
        cur = meth = None
        for l in p.stdout.splitlines():
            m = re.match(r'(?:[\w ]*?)\b(?:class|interface|enum) ([\w.$]+)(?:<.*?>)?(?: extends ([\w.$]+))?', l)
            if m and not l.startswith(' '):
                cur = m[1]; info[cur] = (m[2], collections.defaultdict(set)); meth = None
                if ' abstract ' in ' ' + l: ABSTRACT.add(cur)
                if m[2] and m[2].endswith('$Stub'): FW.add(m[2][:-5])   # answered by framework code in the process (app-side services)
                continue
            if cur is None: continue
            m = re.match(r'  \S.*?\b([\w$<>]+)\(.*\);$', l) or (re.match(r'  (static) \{\};$', l))
            if m: meth = m[1]; info[cur][1][meth]; continue
            m = re.search(r'// (Method|InterfaceMethod) (?:([\w/$]+)\.)?([\w$<>]+):', l)
            if m and meth:
                owner = m[2].replace('/', '.') if m[2] else cur
                info[cur][1][meth].add((owner, m[3]))
    return info, stubs


def implemented():
    """interface -> method names answered by our dex classes (Stub subclasses, also through our own superclasses)"""
    dd = (glob.glob(X + '/out/host/linux-x86/bin/dexdump') + glob.glob(X + '/prebuilts/sdk/tools/linux/bin/dexdump'))[0]
    sup, meths = {}, collections.defaultdict(set)
    for dex in (T + '/broker/broker.dex', T + '/java/wegc.dex'):
        cur = None; virt = False
        for l in subprocess.run([dd, dex], capture_output=True, text=True, errors='replace').stdout.splitlines():
            m = re.match(r"\s*Class descriptor\s*: 'L(.*);'", l)
            if m: cur = m[1].replace('/', '.'); virt = False; continue
            m = re.match(r"\s*Superclass\s*: 'L(.*);'", l)
            if m and cur: sup[cur] = m[1].replace('/', '.'); continue
            if 'Virtual methods' in l: virt = True; continue
            if 'Direct methods' in l: virt = False; continue
            m = re.match(r"\s*name\s*: '(.*)'", l)
            if m and cur and virt: meths[cur].add(m[1])
    impl = collections.defaultdict(set)
    for c in sup:
        chain, s = [c], sup[c]
        while s in sup: chain.append(s); s = sup[s]
        if s.endswith('$Stub'):
            for k in chain: impl[s[:-5]] |= meths[k]
    return impl


def local_answers():
    names = set()
    for f in LOCAL_SRC:
        if os.path.exists(R + '/' + f):
            names |= set(re.findall(r'(?:getName\(\)\.(?:equals|startsWith)\(|case )"(\w+)"', open(R + '/' + f).read()))
    return names


def main():
    pub = api()
    info, stubs = javap(class_jars())
    impl = implemented()
    # public methods of a class: its own API, or for a hidden class those of its public superclass it overrides
    def public_names(c):   # of a hidden class: only as the implementation of an abstract public one (ContextImpl, ApplicationPackageManager)
        if c in pub: return pub[c]
        s = info.get(c, (None,))[0]
        return pub[s] if s in pub and s in ABSTRACT and '$' not in c else set()
    calls = collections.defaultdict(lambda: collections.defaultdict(set))   # interface -> method -> public callers
    for c, (s, ms) in info.items():
        names = public_names(c)
        if not names: continue
        for m in sorted(ms):
            if m not in names: continue
            seen, todo, depth = set(), [(c, m, 0)], {}
            while todo:
                oc, om, d = todo.pop()
                if (oc, om) in seen or d > 4: continue
                seen.add((oc, om))
                body = info.get(oc, (None, {}))[1]
                targets = set(body.get(om, ()))
                for k in body:   # the lambdas of a method (javac: lambda$NAME$N)
                    if k.startswith('lambda$' + om + '$'): targets |= body[k]
                for owner, name in sorted(targets):   # in order: the walk is limited in depth, its result must not depend on hashing
                    if owner in stubs: calls[owner][name].add(c.split('.')[-1] + '.' + m)
                    elif owner in info and name not in pub.get(owner, ()): todo.append((owner, name, d + 1))
    local = local_answers()
    by_local = {v: k for k, v in LOCAL.items()}
    rows = []
    for itf, ms in calls.items():
        if itf in HOSTED: kind, have = 'aosp', set(ms)
        elif itf in FW and itf not in impl: kind, have = 'fw', set(ms)
        elif itf in by_local: kind, have = 'app', {m for m in ms if m in local}
        elif itf in impl: kind, have = 'broker', impl[itf]
        else: kind, have = 'none', set()
        miss = sorted(m for m in ms if m not in have)
        rows.append((len(miss), itf, kind, len(ms), miss, ms))
    rows.sort(key=lambda r: (-r[0], r[1]))
    with open(OUT, 'w') as o:
        o.write('# AIDL methods the public API calls (static) and which this runtime does not answer. Made by\n'
                '# python3 -I tools/service-inventory.py AOSP_TREE ASSEMBLED_TREE JDK data/service-inventory.txt; missing services: data/service-exceptions.txt\n'
                '# Per interface: KIND (broker: probe Stub subclass; app: app-local stand-in A3; aosp: AOSP service hosted unchanged;\n'
                '# fw: framework code in the app process answers it (services an app hosts, e.g. ConnectionService); none: no service), methods called by public API, missing; per missing method up to three public callers.\n')
        for n, itf, kind, total, miss, ms in rows:
            o.write('%s %s called %d missing %d\n' % (itf, kind, total, n))
            for m in miss: o.write('  %s <- %s\n' % (m, ', '.join(sorted(ms[m])[:3])))
    print('interfaces %d, called %d, missing %d' % (len(rows), sum(r[3] for r in rows), sum(r[0] for r in rows)))
    for r in rows[:30]: print('%4d/%-4d %-6s %s' % (r[0], r[3], r[2], r[1]))


main()
