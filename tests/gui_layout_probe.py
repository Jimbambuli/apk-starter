"""Drive list, search, sort, keys, the ⚙ menu, the crash dialog, the narrow layout and the remembered state headless;
print JSON.

Usage: gui_layout_probe.py DATA_HOME START_RECORD
DATA_HOME holds three installed apps (Alpha, Bravo, Charlie), one log of Bravo and window.json (Bravo chosen, 900 px
wide).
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

data_home, record = Path(sys.argv[1]), sys.argv[2]
paths = Paths(data_home=data_home, cache_home=data_home / "cache", prefix=data_home / "prefix")
report: dict = {}
CTRL = Gdk.ModifierType.CONTROL_MASK
NONE = Gdk.ModifierType(0)


def wait(cond, then, tries=200) -> None:
    def tick():
        try:
            ok = cond()
            if ok:
                then()
        except Exception as e:                      # never hang: report and stop
            report["error"] = repr(e)
            app.quit()
            return False
        if not ok:
            if tries <= 1:
                report["timeout"] = then.__name__
                app.quit()
            else:
                wait(cond, then, tries - 1)
        return False
    GLib.timeout_add(50, tick)


def titles(win) -> list[str]:
    out, child = [], win.listbox.get_first_child()
    while child is not None:
        out.append(child.title)
        child = child.get_next_sibling()
    return out


def key(win, name: str, mods=NONE) -> bool:
    return win.on_key(None, Gdk.keyval_from_name(name), 0, mods)


def activate(a) -> None:
    a.hold()                                        # the app lives on while the first window is closed
    gui.install_styles(Gdk.Display.get_default())
    win = gui.Window(a, paths, None, ["sh", "-c", f'echo "$@" > {record}', "sh"])
    win.present()

    def listed():
        report["restored"] = [win.selected, win.details_title.get_text(), titles(win)]
        report["opened_focus_on_start"] = win.get_focus() is win.start_button
        report["menu_corner"] = {"list": corner(win), "details": win.details_title.get_mapped()}
        report["add_menu"] = menu_labels(win)               # APK, Aurora Store and microG: none is set up
        win.paths.meta("com.aurora.store").write_text("{}")
        win.update_add_menu()
        report["add_menu_aurora_installed"] = menu_labels(win)     # «Get apps» stays: it starts Aurora Store
        report["bravo_menu"] = [win.recordings_shown, win.debug_badge.get_visible()]
        report["version_line"] = [win.add_menu.get_n_items(), win.lookup_action("version") is None]
        dlg = win.make_about()                              # a plain window in the app style, no credit tabs
        report["about"] = dlg.about_fields
        report["about_components"] = [[name, list(lines)] for name, lines in dlg.about_sections]
        dlg.destroy()
        win.saved_rows = win.all_rows
        win.show_rows([])                                   # no app: the welcome page, «Get apps» accented and focused
        wait(lambda: focused_in(win.welcome_buttons[0]), empty_checked)

    def corner(w):
        """The main-menu button is mapped, in the row of «+» and right behind it (gap under 20 px)."""
        ok1, a = w.add_button.compute_point(w, Graphene.Point())
        ok2, b = w.main_button.compute_point(w, Graphene.Point())
        gap = b.x - (a.x + w.add_button.get_width())
        return bool(ok1 and ok2 and w.main_button.get_mapped() and abs(a.y - b.y) < 2 and 0 <= gap < 20)

    def menu_labels(w):
        return [w.add_menu.get_item_attribute_value(i, "label").get_string() for i in range(w.add_menu.get_n_items())]

    def focused_in(widget):
        f = win.get_focus()
        return f is not None and (f is widget or f.is_ancestor(widget))

    def empty_checked():
        # no app: no list column, «+» and the main menu in the top corner of the welcome page instead
        report["empty_columns"] = [win.side.get_visible(), win.split.get_visible(), win.welcome_bar.get_mapped(),
                                   win.welcome_add.get_mapped(), win.welcome_main.get_mapped(),
                                   win.welcome_add.get_menu_model() is win.add_menu]
        report["empty_page"] = [win.stack.get_visible_child_name(),
                                win.welcome_buttons[0].has_css_class("suggested-action"),
                                win.get_focus_visible(), win.welcome.get_mapped(),
                                [b.get_label() for b in win.welcome_buttons],
                                [b.get_action_name() for b in win.welcome_buttons], win.welcome_text.get_text()]
        win.show_rows(win.saved_rows)
        report["list_page"] = win.stack.get_visible_child_name()
        report["list_columns"] = [win.side.get_visible(), win.split.get_visible(), win.welcome_bar.get_visible()]
        win.paths.meta("com.aurora.store").unlink()      # back to the first state
        win.search.set_text("CHA")
        wait(lambda: titles(win) == ["Charlie"], searched)

    def searched():
        report["search"] = [titles(win), win.selected]
        win.search.set_text("")
        wait(lambda: len(titles(win)) == 3, cleared)

    def cleared():
        report["kept_after_search"] = win.selected
        win.activate_action("win.sort", GLib.Variant("s", "size"))
        report["by_size"] = titles(win)
        win.activate_action("win.sort", GLib.Variant("s", "started"))
        report["by_started"] = titles(win)
        key(win, "f", CTRL)
        focus = win.get_focus()
        report["ctrl_f_in_search"] = focus is not None and (focus is win.search or focus.is_ancestor(win.search))
        win.search.emit("activate")                 # Enter in the search: to the list
        report["enter_to_list"] = isinstance(win.get_focus(), Gtk.ListBoxRow)
        report["delete_key"] = key(win, "Delete") and win.dialog.heading
        win.dialog.respond("cancel")
        win.listbox.emit("row-activated", win.listbox.get_selected_row())     # double click / Enter
        wait(lambda: Path(record).exists() and Path(record).read_text(), started)

    def started():
        report["started"] = Path(record).read_text().split()
        report["focus_on_start"] = win.get_focus() is win.start_button
        report["charlie_menu"] = [win.recordings_shown, win.debug_badge.get_visible()]
        win.titlebar_choice["system-navigation"].set_active(True)  # From the system + navigation bar
        win.debug_check.set_active(True)
        report["dot_with_debug"] = win.debug_badge.get_visible()
        report["settings"] = json.loads(paths.settings().read_text())
        Path(record).unlink()
        win.start_button.emit("clicked")
        wait(lambda: Path(record).exists() and Path(record).read_text(), debug_started)

    def debug_started():
        report["debug_started"] = Path(record).read_text().split()      # the start reads the setting, no option
        report["debug_stays_on"] = [win.debug_check.get_active(), win.debug_badge.get_visible()]
        win.debug_check.set_active(False)
        win.debug_check.set_active(True)
        win.debug_full_check.set_active(True)               # the two levels exclude each other
        saved = json.loads(paths.settings().read_text())["apps"]["org.c.charlie"]
        report["debug_full"] = [win.debug_check.get_active(), win.debug_full_check.get_active(), saved["debug"],
                                saved.get("debug_full"), win.debug_full_check.get_tooltip_text(),
                                win.debug_badge.get_visible()]
        win.debug_check.set_active(True)
        saved = json.loads(paths.settings().read_text())["apps"]["org.c.charlie"]
        report["debug_back"] = [win.debug_full_check.get_active(), saved["debug"], saved.get("debug_full")]
        win.crashed("Charlie", "Exit code 10: crash", None)
        report["crash_dialog"] = [win.dialog.heading, win.dialog.extra.get_text(),
                                  win.dialog.successor.get_last_child().get_uri()]
        win.dialog.respond("close")
        win.set_default_size(500, 600)              # remembered at close, used by the next window
        win.close()
        GLib.timeout_add(100, reopen)

    def reopen():
        report["saved"] = json.loads(paths.window_state().read_text())
        w2 = gui.Window(a, paths, None, ["true"])
        w2.present()
        wait(lambda: w2.rows and w2.narrow, lambda: narrow(w2))
        return False

    def narrow(w2):
        report["narrow_list"] = [w2.side.get_visible(), w2.detail_side.get_visible()]
        w2.listbox.emit("row-activated", w2.listbox.get_row_at_index(0))
        report["narrow_details"] = [w2.side.get_visible(), w2.detail_side.get_visible(), w2.back.get_visible(),
                                    w2.details_title.get_text()]
        key(w2, "Escape")
        report["narrow_back"] = [w2.side.get_visible(), w2.detail_side.get_visible()]
        w2.show_rows([])                                    # no app in a narrow window: the welcome page, not the list
        report["narrow_empty"] = [w2.side.get_visible(), w2.detail_side.get_visible(), w2.welcome.get_mapped()]
        app.quit()

    wait(lambda: win.rows and win.get_width() > 0, listed)


app = Gtk.Application(application_id="io.github.Jimbambuli.ApkStarter.LayoutProbe",
                      flags=Gio.ApplicationFlags.NON_UNIQUE)
app.connect("activate", activate)
app.run([sys.argv[0]])
print(json.dumps(report))
