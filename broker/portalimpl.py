#!/usr/bin/python3 -I
"""Fake backend of a real xdg-desktop-portal (the frontend, private session bus of a test): what a desktop's portal
implementation (GTK, KDE) would ask the user, answered without a dialog. Name org.freedesktop.impl.portal.desktop.wegc
(portalimpl.sh writes its .portal file and portals.conf).
  FileChooser.OpenFile: the folder or file of env WEGC_IMPL_CHOOSE (file:// Uri); nothing given: cancelled
  AppChooser.ChooseApplication: the first of the choices
Calls go to stdout."""
import os
from gi.repository import Gio, GLib
XML = '''<node><interface name="org.freedesktop.impl.portal.FileChooser">
<method name="OpenFile"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method>
<method name="SaveFile"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method></interface>
<interface name="org.freedesktop.impl.portal.AppChooser">
<method name="ChooseApplication"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="as" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method>
<method name="UpdateChoices"><arg type="o" direction="in"/><arg type="as" direction="in"/></method></interface></node>'''
N = Gio.DBusNodeInfo.new_for_xml(XML)
def call(c, sender, path, itf, m, p, inv):
    a = p.unpack()
    print(m, *[repr(x) for x in a[1:-1]], dict(sorted(a[-1].items())), flush=True)
    if m == 'UpdateChoices': inv.return_value(None); return
    if m == 'ChooseApplication':
        inv.return_value(GLib.Variant('(ua{sv})', (0, {'choice': GLib.Variant('s', a[3][0])}) if a[3] else (1, {}))); return
    u = os.environ.get('WEGC_IMPL_CHOOSE', '')
    inv.return_value(GLib.Variant('(ua{sv})', (0, {'uris': GLib.Variant('as', [u])}) if u else (1, {})))
c = Gio.bus_get_sync(Gio.BusType.SESSION, None)
for i in N.interfaces: c.register_object('/org/freedesktop/portal/desktop', i, call, None, None)
Gio.bus_own_name_on_connection(c, 'org.freedesktop.impl.portal.desktop.wegc', 0, None, None)
GLib.MainLoop().run()
