# portalhung.py: (flatpak/devcase.sh, case audio) org.freedesktop.portal.Desktop on the session bus with the Realtime
# portal's interface, which never answers: GDBus hands the calls to the main context, whose loop never runs (as a hung
# xdg-desktop-portal: its main thread blocked, every call times out on the caller's side). Prints "owned" once it has the name.
import time
from gi.repository import Gio, GLib

XML = """<node><interface name="org.freedesktop.portal.Realtime">
<method name="MakeThreadRealtimeWithPID"><arg type="t"/><arg type="t"/><arg type="u"/></method>
<method name="MakeThreadHighPriorityWithPID"><arg type="t"/><arg type="t"/><arg type="i"/></method>
<property name="MaxRealtimePriority" type="i" access="read"/><property name="MinNiceLevel" type="i" access="read"/>
<property name="RTTimeUSecMax" type="x" access="read"/></interface></node>"""
bus = Gio.bus_get_sync(Gio.BusType.SESSION, None)
bus.register_object("/org/freedesktop/portal/desktop", Gio.DBusNodeInfo.new_for_xml(XML).interfaces[0],
                    lambda *a: None, lambda *a: None, None)
bus.call_sync("org.freedesktop.DBus", "/org/freedesktop/DBus", "org.freedesktop.DBus", "RequestName",
              GLib.Variant("(su)", ("org.freedesktop.portal.Desktop", 4)), None, 0, -1, None)
print("owned", flush=True)
while True:
    time.sleep(3600)
