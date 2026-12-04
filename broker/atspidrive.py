#!/usr/bin/env python3
"""The assistive technology of win.sh part atspi (W13 b), through libatspi as Orca uses it: listens for focus events
(which turns accessibility on), finds the app "Window test" on the AT-SPI desktop, its frames, a node by its name
("dialog"), its actions and does "click". Prints key=value lines."""
import time

import gi
gi.require_version("Atspi", "2.0")
from gi.repository import Atspi


def walk(a, depth=0):
    if a is None or depth > 14:
        return
    yield a
    for i in range(a.get_child_count()):
        yield from walk(a.get_child_at_index(i), depth + 1)


def main():
    Atspi.init()
    listener = Atspi.EventListener.new(lambda e: None)
    listener.register("object:state-changed:focused")
    desk = Atspi.get_desktop(0)
    app = None
    for _ in range(150):
        for i in range(desk.get_child_count()):
            c = desk.get_child_at_index(i)
            if c is not None and c.get_name() == "Window test":
                app = c
        if app:
            break
        time.sleep(0.1)
    print("app=%s" % (app.get_name() if app else "none"))
    if not app:
        return
    print("toolkit=%s role %s" % (app.get_toolkit_name(), app.get_role_name()))
    frames = [app.get_child_at_index(i) for i in range(app.get_child_count())]
    print("frames=%s" % "; ".join("%s/%s" % (f.get_name(), f.get_role_name()) for f in frames if f))
    found, names = None, []
    for f in frames:
        for n in walk(f):
            names.append(n.get_name())
            if found is None and n.get_name() == "dialog":
                found = n
    print("names=%s" % " ".join(x for x in names if x))
    if not found:
        print("found=none")
        return
    print("found=%s role %s parent %s" % (found.get_name(), found.get_role_name(), found.get_parent().get_role_name()))
    act = found.get_action_iface()
    acts = [act.get_action_name(i) for i in range(act.get_n_actions())] if act else []
    print("actions=%s" % ",".join(acts))
    ext = found.get_extents(Atspi.CoordType.WINDOW)
    print("extents=%d,%d %dx%d" % (ext.x, ext.y, ext.width, ext.height))
    print("click=%s" % (act.do_action(acts.index("click")) if "click" in acts else "none"))
    label = next((n for f in frames for n in walk(f) if n.get_role_name() == "label" and n.get_name().startswith("Hello")), None)   # Text, as Orca reads it
    txt = label.get_text_iface() if label else None
    print("text=%s" % (Atspi.Text.get_text(txt, 0, -1) if txt else "none"))
    if txt:
        w = Atspi.Text.get_string_at_offset(txt, 7, Atspi.TextGranularity.WORD)
        s = Atspi.Text.get_string_at_offset(txt, 15, Atspi.TextGranularity.SENTENCE)
        c = Atspi.Text.get_string_at_offset(txt, 1, Atspi.TextGranularity.CHAR)
        print("textcount=%d caret=%d" % (Atspi.Text.get_character_count(txt), Atspi.Text.get_caret_offset(txt)))
        print("word=%r %d-%d sentence=%r %d-%d char=%r" % (w.content, w.start_offset, w.end_offset, s.content, s.start_offset, s.end_offset, c.content))
        print("part=%r" % Atspi.Text.get_text(txt, 6, 11))


main()
