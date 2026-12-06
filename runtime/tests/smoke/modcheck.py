#!/usr/bin/python3 -I
"""What the broker has loaded while a simple app runs, against the list below (modules.sh, run on the app's session bus).
usage: modcheck.py OUTDIR APPLOG   (gui.sh's AHL_GUI_DRIVE); prints FAIL lines for anything not listed
A module of the broker opens nothing before it is used: no library, thread, process or D-Bus connection."""
import os, re, sys, time
from gi.repository import Gio, GLib

out = sys.argv[1]
SERVICES = {'platform_compat', 'connectivity', 'input', 'uimode', 'ahl.thread_priority', 'network_management', 'sensitive_content_protection_service', 'voiceinteraction'}   # made on demand for the app (every app asks connectivity for the proxy; every activity reports its start, resume, pause and stop to voiceinteraction (Activity.notifyVoiceInteractionManagerServiceActivityEvent); every app looks up sensitive_content_protection_service; a raised thread priority: jni/ahlprio.c; StrictMode.setVmPolicy: the uid's cleartext policy)
LIBS = {'libahl_app', 'libahl_strictjar', 'libahl_wlfocus', 'libahl_d_rt', 'libahl_gl', 'libahlprio', 'libahl_audiosys', 'libahl_hosthw'}   # our own libraries in the broker (libahlprio: preloaded;
# libahl_hosthw: the Vulkan and seat features at the start (HostHardware, as a device's permission files)
# libahl_audiosys: AudioSystem's natives, which system_server has from libandroid_runtime: AudioService's parcels need them)
NOLIBS = ('libgio', 'libpipewire', 'libav', 'libpulse', 'libahl_dbus', 'libahl_camsvc')
THREADS = {'main', 'Signal Catcher', 'HeapTaskDaemon', 'ReferenceQueueD', 'FinalizerDaemon', 'FinalizerWatchd', 'Jit thread pool', 'socket_writer_q',
           'FileObserver', 'process reaper', 'process-launche', 'zygote-cmd', 'zygote-10140', 'zygote-idle', 'broadcast'}
# what still starts with the broker and is to become a module
THREADS |= {'notifications'}
PROCS = set()   # helper processes (the app's sandbox apart)

run = open(out + '/broker.log', errors='replace').read()
vm = int(re.search(r'broker pid (\d+)', run).group(1))
time.sleep(2)
bad = []
made = set(re.findall(r'broker: service (\S+) created', run))
print('services', sorted(made))
# sensitive_content_protection_service: every ViewRootImpl looks it up (its AOSP service is made with media_projection);
# voiceinteraction: the app looks it up at its start (servicemanager.getService2 from the app's uid in this test's log)
# accessibility: every app's AccessibilityManager asks for it (addClient); from then on the broker watches the desktop's
# AT-SPI bus for an assistive technology (W13; as GTK and Qt do), over the session bus: libahl_dbus with GIO, their threads
ATSPI = 'accessibility' in made
if ATSPI:
    SERVICES.add('accessibility'); LIBS.add('libahl_dbus'); NOLIBS = tuple(l for l in NOLIBS if l not in ('libgio', 'libahl_dbus'))
    THREADS |= {'dbus', 'dbus-signals', 'gdbus', 'gmain', 'pool-spawner'}
# autofill: every app's AutofillManager adds itself as a client when its activity starts (AOSP's AutofillManagerService, which
# runs on SystemServer's threads: its main looper, UiThread, FgThread, BackgroundThread, and its own)
if 'autofill' in made:
    SERVICES.add('autofill'); THREADS |= {'system_server', 'android.ui', 'android.fg', 'android.bg', 'AutofillManager'}
# input_method: every app's InputMethodManager adds itself as a client (addClient) with its first window (AOSP's
# InputMethodManagerService and the threads it starts: android.imms, android.imms2, android.ime.as)
if 'input_method' in made:
    SERVICES.add('input_method'); THREADS |= {'android.imms', 'android.imms2', 'android.ime.as'}
bad += ['service ' + s for s in sorted(made - SERVICES)]
libs = {os.path.basename(l.split()[-1]) for l in open('/proc/%d/maps' % vm) if '.so' in l}
own = {l.split('.so')[0] for l in libs if l.startswith(('libahl', 'libprobe'))}
print('own libraries', sorted(own), 'all', len(libs))
bad += ['library ' + l for l in sorted(own - LIBS)] + ['library ' + l for l in sorted(libs) if l.startswith(NOLIBS)]
th = [open('/proc/%d/task/%s/comm' % (vm, t)).read().strip() for t in os.listdir('/proc/%d/task' % vm)]
print('threads', len(th), sorted(set(th)))
bad += ['thread ' + t for t in sorted(set(th)) if t not in THREADS and not re.match(r'(binder|rpc|Thread-)', t) ]
bad += ['thread ' + t for t in sorted(set(th)) if t.startswith('rpc-accept-') and t != 'rpc-accept-2000']
kids = {}
for p in filter(str.isdigit, os.listdir('/proc')):
    try:
        if int(re.search(r'^PPid:\s+(\d+)', open('/proc/%s/status' % p).read(), re.M).group(1)) == vm:
            kids[int(p)] = open('/proc/%s/cmdline' % p).read().replace('\0', ' ')
    except OSError: pass
print('children', [c[:60] for c in kids.values()])
bad += ['process ' + c[:80] for c in kids.values() if c.split()[0].split('/')[-1] not in PROCS and 'box.sh zygote' not in c and not c.startswith(('bwrap', '/usr/bin/bwrap')) and 'spawn' not in c.split()[0]]
for name, kind in (('session', Gio.BusType.SESSION), ('system', Gio.BusType.SYSTEM)):
    try: c = Gio.bus_get_sync(kind, None)
    except GLib.Error as e: print(name, 'bus:', e.message); continue
    call = lambda m, a, t: c.call_sync('org.freedesktop.DBus', '/org/freedesktop/DBus', 'org.freedesktop.DBus', m, a, GLib.VariantType(t), 0, 2000, None)
    n = 0
    for b in call('ListNames', None, '(as)')[0]:
        if not b.startswith(':'): continue
        try:
            if call('GetConnectionUnixProcessID', GLib.Variant('(s)', (b,)), '(u)')[0] in {vm, *kids}: n += 1
        except GLib.Error: pass
    print(name, 'bus connections', n)
    if n > (1 if ATSPI and name == 'session' else 0): bad.append('%d %s bus connection(s)' % (n, name))
socks = sorted(os.listdir(out + '/run/b/sock'))
print('sockets', socks)
bad += ['socket ' + s for s in socks if s not in ('shell.sock', '10140.sock')]
for b in bad: print('FAIL', b)
print('modules', 'FAILED' if bad else 'ok')
