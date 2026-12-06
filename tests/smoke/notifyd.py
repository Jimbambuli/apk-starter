#!/usr/bin/python3 -I
"""Test notification service on a private session bus (gui.sh): org.freedesktop.Notifications that logs every Notify /
CloseNotification as one line to LOG ("NOTIFY id app|summary|body|icon|actions|hints"), plus io.github.jimbambuli.ahl.TestNotify.Click(id)
which emits ActionInvoked(id, "default") as a click on the desktop would (appdrive.py notify-click).
usage: notifyd.py LOG"""
import sys
from gi.repository import Gio, GLib

XML = """<node>
 <interface name="org.freedesktop.Notifications">
  <method name="Notify"><arg type="s" direction="in"/><arg type="u" direction="in"/><arg type="s" direction="in"/>
   <arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="as" direction="in"/><arg type="a{sv}" direction="in"/>
   <arg type="i" direction="in"/><arg type="u" direction="out"/></method>
  <method name="CloseNotification"><arg type="u" direction="in"/></method>
  <method name="GetCapabilities"><arg type="as" direction="out"/></method>
  <method name="GetServerInformation"><arg type="s" direction="out"/><arg type="s" direction="out"/><arg type="s" direction="out"/><arg type="s" direction="out"/></method>
  <signal name="ActionInvoked"><arg type="u"/><arg type="s"/></signal>
  <signal name="NotificationClosed"><arg type="u"/><arg type="u"/></signal>
 </interface>
 <interface name="io.github.jimbambuli.ahl.TestNotify"><method name="Click"><arg type="u" direction="in"/></method></interface>
</node>"""
LOG = open(sys.argv[1], "a", buffering=1)
state = {"next": 1}

def call(conn, sender, path, iface, method, args, inv):
    if method == "Notify":
        app, rep, icon, summary, body, actions, hints, _ = args.unpack()
        nid = rep or state["next"]; state["next"] = max(state["next"], nid + 1)
        LOG.write("NOTIFY %d %s|%s|%s|%s|%s|%s\n" % (nid, app, summary, body, icon, ",".join(actions), ",".join(sorted(hints))))
        inv.return_value(GLib.Variant("(u)", (nid,)))
    elif method == "CloseNotification":
        nid = args.unpack()[0]; LOG.write("CLOSE %d\n" % nid)
        conn.emit_signal(None, "/org/freedesktop/Notifications", "org.freedesktop.Notifications", "NotificationClosed", GLib.Variant("(uu)", (nid, 3)))
        inv.return_value(None)
    elif method == "GetCapabilities": inv.return_value(GLib.Variant("(as)", (["actions", "body", "icon-static"],)))
    elif method == "GetServerInformation": inv.return_value(GLib.Variant("(ssss)", ("ahl-test", "ahl", "1", "1.2")))
    elif method == "Click":
        nid = args.unpack()[0]; LOG.write("CLICK %d\n" % nid)
        conn.emit_signal(None, "/org/freedesktop/Notifications", "org.freedesktop.Notifications", "ActionInvoked", GLib.Variant("(us)", (nid, "default")))
        inv.return_value(None)

def acquired(conn, name):
    for i in Gio.DBusNodeInfo.new_for_xml(XML).interfaces:
        conn.register_object("/org/freedesktop/Notifications", i, call, None, None)

Gio.bus_own_name(Gio.BusType.SESSION, "org.freedesktop.Notifications", Gio.BusNameOwnerFlags.NONE, acquired, None, None)
GLib.MainLoop().run()
