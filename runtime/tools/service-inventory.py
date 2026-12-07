# service-inventory.py AOSP TREE JDK OUT: which AIDL methods the public API of the framework calls (statically: the bytecode of
# the public methods and of the hidden code they reach), against what this runtime answers: the broker's and the app side's
# Stub subclasses (TREE/broker/broker.dex, TREE/java/ahl.dex), AOSP services it hosts unchanged, the app-local stand-ins
# (java/src/ahl/A3.java). Only the difference is what apps can meet. Nothing is called. Writes OUT (data/service-inventory.txt).
# With TSV, also every method found, answered or not, and every service of SystemServiceRegistry (see write_tsv).
import collections, glob, os, re, subprocess, sys, zipfile

X, T, JDK, OUT = sys.argv[1:5]
TSV = sys.argv[5] if len(sys.argv) > 5 else None
R = os.path.dirname(os.path.dirname(os.path.abspath(__file__)))
# AOSP code the broker hosts unchanged (ahl.Midi, ahl.Nsd, AhlLocation, ahl.AppWidgets, LightsService): every method answered
HOSTED = {'android.media.midi.IMidiManager': 'midi', 'com.android.internal.appwidget.IAppWidgetService': 'appwidget', 'android.net.connectivity.android.net.nsd.INsdManager': 'servicediscovery',
          'android.net.connectivity.android.net.nsd.INsdServiceConnector': 'servicediscovery',   # jarjar names of the module
          'android.location.ILocationManager': 'location',
          'android.hardware.lights.ILightsManager': 'lights',   # SystemLightsManager fetches it in its constructor (LightsService on the light HAL)
          'android.companion.virtual.IVirtualDevice': 'virtualdevice',   # a device of VirtualDeviceManagerService (VirtualDeviceImpl)
          'android.companion.ICompanionDeviceService': 'companiondevice',   # apps' CompanionDeviceServices, bound by CompanionDeviceManagerService
          # Stubs in the services.jar code of hosted AOSP services: MediaProjectionManagerService's projections (ahl.ScreenCapture),
          # MediaRouterService's MediaRoute2ProviderServiceProxy callbacks
          'android.media.projection.IMediaProjection': 'media_projection',
          'android.media.IMediaRoute2ProviderServiceCallback': 'media_router',
          'android.media.IMediaRouterService': 'media_router'}   # MediaRouter fetches it itself (Context.MEDIA_ROUTER_SERVICE)
# AOSP's Telecom app in the system process (ahl.TelecomLoader): its service and the adapters it gives the apps' services
HOSTED.update({'com.android.internal.telecom.' + i: 'telecom' for i in ('ITelecomService', 'ICallControl', 'ICallDiagnosticServiceAdapter',
               'ICallRedirectionAdapter', 'ICallScreeningAdapter', 'IConnectionServiceAdapter', 'IInCallAdapter', 'IPhoneAccountSuggestionCallback',
               'ILocalVoicemailServiceAdapter', 'IStreamingCallAdapter', 'IVideoCallback')})
# AOSP's InputMethodManagerService (ahl.InputMethods; the app processes' "input_method" forwards to it, ahl.WlIme): its
# service and the interfaces it gives the clients and the input methods
HOSTED.update({'com.android.internal.view.IInputMethodManager': 'input_method', 'com.android.internal.inputmethod.IImeTracker': 'input_method',
               'com.android.internal.inputmethod.IInputMethodPrivilegedOperations': 'input_method'})
# app process stand-ins (A3.StandIn): service name -> interface; their answers come from the sources below
LOCAL = {'window': 'android.view.IWindowManager', 'display': 'android.hardware.display.IDisplayManager',
         'input': 'android.hardware.input.IInputManager',
         'clipboard': 'android.content.IClipboard', 'session': 'android.view.IWindowSession'}
LOCAL_SRC = ['java/src/ahl/A3.java', 'java/src/ahl/WindowLayer.java', 'java/src/ahl/Apps.java', 'java/src/ahl/WlClipboard.java', 'java/src/ahl/VirtualDisplays.java',
             'java/src/ahl/BrokerInput.java']


