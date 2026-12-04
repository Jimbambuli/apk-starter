#!/usr/bin/python3 -I
"""Fake backend of a real xdg-desktop-portal (the frontend, private session bus of a test): what a desktop's portal
implementation (GTK, KDE) would ask the user, answered without a dialog. Name org.freedesktop.impl.portal.desktop.wegc
(portalimpl.sh writes its .portal file and portals.conf).
  FileChooser.OpenFile: the folder or file of env WEGC_IMPL_CHOOSE (file:// Uri); nothing given: cancelled
  AppChooser.ChooseApplication: wegc-opener (portalimpl.sh WEGC_IMPL_OPENED) if the last choice or a choice, else the first
  Email.ComposeEmail: taken (the call on stdout is what a mail program would get)
  ScreenCast: the PipeWire node named by env WEGC_IMPL_SCREEN (a compositor's stream) as the one source the user picked;
    WEGC_IMPL_SCREEN_DENY=1: the user said no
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
<method name="ComposeEmail"><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method></interface>
<interface name="org.freedesktop.impl.portal.ScreenCast">
<method name="CreateSession"><arg type="o" direction="in"/><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method>
<method name="SelectSources"><arg type="o" direction="in"/><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method>
<method name="Start"><arg type="o" direction="in"/><arg type="o" direction="in"/><arg type="s" direction="in"/><arg type="s" direction="in"/><arg type="a{sv}" direction="in"/><arg type="u" direction="out"/><arg type="a{sv}" direction="out"/></method>
<property name="AvailableSourceTypes" type="u" access="read"/><property name="AvailableCursorModes" type="u" access="read"/><property name="version" type="u" access="read"/></interface></node>'''
SESSION = Gio.DBusNodeInfo.new_for_xml('''<node><interface name="org.freedesktop.impl.portal.Session"><method name="Close"/><signal name="Closed"/>
<property name="version" type="u" access="read"/></interface></node>''').interfaces[0]
SESSIONS = {}
def node_id(name):   # the stream's node, as the compositor knows it
    import json, subprocess
    for o in json.loads(subprocess.run(['pw-dump'], capture_output=True, text=True).stdout or '[]'):
        if o.get('type') == 'PipeWire:Interface:Node' and ((o.get('info') or {}).get('props') or {}).get('node.name') == name: return o['id']
def session_call(c, sender, path, itf, m, p, inv):
    print('Session.Close', path, flush=True)
    c.unregister_object(SESSIONS.pop(path)); inv.return_value(None)
def screencast(c, m, a, inv):
    if m == 'CreateSession':
        SESSIONS[a[1]] = c.register_object(a[1], SESSION, session_call, lambda *x: GLib.Variant('u', 1), None)
        inv.return_value(GLib.Variant('(ua{sv})', (0, {'session_id': GLib.Variant('s', a[1])}))); return
    if m == 'SelectSources': inv.return_value(GLib.Variant('(ua{sv})', (0, {}))); return
    n = node_id(os.environ.get('WEGC_IMPL_SCREEN', ''))
    if os.environ.get('WEGC_IMPL_SCREEN_DENY') or n is None: inv.return_value(GLib.Variant('(ua{sv})', (1, {}))); return
    s = {'source_type': GLib.Variant('u', 1), 'size': GLib.Variant('(ii)', (1280, 720))}
    inv.return_value(GLib.Variant('(ua{sv})', (0, {'streams': GLib.Variant('a(ua{sv})', [(n, s)])})))
def prop(c, sender, path, itf, name):
    return GLib.Variant('u', {'AvailableSourceTypes': 3, 'AvailableCursorModes': 1, 'version': 5}[name])
N = Gio.DBusNodeInfo.new_for_xml(XML)
def call(c, sender, path, itf, m, p, inv):
    a = p.unpack()
    print(m, *[repr(x) for x in a[1:-1]], dict(sorted(a[-1].items())), flush=True)
    if m == 'UpdateChoices': inv.return_value(None); return
    if itf.endswith('ScreenCast'): screencast(c, m, a, inv); return
    if m == 'ComposeEmail': inv.return_value(GLib.Variant('(ua{sv})', (0, {}))); return   # as a mail program that took it
    if m == 'ChooseApplication':
        lc = a[-1].get('last_choice')   # the test desktop's program (portalimpl.sh), as a dialog preselects the last choice
        ch = [lc] if lc == 'wegc-opener' else [x for x in a[3] if x == 'wegc-opener'] or a[3]
        inv.return_value(GLib.Variant('(ua{sv})', (0, {'choice': GLib.Variant('s', ch[0])}) if ch else (1, {}))); return
    u = os.environ.get('WEGC_IMPL_CHOOSE', '')
    inv.return_value(GLib.Variant('(ua{sv})', (0, {'uris': GLib.Variant('as', [u])}) if u else (1, {})))
c = Gio.bus_get_sync(Gio.BusType.SESSION, None)
for i in N.interfaces: c.register_object('/org/freedesktop/portal/desktop', i, call, prop if i.name.endswith('ScreenCast') else None, None)
Gio.bus_own_name_on_connection(c, 'org.freedesktop.impl.portal.desktop.wegc', 0, None, None)
GLib.MainLoop().run()
