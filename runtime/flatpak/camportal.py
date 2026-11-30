#!/usr/bin/python3 -I
"""Fake camera portal (xdg-desktop-portal) for camera.sh on the session bus: IsCameraPresent; OpenPipeWireRemote (a connection to the
test's PipeWire) only after AccessCamera was answered. Calls go to stdout. usage: camportal.py PIPEWIRE_SOCKET ANSWER (0 allowed, 1 refused)"""
import socket, sys
from gi.repository import Gio, GLib
XML = '''<node><interface name="org.freedesktop.portal.Camera"><property name="IsCameraPresent" type="b" access="read"/><property name="version" type="u" access="read"/>
<method name="AccessCamera"><arg type="a{sv}" direction="in"/><arg type="o" direction="out"/></method>
<method name="OpenPipeWireRemote"><arg type="a{sv}" direction="in"/><arg type="h" direction="out"/></method></interface></node>'''
ANSWER = int(sys.argv[2])
st = {'asked': False, 'n': 0}
def call(c, sender, path, itf, m, p, inv):
    print(m, 'allowed' if st['asked'] and ANSWER == 0 else 'not allowed', flush=True)
    if m == 'OpenPipeWireRemote':
        if not st['asked'] or ANSWER: return inv.return_dbus_error('org.freedesktop.portal.Error.NotAllowed', 'PipeWire access is not allowed')
        s = socket.socket(socket.AF_UNIX); s.connect(sys.argv[1])
        l = Gio.UnixFDList.new_from_array([s.detach()])
        return inv.return_value_with_unix_fd_list(GLib.Variant('(h)', (0,)), l)
    st['n'] += 1
    req = '/org/freedesktop/portal/desktop/request/%s/%s' % (sender[1:].replace('.', '_'), p.unpack()[0].get('handle_token', 't%d' % st['n']))
    inv.return_value(GLib.Variant('(o)', (req,)))
    def answer():   # the user reads the question first
        st['asked'] = True
        c.emit_signal(sender, req, 'org.freedesktop.portal.Request', 'Response', GLib.Variant('(ua{sv})', (ANSWER, {})))
    GLib.timeout_add(1000, answer)
def get(c, sender, path, itf, prop): return GLib.Variant('b', True) if prop == 'IsCameraPresent' else GLib.Variant('u', 1)
c = Gio.bus_get_sync(Gio.BusType.SESSION, None)
c.register_object('/org/freedesktop/portal/desktop', Gio.DBusNodeInfo.new_for_xml(XML).interfaces[0], call, get, None)
Gio.bus_own_name_on_connection(c, 'org.freedesktop.portal.Desktop', 0, None, None)
GLib.MainLoop().run()