def broker_services():
    """service name -> 'aosp' (a service class of services.jar, com.android.server.*, hosted unchanged) or 'broker', from Broker.java"""
    names = {}
    lines = open(R + '/broker/src/ahl/Broker.java').read().split('\n')
    for i, l in enumerate(lines):
        m = re.search(r'(?:SERVICES|LAZY)\.put\("([\w.]+)"', l)
        if not m: continue
        j = i   # a put whose lambda block goes on (the line ends with "{"): its lines up to the closing "}));"
        while re.sub(r'\s*//.*', '', lines[j]).rstrip().endswith('{') or (j > i and not lines[j].lstrip().startswith('}')): j += 1
        names[m[1]] = 'aosp' if 'com.android.server.' in '\n'.join(lines[i:j + 1]) else names.get(m[1], 'broker')
    return names


def registry(stubs):
    """service name -> set of AIDL interfaces its manager is made from (Stub.asInterface in the registerService block), for
    SystemServiceRegistry and the registrations of the mainline modules; and the same for the binder services framework code
    fetches from ServiceManager itself"""
    consts = {}
    for l in open(X + '/frameworks/base/core/java/android/content/Context.java', errors='replace'):
        m = re.match(r'\s*public static final String (\w+) = "([^"]+)";', l)
        if m: consts[m[1]] = m[2]
    by_simple = collections.defaultdict(set)
    for c in stubs: by_simple[c.split('.')[-1].split('$')[-1]].add(c)
    files = subprocess.run(['grep', '-rlE', '--include=*.java', r'register(ContextAware|Static|)Service\(',
                            X + '/frameworks/base/core/java/android/app/SystemServiceRegistry.java', X + '/packages/modules'],
                           capture_output=True, text=True).stdout.split()
    reg, fetched = collections.defaultdict(set), collections.defaultdict(set)
    for f in files:
        if '/tests/' in f or '/test/' in f: continue
        src = open(f, errors='replace').read()
        parts = re.split(r'\bregister(?:ContextAware|Static|)Service\(', src)[1:]
        for b in parts:
            m = re.match(r'\s*(?:Context\.(\w+)|"([^"]+)")', b)
            if not m: continue
            name = consts.get(m[1]) if m[1] else m[2]
            if not name: continue
            reg[name]
            for i in re.findall(r'\b(I\w+)\.Stub\.asInterface', b): reg[name] |= by_simple.get(i, set())
    # managers that fetch their binder themselves: ServiceManager.getService(NAME) and IFoo.Stub.asInterface close after it
    files = subprocess.run(['grep', '-rlE', '--include=*.java', r'ServiceManager\.(get|check|waitFor)', X + '/frameworks/base/core/java',
                            X + '/frameworks/base/media/java', X + '/frameworks/base/location/java', X + '/frameworks/base/telephony/java',
                            X + '/frameworks/base/telecomm/java', X + '/frameworks/base/graphics/java', X + '/frameworks/base/keystore/java'],
                           capture_output=True, text=True).stdout.split()
    for f in files:
        src = open(f, errors='replace').read()
        for m in re.finditer(r'ServiceManager\.(?:get|check|waitFor)\w*\(\s*(?:Context\.(\w+)|"([\w.]+)")\s*\)(.{0,200}?)\b(I\w+)\.Stub\.asInterface',
                             src, re.S):
            name = consts.get(m[1]) if m[1] else m[2]
            if name: fetched[name] |= by_simple.get(m[4], set())
    return reg, fetched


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


ABSTRACT, FW, IFACE = set(), set(), set()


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
                if re.search(r'\binterface ', l): IFACE.add(cur)
                if m[2] and m[2].endswith('$Stub'): FW.add(m[2][:-5])   # answered by framework code in the process (app-side services)
                continue
            if cur is None: continue
            m = re.match(r'  \S.*?\b([\w$<>]+)\(.*\)(?: throws [\w.$, ]+)?;$', l) or (re.match(r'  (static) \{\};$', l))
            if m:
                meth = m[1]; info[cur][1][meth]
                r = re.match(r'  .*?([\w.$]+) ' + re.escape(meth) + r'\(', l)
                if r: RET[(cur, meth)] = r[1]
                continue
            m = re.search(r'// (Method|InterfaceMethod) (?:([\w/$]+)\.)?([\w$<>]+):', l)
            if m and meth:
                owner = m[2].replace('/', '.') if m[2] else cur
                info[cur][1][meth].add((owner, m[3]))
    return info, stubs


