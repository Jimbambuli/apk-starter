#!/usr/bin/python3 -I
"""Fake backend of a real xdg-desktop-portal (the frontend, private session bus of a test): what a desktop's portal
implementation (GTK, KDE) would ask the user, answered without a dialog. Name org.freedesktop.impl.portal.desktop.wegc
(portalimpl.sh writes its .portal file and portals.conf).
  FileChooser.OpenFile: the folder or file of env WEGC_IMPL_CHOOSE (file:// Uri); nothing given: cancelled
  AppChooser.ChooseApplication: wegc-opener (portalimpl.sh WEGC_IMPL_OPENED) if the last choice or a choice, else the first
  Email.ComposeEmail: taken (the call on stdout is what a mail program would get)
Calls go to stdout."""
import os
from gi.repository import Gio, GLib
XML = '''<node><interface name="org.freedesktop.impl.portal.FileChooser">
<method name="OpenFile"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method>
<method name="SaveFile"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method></interface>
<interface name="org.freedesktop.impl.portal.AppChooser">
<method name="ChooseApplication"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="as" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method>
<method name="UpdateChoices"><arg type="o" direction="in"/><arg type="as" direction="in"/></method></interface>
<interface name="org.freedesktop.impl.portal.Email">
<method name="ComposeEmail"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method></interface></node>'''
N = Gio.DBusNodeInfo.new_for_xml(XML)
def call(c, sender, path, itf, m, p, inv):
    a = p.unpack()
    print(m, *[repr(x) for x in a[1:-1]], dict(sorted(a[-1].items())), flush=True)
    if m == 'UpdateChoices': inv.return_value(None); return
    if m == 'ComposeEmail': inv.return_value(GLib.Variant('(ua{sv})', (0, {}))); return   # as a mail program that took it
    if m == 'ChooseApplication':
        lc = a[-1].get('last_choice')   # the test desktop's program (portalimpl.sh), as a dialog preselects the last choice
        ch = [lc] if lc == 'wegc-opener' else [x for x in a[3] if x == 'wegc-opener'] or a[3]
        inv.return_value(GLib.Variant('(ua{sv})', (0, {'choice': GLib.Variant('s', ch[0])}) if ch else (1, {}))); return
    u = os.environ.get('WEGC_IMPL_CHOOSE', '')
    inv.return_value(GLib.Variant('(ua{sv})', (0, {'uris': GLib.Variant('as', [u])}) if u else (1, {})))
c = Gio.bus_get_sync(Gio.BusType.SESSION, None)
for i in N.interfaces: c.register_object('/org/freedesktop/portal/desktop', i, call, None, None)
Gio.bus_own_name_on_connection(c, 'org.freedesktop.impl.portal.desktop.wegc', 0, None, None)
GLib.MainLoop().run()
