"""Print the window width and the horizontal extent of the welcome page's buttons as JSON.

Usage: gui_phone_probe.py DATA_HOME
"""
import json
import sys
from pathlib import Path

import gi

gi.require_version("Gtk", "4.0")
gi.require_version("Gdk", "4.0")
gi.require_version("Graphene", "1.0")
from gi.repository import Gdk, Gio, GLib, Graphene, Gtk  # noqa: E402

from apk_starter import gui  # noqa: E402
from apk_starter.paths import Paths  # noqa: E402

data_home = Path(sys.argv[1])
paths = Paths(data_home=data_home, cache_home=data_home / "cache", prefix=data_home / "prefix")


def activate(a) -> None:
    gui.install_styles(Gdk.Display.get_default())
    win = gui.Window(a, paths, None, ["true"])
    win.present()

    def report(tries=[0]) -> bool:
        tries[0] += 1
        buttons = [*win.welcome_buttons, win.welcome_add, win.welcome_main]
        if not all(b.get_mapped() and b.get_width() for b in buttons) and tries[0] < 200:
            return True
        edges = []
        for b in buttons:
            _ok, p = b.compute_point(win, Graphene.Point())
            edges.append([p.x, p.x + b.get_width()])
        print(json.dumps({"width": win.get_width(), "buttons": edges}), flush=True)
        a.quit()
        return False
    GLib.timeout_add(50, report)


app = Gtk.Application(application_id="t.welcome", flags=Gio.ApplicationFlags.NON_UNIQUE)
app.connect("activate", activate)
app.run([])