def implemented():
    """interface -> method names answered by our dex classes (Stub subclasses, also through our own superclasses)"""
    dd = (glob.glob(X + '/out/host/linux-x86/bin/dexdump') + glob.glob(X + '/prebuilts/sdk/tools/linux/bin/dexdump'))[0]
    sup, meths = {}, collections.defaultdict(set)
    ops = collections.defaultdict(set)   # (class, method) -> opcodes of its body
    for dex in (T + '/broker/broker.dex', T + '/java/ahl.dex'):
        cur = None; virt = False; meth = None
        for l in subprocess.run([dd, '-d', dex], capture_output=True, text=True, errors='replace').stdout.splitlines():
            m = re.match(r"\s*Class descriptor\s*: 'L(.*);'", l)
            if m: cur = m[1].replace('/', '.'); virt = False; meth = None; continue
            m = re.match(r"\s*Superclass\s*: 'L(.*);'", l)
            if m and cur: sup[cur] = m[1].replace('/', '.'); continue
            if 'Virtual methods' in l: virt = True; continue
            if 'Direct methods' in l: virt = False; meth = None; continue
            m = re.match(r"\s*name\s*: '(.*)'", l)
            if m and cur and virt: meth = m[1]; meths[cur].add(meth); continue
            m = re.match(r'[0-9a-f]+: [0-9a-f ]+\|[0-9a-f]+: ([\w/-]+)', l)
            if m and cur and virt and meth: ops[(cur, meth)].add(m[1])
    impl, trivial = collections.defaultdict(set), collections.defaultdict(set)
    for c in sup:
        chain, s = [c], sup[c]
        while s in sup: chain.append(s); s = sup[s]
        if s.endswith('$Stub'):
            for k in chain: impl[s[:-5]] |= meths[k]
            for n in set().union(*(meths[k] for k in chain)):   # the most derived body: only constants returned, nothing done
                body = next(ops[(k, n)] for k in chain if n in meths[k])
                if body and all(o.startswith(('const', 'return', 'nop')) for o in body): trivial[s[:-5]].add(n)
    return impl, trivial


RET = {}   # (class, method) -> return type (javap)


def local_subs():
    """AIDL sub-interfaces of the app-local stand-ins: A3.StandIn answers a method returning one with a stand-in of it named
    'service/method', whose methods StandInDefaults names that way"""
    return {RET[(itf, m)]: n + '/' + m for n, itf in LOCAL.items() for (c, m) in list(RET) if c == itf
            and RET[(c, m)] in IFACE and RET[(c, m)] != itf}


def local_defaults():
    """stand-in methods answered with the Java default on purpose (StandInDefaults.OK: 'service.method')"""
    f = R + '/java/src/ahl/StandInDefaults.java'
    return set(re.findall(r'"([\w/]+\.\w+)"', open(f).read())) if os.path.exists(f) else set()


def local_answers():
    """(names, prefixes) the stand-ins answer: getName().equals("x") / case "x", getName().startsWith("x"), BrokerInput.FORWARD"""
    names, prefixes = set(), set()
    for f in LOCAL_SRC:
        if os.path.exists(R + '/' + f):
            src = open(R + '/' + f).read()
            names |= set(re.findall(r'(?:getName\(\)\.equals\(|case )"(\w+)"', src))
            prefixes |= set(re.findall(r'getName\(\)\.startsWith\("(\w+)"', src))
            for f in re.findall(r'FORWARD = java\.util\.Set\.of\(([^)]*)\)', re.sub(r'//[^\n]*', '', src)): names |= set(re.findall(r'"(\w+)"', f))   # forwarded to the broker (comments in the list left out)
    return names, prefixes


def answered_locally(m, local):
    return m in local[0] or m.startswith(tuple(local[1]))


