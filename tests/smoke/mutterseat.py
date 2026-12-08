# mutterseat.py: the desktop's seat in a Mutter test session (window.sh, AHL_TEST_COMPOSITOR=mutter): a remote desktop
# session of Mutter (org.gnome.Mutter.RemoteDesktop on the session bus) gives the seat a keyboard and a pointer and moves
# them, as KWin's fake input does in its session. It lives as long as its standard input (the session ends with its bus
# connection). Lines on stdin: "move DX DY" (relative; "move -9999 -9999" first: the top left corner), "btn CODE 1|0",
# "key CODE 1|0" (evdev codes), "sleep MS". Prints "ready" on stdout once the session runs.
import sys, time
from gi.repository import Gio, GLib

bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
def call(path, iface, method, args=None, reply=None):
    return bus.call_sync("org.gnome.Mutter.RemoteDesktop", path, iface, method, args, reply, Gio.DBusCallFlags.NONE, 5000, None)
path = call("/org/gnome/Mutter/RemoteDesktop", "org.gnome.Mutter.RemoteDesktop", "CreateSession", None, GLib.VariantType("(o)")).unpack()[0]
S = "org.gnome.Mutter.RemoteDesktop.Session"
call(path, S, "Start")
# Mutter makes the session's virtual keyboard with its first key: Shift, which no window takes as input, gives the seat
# its keyboard now (the focused window gets wl_keyboard.enter)
for down in (True, False): call(path, S, "NotifyKeyboardKeycode", GLib.Variant("(ub)", (42, down)))
print("ready", flush=True)
for line in sys.stdin:
    w = line.split()
    if not w: continue
    if w[0] == "move": call(path, S, "NotifyPointerMotionRelative", GLib.Variant("(dd)", (float(w[1]), float(w[2]))))
    elif w[0] == "btn": call(path, S, "NotifyPointerButton", GLib.Variant("(ib)", (int(w[1]), w[2] == "1")))
    elif w[0] == "key": call(path, S, "NotifyKeyboardKeycode", GLib.Variant("(ub)", (int(w[1]), w[2] == "1")))
    elif w[0] == "sleep": time.sleep(int(w[1]) / 1000)
    print("done " + line.strip(), flush=True)
call(path, S, "Stop")
