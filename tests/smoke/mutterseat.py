# mutterseat.py: the desktop's seat in a Mutter test session (window.sh, e2e.sh, AHL_TEST_COMPOSITOR=mutter): a remote desktop
# session of Mutter (org.gnome.Mutter.RemoteDesktop on the session bus) gives the seat a keyboard and a pointer and moves
# them, as KWin's fake input does in its session. With a PipeWire of the session (env AHL_SEAT_SCREEN=1) a screen cast of
# the monitor joins it (org.gnome.Mutter.ScreenCast): the pointer goes to points of the monitor, and a frame of the cast is
# a screenshot. Mutter has no Wayland protocol for either (no ext-image-copy-capture, no virtual pointer); the portals'
# screenshot is GNOME Shell's (org.gnome.Shell.Screenshot), not Mutter's. It lives as long as its standard input (the
# session ends with its bus connection). Lines on stdin: "move DX DY" (relative; "move -9999 -9999" first: the top left
# corner), "abs X Y" (a point of the monitor, with the cast), "btn CODE 1|0", "axis N" (the wheel, N detents down),
# "key CODE 1|0" (evdev codes), "sleep MS",
# "shot FILE" (a PNG of the monitor, with the cast). Prints "ready" on stdout once the session runs, "done LINE" after each.
import os, subprocess, sys, time
from gi.repository import Gio, GLib

bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
def call(path, iface, method, args=None, reply=None):
    return bus.call_sync("org.gnome.Mutter.RemoteDesktop", path, iface, method, args, reply, Gio.DBusCallFlags.NONE, 5000, None)
path = call("/org/gnome/Mutter/RemoteDesktop", "org.gnome.Mutter.RemoteDesktop", "CreateSession", None, GLib.VariantType("(o)")).unpack()[0]
S = "org.gnome.Mutter.RemoteDesktop.Session"
stream, node = None, None
if os.environ.get("AHL_SEAT_SCREEN") == "1":   # the monitor's screen cast in the same session (its pointer: absolute)
    sid = bus.call_sync("org.gnome.Mutter.RemoteDesktop", path, "org.freedesktop.DBus.Properties", "Get",
                        GLib.Variant("(ss)", (S, "SessionId")), GLib.VariantType("(v)"), Gio.DBusCallFlags.NONE, 5000, None).unpack()[0]
    def cast(p, iface, method, args, reply):
        return bus.call_sync("org.gnome.Mutter.ScreenCast", p, "org.gnome.Mutter.ScreenCast" + iface, method, args, reply, Gio.DBusCallFlags.NONE, 5000, None)
    cpath = cast("/org/gnome/Mutter/ScreenCast", "", "CreateSession", GLib.Variant("(a{sv})", ({"remote-desktop-session-id": GLib.Variant("s", sid)},)),
                 GLib.VariantType("(o)")).unpack()[0]
    # "": the primary monitor; the cursor not in the frames
    stream = cast(cpath, ".Session", "RecordMonitor", GLib.Variant("(sa{sv})", ("", {"cursor-mode": GLib.Variant("u", 0)})),
                  GLib.VariantType("(o)")).unpack()[0]
    got = []
    bus.signal_subscribe("org.gnome.Mutter.ScreenCast", "org.gnome.Mutter.ScreenCast.Stream", "PipeWireStreamAdded", stream, None,
                         Gio.DBusSignalFlags.NONE, lambda c, snd, p, i, sig, args: got.append(args.unpack()[0]))
call(path, S, "Start")
if stream is not None:
    ctx, end = GLib.MainContext.default(), time.monotonic() + 10
    while not got and time.monotonic() < end: ctx.iteration(False) or time.sleep(0.01)
    node = got[0] if got else None
    if node is None: print("no PipeWire stream of the screen cast", flush=True)
# Mutter makes the session's virtual keyboard with its first key: Shift, which no window takes as input, gives the seat
# its keyboard now (the focused window gets wl_keyboard.enter)
for down in (True, False): call(path, S, "NotifyKeyboardKeycode", GLib.Variant("(ub)", (42, down)))
# the same for its virtual pointer (window.sh t5: the first click after the start went to no window): the top left corner
if node is not None: call(path, S, "NotifyPointerMotionAbsolute", GLib.Variant("(sdd)", (stream, 0.0, 0.0)))
print("ready", flush=True)
for line in sys.stdin:
    w = line.split()
    if not w: continue
    if w[0] == "move": call(path, S, "NotifyPointerMotionRelative", GLib.Variant("(dd)", (float(w[1]), float(w[2]))))
    elif w[0] == "abs" and node is not None:
        call(path, S, "NotifyPointerMotionAbsolute", GLib.Variant("(sdd)", (stream, float(w[1]), float(w[2]))))
    elif w[0] == "shot" and node is not None:   # one frame of the cast
        subprocess.run(["timeout", "20", "gst-launch-1.0", "-q", "pipewiresrc", "path=%d" % node, "num-buffers=1", "!", "videoconvert",
                        "!", "pngenc", "!", "filesink", "location=" + w[1]], stdin=subprocess.DEVNULL, stdout=subprocess.DEVNULL)
    elif w[0] == "axis": call(path, S, "NotifyPointerAxisDiscrete", GLib.Variant("(ui)", (0, int(w[1]))))   # the wheel: N detents down
    elif w[0] == "btn": call(path, S, "NotifyPointerButton", GLib.Variant("(ib)", (int(w[1]), w[2] == "1")))
    elif w[0] == "key": call(path, S, "NotifyKeyboardKeycode", GLib.Variant("(ub)", (int(w[1]), w[2] == "1")))
    elif w[0] == "sleep": time.sleep(int(w[1]) / 1000)
    print("done " + line.strip(), flush=True)
call(path, S, "Stop")