def main():
    pub = api()
    info, stubs = javap(class_jars())
    impl, trivial = implemented()
    hosted = broker_services()
    reg, fetched = registry(stubs)
    for n, k in hosted.items():   # AOSP services of services.jar the broker hosts unchanged answer every method
        if k == 'aosp':
            for i in reg.get(n, set()) | fetched.get(n, set()): HOSTED.setdefault(i, n)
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
    subs = local_subs()
    by_local = {v: k for k, v in LOCAL.items()}
    by_local.update({i: n for i, n in subs.items() if i not in by_local})
    for i, n in subs.items(): local[0].add(n.split('/')[1])   # the getter: answered with the sub stand-in
    rows = []
    for itf, ms in calls.items():
        if itf in HOSTED: kind, have = 'aosp', set(ms)
        elif itf in FW and itf not in impl: kind, have = 'fw', set(ms)
        elif itf in by_local: kind, have = 'app', {m for m in ms if answered_locally(m, local)}
        elif itf in impl: kind, have = 'broker', impl[itf]
        else: kind, have = 'none', set()
        miss = sorted(m for m in ms if m not in have)
        rows.append((len(miss), itf, kind, len(ms), miss, ms, have))
    rows.sort(key=lambda r: (-r[0], r[1]))
    with open(OUT, 'w') as o:
        o.write('# AIDL methods the public API calls (static) and which this runtime does not answer. Made by\n'
                '# python3 -I tools/service-inventory.py AOSP_TREE ASSEMBLED_TREE JDK data/service-inventory.txt; missing services: data/service-exceptions.txt\n'
                '# Per interface: KIND (broker: Stub subclass in package ahl; app: app-local stand-in A3; aosp: AOSP service hosted unchanged;\n'
                '# fw: framework code in the app process answers it (services an app hosts, e.g. ConnectionService); none: no service), methods called by public API, missing; per missing method up to three public callers.\n')
        for n, itf, kind, total, miss, ms, _ in rows:
            o.write('%s %s called %d missing %d\n' % (itf, kind, total, n))
            for m in miss: o.write('  %s <- %s\n' % (m, ', '.join(sorted(ms[m])[:3])))
    print('interfaces %d, called %d, missing %d' % (len(rows), sum(r[3] for r in rows), sum(r[0] for r in rows)))
    for r in rows[:30]: print('%4d/%-4d %-6s %s' % (r[0], r[3], r[2], r[1]))
    if TSV: write_tsv(rows, info, stubs, impl, trivial, hosted, reg, fetched, by_local)


def write_tsv(rows, info, stubs, impl, trivial, hosted, reg, fetched, by_local):
    """One row per method of every AIDL interface of the framework (also those no public API reaches) and per registered service:
    service, interface, kind, method, status, reached, public callers. status: answered | default (an answer on purpose:
    StandInDefaults, or a broker body that only returns a constant) | missing; reached: the public API calls it (statically).
    Service rows (method '*'): hosted (the broker's service map) or not, registered (SystemServiceRegistry or a module) or not."""
    defaults, local = local_defaults(), local_answers()
    subs = local_subs()
    for i, n in subs.items(): local[0].add(n.split('/')[1])
    svc_of = collections.defaultdict(set)
    for n, itfs in list(reg.items()) + list(fetched.items()):
        for i in itfs: svc_of[i].add(n)
    for n, k in hosted.items():
        if n in LOCAL: svc_of[LOCAL[n]].add(n)
    seen = {r[1]: r for r in rows}
    with open(TSV, 'w') as o:
        o.write('service\tinterface\tkind\tmethod\tstatus\treached\tcallers\n')
        for n in sorted(set(reg) | set(fetched) | set(hosted) | set(LOCAL)):
            st = 'hosted-' + hosted[n] if n in hosted else ('app-local' if n in LOCAL else 'not-hosted')
            itfs = ','.join(sorted(reg.get(n, set()) | fetched.get(n, set()))) or '-'
            o.write('%s\t%s\t-\t*\t%s\t%s\t-\n' % (n, itfs, st, 'registered' if n in reg else 'not-registered'))
        for itf in sorted(i for i in stubs if i in IFACE):
            ms = sorted(k for k in info.get(itf, (None, {}))[1] if not k.startswith(('<', 'lambda$')) and k != 'asBinder')
            r = seen.get(itf)
            kind = r[2] if r else ('aosp' if itf in HOSTED else 'fw' if itf in FW and itf not in impl else 'app' if itf in by_local
                                   else 'broker' if itf in impl else 'none')
            svc = ','.join(sorted(svc_of.get(itf, ()))) or '-'
            lname = by_local.get(itf)
            have = set(ms) if kind in ('aosp', 'fw') else impl.get(itf, set()) if kind == 'broker' else \
                {m for m in ms if answered_locally(m, local)} if kind == 'app' else set()
            for m in ms:
                called = r[5].get(m) if r and m in r[5] else None
                if lname and (lname + '.' + m) in defaults: st = 'default'
                elif kind == 'broker' and m in trivial.get(itf, ()): st = 'default'
                elif m in have: st = 'answered'
                else: st = 'missing'
                o.write('%s\t%s\t%s\t%s\t%s\t%s\t%s\n' % (svc, itf, kind, m, st, 'yes' if called else 'no',
                                                        ', '.join(sorted(called)[:3]) if called else '-'))


main()
