"""Management window (plain GTK 4, no libadwaita: the compositor draws its own title bar, e.g. Breeze under KWin;
GTK draws a simple one where the compositor wants none). List of apps on the left, details on the right.

All work is done by the same functions as the command line (cli.py); this module only shows and asks."""
import dataclasses
import os
import sys
import threading
from collections.abc import Callable, Mapping
from pathlib import Path

from . import aurora, dexopt, diag, microg, permissions, splits, theme
from .cli import (APP_ID, ENTRY_PREFIX, add_menu_entry, clear_data, has_menu_entry, install_files, lang_from_env,
                  microg_hint, native_notice, prepare_all, remove_app, remove_menu_entry, setup_microg, VERSION)
from .apkinfo import read_apk_info
from .launch import cached_apk_info
from .run import read_build_info
from .install_request import wants_microg
from .errors import NoMenuEntry, StarterError, describe_error
from .i18n import _
from .gui_model import (AppRow, WindowState, crash_meaning, details_layout, filter_rows, group_parts, is_narrow,
                        component_lines, key_action, load_rows, load_state, save_state, sort_rows, start_argv)
from .paths import Paths
from .settings import SDK_CHOICES, TITLEBARS, load_settings, save_settings

try:
    import gi
    gi.require_version("Gtk", "4.0")
    gi.require_version("Gdk", "4.0")
    from gi.repository import Gdk, Gio, GLib, GObject, Gtk, Pango
except (ImportError, ValueError) as e:      # pragma: no cover - depends on the system
    raise StarterError(_("the window needs GTK 4: {reason}").format(reason=e)) from None

APK_MIME = "application/vnd.android.package-archive"
RECORDINGS_SHOWN = 5
NOTE_SECONDS = 6                # a short message at the bottom stays this long
SIDE_WIDTH = 300
DETAILS_MARGIN = 28
TEXT_CHARS = 64                 # readable line length of the details' texts

# Only spacing and type sizes: the theme draws buttons, frames and every other shape.
CSS = """
.app-name { font-size: 1.7em; font-weight: 700; }
.welcome-title { font-size: 2em; font-weight: 700; }
.welcome-button { font-size: 1.2em; min-width: 200px; padding: 10px 24px; }
.section-title { font-weight: 700; }
.flush-link { padding: 0; border-width: 0; min-height: 0; }
.row-name { font-weight: 600; }
.caption { font-size: 0.85em; }
.actions > flowboxchild { padding: 0; }
.drop-zone { margin: 12px; background-color: @theme_bg_color; }
"""


def when(ts: float | None) -> str:
    if ts is None:
        return _("never")
    return GLib.DateTime.new_from_unix_local(int(ts)).format("%x %H:%M") or ""


def label(text: str = "", *classes: str, **kw) -> Gtk.Label:
    lb = Gtk.Label(label=text, xalign=kw.pop("xalign", 0), **kw)
    for c in classes:
        lb.add_css_class(c)
    return lb


AHL_URL = "https://jimbambuli.github.io/ahl/"


def ahl_note(heading: str) -> Gtk.Widget:
    """The successor, under a line: logo, `heading`, what it offers and the link to its page. In the About window and
    when an app crashed."""
    text = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4)
    text.append(label(heading, "section-title", wrap=True, max_width_chars=40))
    text.append(label(_("The successor of APK Starter with current AOSP: much better compatibility, but it needs more "
                        "RAM."), "dim-label", wrap=True, max_width_chars=44))
    link = Gtk.LinkButton(uri=AHL_URL, label=_("More about AHL"), halign=Gtk.Align.START)
    link.add_css_class("flush-link")
    text.append(link)
    row = Gtk.Box(spacing=14)
    row.append(Gtk.Image(gicon=Gio.FileIcon.new(Gio.File.new_for_path(str(Path(__file__).with_name("ahl.svg")))),
                         pixel_size=48, valign=Gtk.Align.START))
    row.append(text)
    box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14)
    box.append(Gtk.Separator(margin_top=6))
    box.append(row)
    box.link = link                                     # read by the layout probe
    return box


def app_image(row: AppRow | None, size: int) -> Gtk.Image:
    image = Gtk.Image(pixel_size=size, icon_name=APP_ID)
    if row is not None and row.icon is not None:
        try:
            image.set_from_paintable(Gdk.Texture.new_from_filename(str(row.icon)))
        except GLib.Error:
            pass
    return image


class Dialog(Gtk.Window):
    """Question or message on top of the window: heading, text, optional extra widget, buttons (id, label);
    `successor`: the app that crashed, for the note on AHL."""

    def __init__(self, parent: Gtk.Window, heading: str, body: str, buttons: list[tuple[str, str]],
                 then: Callable[[str], None] | None = None, extra: Gtk.Widget | None = None,
                 destructive: str | None = None, successor: str | None = None):
        super().__init__(transient_for=parent, modal=True, resizable=False, title="APK Starter",
                         default_width=420)
        self.heading, self.body, self.extra, self.then = heading, body, extra, then
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, margin_top=24, margin_bottom=20,
                      margin_start=24, margin_end=24)
        box.append(label(heading, "section-title", wrap=True, max_width_chars=48))
        if body:
            box.append(label(body, wrap=True, max_width_chars=56, selectable=True))
        if extra is not None:
            box.append(extra)
        if successor:
            self.successor = ahl_note(_("{app} probably runs with AHL").format(app=successor))
            box.append(self.successor)
        row = Gtk.Box(spacing=8, halign=Gtk.Align.END, margin_top=12)
        for rid, text in buttons:
            b = Gtk.Button(label=text)
            if rid == destructive:
                b.add_css_class("destructive-action")
            b.connect("clicked", lambda _b, r=rid: self.respond(r))
            row.append(b)
        box.append(row)
        self.set_child(box)
        self.set_default_widget(row.get_first_child())          # Enter = the first, harmless button
        self.set_focus(row.get_first_child())                   # not the text (it would show as selected)
        self.connect("close-request", lambda _w: self.respond(buttons[0][0]) or True)
        parent.dialog = self

    def respond(self, rid: str) -> None:
        then, self.then = self.then, None
        parent = self.get_transient_for()
        if parent is not None and getattr(parent, "dialog", None) is self:
            parent.dialog = None
        self.destroy()
        if then is not None:
            then(rid)


SCROLLBAR_SPACE = 14                    # px right of the row spinners: the overlay scroll bar (about 8 px) and a gap
READY_FILE = ".apk-starter-ready"       # ATL_READY_FILE in the app's data folder
READY_POLL_MS = 200
START_TIMEOUT_S = 60                    # no first window by then: the button is free again


class Window(Gtk.ApplicationWindow):
    def __init__(self, app: Gtk.Application, paths: Paths, lang: str | None, launcher: list[str],
                 env: Mapping[str, str] | None = None):
        self.state = load_state(paths.window_state())
        super().__init__(application=app, title="APK Starter", default_width=self.state.width,
                         default_height=self.state.height, icon_name=APP_ID)
        self.paths, self.lang, self.launcher = paths, lang, launcher
        self.env = dict(os.environ if env is None else env)
        self.all_rows: list[AppRow] = []
        self.rows: dict[str, AppRow] = {}
        self.sort = self.state.sort
        self.selected: str | None = self.state.selected
        self.busy = 0                               # running install/remove/clear jobs
        # what runs for an app, shown as a spinner in its row and in «Status» (no bar):
        self.working: dict[str, str] = {}           # the rebuild after an update, per app
        self.starting: set[str] = set()             # started, first window not there yet («Starting…»)
        self.jobs: dict[str, str] = {}              # delete data / uninstall
        self.pending: dict[int, list[str]] = {}     # installs and set-ups, before their app is in the list
        self.problems: dict[str, str] = {}          # the last failure of the rebuild, per app
        self.row_spinners: dict[str, Gtk.Spinner] = {}
        self.next_key = 0
        self.status_value: Gtk.Label | None = None
        self.generation = 0                         # newest list load; older results are dropped
        self.dialog: Dialog | None = None
        self.narrow = False
        self.page = "list"                          # narrow window: "list" or "details"
        self.layout = 0                             # extra right margin of the details
        self.start_button: Gtk.Button | None = None

        self.search = Gtk.SearchEntry(placeholder_text=_("Search apps"), hexpand=True)
        self.search.connect("search-changed", lambda _e: self.show_list())
        self.search.connect("activate", lambda _e: self.focus_list())
        self.search.set_key_capture_widget(self)
        sort_menu = Gio.Menu()
        for key, text in (("name", _("Name")), ("started", _("Last started")), ("installed", _("Last installed")),
                          ("size", _("Data size"))):
            sort_menu.append(text, f"win.sort::{key}")
        sort = Gtk.MenuButton(menu_model=sort_menu, tooltip_text=_("Sort"))
        # Breeze has no symbolic variant of this icon
        sort.set_child(Gtk.Image.new_from_gicon(Gio.ThemedIcon.new_from_names(
            ["view-sort-descending-symbolic", "view-sort-descending"])))
        self.add_menu = Gio.Menu()
        install = Gtk.MenuButton(menu_model=self.add_menu, icon_name="list-add-symbolic", tooltip_text=_("Add apps"))
        main_menu = Gio.Menu()
        main_menu.append(_("About APK Starter"), "win.about")
        main = Gtk.MenuButton(menu_model=main_menu, icon_name="open-menu-symbolic", tooltip_text=_("Main menu"))
        top = Gtk.Box(spacing=6, margin_top=10, margin_bottom=8, margin_start=10, margin_end=10)
        for w in (self.search, sort, install, main):
            top.append(w)
        self.add_button = install
        self.main_button = main
        self.listbox = Gtk.ListBox(selection_mode=Gtk.SelectionMode.SINGLE, activate_on_single_click=False)
        self.listbox.add_css_class("navigation-sidebar")
        self.listbox.set_has_tooltip(True)          # asked for the row under the pointer, never kept from an old row
        self.listbox.connect("query-tooltip", self.on_list_tooltip)
        self.listbox.connect("row-selected", self.on_row_selected)
        self.listbox.connect("row-activated", self.on_row_activated)
        self.nothing = label(_("No app matches."), "dim-label", xalign=0.5, margin_top=24, visible=False)
        side = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, width_request=SIDE_WIDTH)
        side.append(top)
        scroll = Gtk.ScrolledWindow(child=self.listbox, vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER)
        side.append(self.nothing)
        side.append(scroll)
        self.side = side

        self.back = Gtk.Button(icon_name="go-previous-symbolic", tooltip_text=_("Back"), visible=False,
                               halign=Gtk.Align.START, margin_top=10, margin_start=10)
        self.back.connect("clicked", lambda _b: self.go_back())
        self.welcome = self.make_welcome()
        self.details = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=18, margin_top=24, margin_bottom=24,
                               margin_start=DETAILS_MARGIN, margin_end=DETAILS_MARGIN, halign=Gtk.Align.FILL)
        detail_side = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, hexpand=True)
        # no app yet: the list column is hidden, so «+» and the main menu sit up here (the same menus)
        self.welcome_bar = Gtk.Box(spacing=6, halign=Gtk.Align.END, margin_top=10, margin_end=10, visible=False)
        self.welcome_add = Gtk.MenuButton(menu_model=self.add_menu, icon_name="list-add-symbolic",
                                          tooltip_text=_("Add apps"))
        self.welcome_main = Gtk.MenuButton(menu_model=main_menu, icon_name="open-menu-symbolic",
                                           tooltip_text=_("Main menu"))
        for button in (sort, install, main, self.welcome_add, self.welcome_main):
            button.get_popover().set_has_arrow(False)       # a plain menu under the button, no speech-bubble arrow
        self.welcome_bar.append(self.welcome_add)
        self.welcome_bar.append(self.welcome_main)
        detail_side.append(self.welcome_bar)
        detail_side.append(self.back)
        detail_side.append(Gtk.ScrolledWindow(child=self.details, vexpand=True, hscrollbar_policy=Gtk.PolicyType.NEVER))
        self.detail_side = detail_side
        self.split = Gtk.Separator(orientation=Gtk.Orientation.VERTICAL)
        apps = Gtk.Box()
        for w in (side, self.split, detail_side):
            apps.append(w)

        self.stack = Gtk.Stack(transition_type=Gtk.StackTransitionType.CROSSFADE, vexpand=True)
        self.stack.add_named(Gtk.Box(), "loading")
        # list and details side by side may need more than a phone has: the window must still get that narrow, only
        # then do_size_allocate() shows one page at a time (EXTERNAL: no scroll bar, no minimum width)
        self.stack.add_named(Gtk.ScrolledWindow(child=apps, hscrollbar_policy=Gtk.PolicyType.EXTERNAL,
                                                vscrollbar_policy=Gtk.PolicyType.NEVER), "list")

        body = Gtk.Box(orientation=Gtk.Orientation.VERTICAL)
        body.append(self.stack)
        self.toast_label = label("", wrap=True, max_width_chars=60)
        note = Gtk.Box()
        note.add_css_class("app-notification")
        note.append(self.toast_label)
        self.toast = Gtk.Revealer(child=note, reveal_child=False, halign=Gtk.Align.CENTER, valign=Gtk.Align.END,
                                  margin_bottom=18, can_target=False)
        self.toast_timer = 0

        drop_hint = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=12, valign=Gtk.Align.CENTER)
        drop_hint.append(Gtk.Image(icon_name=APP_ID, pixel_size=96))
        drop_hint.append(label(_("Drop the APK to install it"), "welcome-title", xalign=0.5, wrap=True,
                               justify=Gtk.Justification.CENTER))
        zone = Gtk.Box(hexpand=True, vexpand=True)
        zone.add_css_class("drop-zone")
        drop_hint.set_hexpand(True)
        zone.append(drop_hint)
        self.drop_zone = Gtk.Revealer(child=zone, reveal_child=False, can_target=False,
                                      transition_type=Gtk.RevealerTransitionType.CROSSFADE)
        overlay = Gtk.Overlay(child=body)
        overlay.add_overlay(self.toast)
        overlay.add_overlay(self.drop_zone)
        self.set_child(overlay)

        drop = Gtk.DropTarget.new(Gdk.FileList, Gdk.DragAction.COPY)
        drop.connect("drop", self.on_drop)
        drop.connect("enter", lambda *_a: self.drop_zone.set_reveal_child(True) or Gdk.DragAction.COPY)
        drop.connect("leave", lambda *_a: self.drop_zone.set_reveal_child(False))
        self.add_controller(drop)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", self.on_key)
        self.add_controller(keys)

        for name, handler in (("start", lambda p: self.start(p, None)),
                              ("open-logs", lambda _p: self.open_logs()),
                              ("clear-data", self.ask_clear_data),
                              ("uninstall", self.ask_uninstall)):
            action = Gio.SimpleAction.new(name, GLib.VariantType.new("s"))
            action.connect("activate", lambda _a, v, h=handler: h(v.get_string()))
            self.add_action(action)
        for name, handler in (("choose-apk", self.choose_apk), ("get-apps", self.get_apps),
                              ("setup-microg", self.ask_setup_microg)):
            action = Gio.SimpleAction.new(name, None)
            action.connect("activate", lambda _a, _v, h=handler: h())
            self.add_action(action)
        about = Gio.SimpleAction.new("about", None)
        about.connect("activate", lambda _a, _v: self.show_about())
        self.add_action(about)
        sort_action = Gio.SimpleAction.new_stateful("sort", GLib.VariantType.new("s"), GLib.Variant("s", self.sort))
        sort_action.connect("activate", lambda a, v: (a.set_state(v), self.set_sort(v.get_string())))
        self.add_action(sort_action)
        self.connect("close-request", lambda _w: self.remember() or False)
        self.stack.set_visible_child_name("loading")
        # installs and removals by another starter process (Aurora Store, the command line) show up here too
        self.apps_changed = 0
        self.apps_monitor: Gio.FileMonitor | None = None
        try:
            paths.apps_dir().mkdir(parents=True, exist_ok=True)
            self.apps_monitor = Gio.File.new_for_path(str(paths.apps_dir())).monitor_directory(
                Gio.FileMonitorFlags.WATCH_MOVES, None)
            self.apps_monitor.connect("changed", self.on_apps_changed)
        except (OSError, GLib.Error):
            pass                                    # the list then follows this window's own jobs only
        self.refresh()
        # updates Aurora Store knows, as a notification: now and daily while the window is open (Spec 18 Phase 3)
        if app.lookup_action("aurora-updates") is None:
            updates = Gio.SimpleAction.new("aurora-updates", None)      # the notification's click
            updates.connect("activate", lambda *_a: self.start(aurora.PACKAGE, None))
            app.add_action(updates)
        self.check_updates()
        GLib.timeout_add_seconds(24 * 3600, self.check_updates)
        if not dexopt.runtime_ready(self.paths, self.env) or dexopt.stale_installed(self.paths):
            # after a Flatpak update: rebuild once in the background; apps started meanwhile wait for the runtime
            self.background(lambda: prepare_all(self.paths, self.env, lambda _t: None,
                                                lambda w: GLib.idle_add(self.set_working, w)),
                            self.prepared, None)

    def check_updates(self) -> bool:
        """Read Aurora Store's list of updates (see aurora.pending_updates) and tell new ones; never installs."""
        if load_settings(self.paths.settings()).aurora_updates and self.paths.meta(aurora.PACKAGE).is_file():
            self.background(lambda: aurora.updates_note(self.paths, aurora.pending_updates(self.paths)),
                            self.tell_updates, None, job=False)
        return GLib.SOURCE_CONTINUE

    def tell_updates(self, note: tuple[str, str] | None) -> None:
        if note is None:
            return
        n = Gio.Notification.new(note[0])
        n.set_body(note[1])
        n.set_default_action("app.aurora-updates")
        self.get_application().send_notification("aurora-updates", n)

    def make_welcome(self) -> Gtk.Widget:
        """No app yet: the list column is hidden, this fills the window. The two ways
        to a first app as big buttons: Aurora Store, an APK file."""
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=14, valign=Gtk.Align.CENTER,
                      halign=Gtk.Align.CENTER, vexpand=True)
        box.append(Gtk.Image(icon_name=APP_ID, pixel_size=128, margin_bottom=8))
        self.welcome_title = label(_("Android apps on your Linux desktop"), "welcome-title", xalign=0.5, wrap=True,
                                   justify=Gtk.Justification.CENTER)
        box.append(self.welcome_title)
        box.append(label(_("Get apps with Aurora Store or open an APK file – they start like normal programs."),
                         "dim-label", xalign=0.5, wrap=True, max_width_chars=48, justify=Gtk.Justification.CENTER))
        self.welcome_buttons = []
        for text, action, hint in (
                (_("Get apps"), "win.get-apps",
                 _("Sets up Aurora Store: free apps from Google Play. Sign in anonymously there: Google can block "
                   "your own account.")),
                (_("Open APK…"), "win.choose-apk",
                 _("Or drop an APK file into this window, or double-click it in the file manager."))):
            button = Gtk.Button(label=text, action_name=action, halign=Gtk.Align.CENTER, margin_top=10)
            button.add_css_class("welcome-button")
            box.append(button)
            box.append(label(hint, "dim-label", "caption", xalign=0.5, wrap=True, max_width_chars=48,
                             justify=Gtk.Justification.CENTER))
            self.welcome_buttons.append(button)
        self.welcome_buttons[0].add_css_class("suggested-action")
        self.welcome_text = box.get_last_child()
        return box

    # -- helpers -----------------------------------------------------------------------------------------
    def alert(self, heading: str, body: str) -> None:
        """Errors and warnings stay until the user closes them."""
        Dialog(self, heading, body, [("close", _("Close"))]).present()

    def background(self, work: Callable[[], object], done: Callable[[object], None] | None,
                   failed: str | None, job: bool = True, end: Callable[[], None] | None = None) -> None:
        """Run file and portal work off the main loop; show errors as a dialog headed `failed` (None: a short
        note), then refresh. `end` runs on every way out, also after an error."""
        def thread() -> None:
            try:
                result, error = work(), None
            except Exception as e:                  # shown to the user, never a traceback
                result, error = None, e
            GLib.idle_add(finish, result, error)

        def finish(result, error) -> bool:
            try:
                if job:
                    self.busy -= 1
                if end is not None:
                    end()
                if error is not None:
                    if failed is None:
                        self.note(describe_error(error))
                    else:
                        self.alert(failed, describe_error(error))
                elif done is not None:
                    done(result)
            finally:
                if job:
                    self.refresh()
            return False

        if job:
            self.busy += 1
        threading.Thread(target=thread, daemon=True).start()

    def note(self, text: str) -> None:
        """A short message at the bottom of the window that goes by itself."""
        self.toast_label.set_text(text)
        self.toast.set_reveal_child(True)
        if self.toast_timer:
            GLib.source_remove(self.toast_timer)

        def hide() -> bool:
            self.toast_timer = 0
            self.toast.set_reveal_child(False)
            return False
        self.toast_timer = GLib.timeout_add_seconds(NOTE_SECONDS, hide)

    # -- what runs for an app --------------------------------------------------------------------------------
    def status_of(self, pkg: str) -> str | None:
        return self.jobs.get(pkg) or self.working.get(pkg)

    def set_working(self, working: dict[str, str]) -> bool:
        """From the rebuild after an update (worker thread via idle): the apps it works on now."""
        self.working = dict(working)
        self.update_busy()
        return False

    def prepared(self, problems: list[tuple[str | None, str]]) -> None:
        self.working = {}
        self.problems = {}
        for pkg, text in problems:
            for p in (self.rows if pkg is None else [pkg]):
                self.problems[p] = text
        if problems:
            self.note(problems[0][1])
        self.update_busy()

    def update_busy(self) -> None:
        for pkg, spinner in self.row_spinners.items():
            spinner.set_visible(self.status_of(pkg) is not None)
        if self.selected in self.rows and self.status_value is not None:
            if (self.selected not in self.jobs and self.selected not in self.starting) != self.start_button.get_sensitive():
                self.show_details()                 # «Start» locked or free again
            else:
                self.status_value.set_text(self.status_text(self.rows[self.selected]))

    def status_text(self, r: AppRow) -> str:
        if (text := self.status_of(r.package)) is not None:
            return text
        if r.package in self.problems:
            return self.problems[r.package]
        return _("Prepared for this computer") if r.prepared else _("Not prepared yet (done at the next start)")

    def begin(self, title: str, text: str) -> tuple[Callable[[str], None], Callable[[], None]]:
        """A row with a spinner for an install or set-up, until its app is in the list. Returns the progress
        callback (worker threads) and what ends the row."""
        self.next_key += 1
        key = self.next_key
        self.pending[key] = [title, text]

        def progress(t: str) -> None:
            def show() -> bool:
                if key in self.pending:
                    self.pending[key][1] = t
                    self.show_list()
                return False
            GLib.idle_add(show)

        def end() -> None:
            self.pending.pop(key, None)
            self.update_stack()
            self.show_list()
        self.update_stack()
        self.show_list()
        return progress, end

    def run_for(self, pkg: str, text: str, work: Callable[[], object], done: Callable[[object], None] | None,
                failed: str) -> None:
        self.jobs[pkg] = text
        self.update_busy()

        def end() -> None:
            self.jobs.pop(pkg, None)
            self.update_busy()
        self.background(work, done, failed, end=end)

    def remember(self) -> None:
        width, height = self.get_default_size()
        state = WindowState(width=width if width > 0 else self.state.width,
                            height=height if height > 0 else self.state.height, sort=self.sort,
                            selected=self.selected)
        try:
            save_state(self.paths.window_state(), state)
        except OSError:
            pass                                    # only a convenience

    # -- layout: wide = list + details, narrow = one page at a time ----------------------------------------
    def do_size_allocate(self, width: int, height: int, baseline: int) -> None:
        Gtk.ApplicationWindow.do_size_allocate(self, width, height, baseline)
        layout = details_layout(width - (0 if is_narrow(width) else SIDE_WIDTH + 1) - 2 * DETAILS_MARGIN)
        if is_narrow(width) != self.narrow or layout != self.layout:
            GLib.idle_add(lambda: self.set_narrow(is_narrow(width), layout) or False)

    def set_narrow(self, narrow: bool, layout: int) -> None:
        """Details stand left, next to the list, and grow with the window up to a readable width."""
        if layout != self.layout:
            self.layout = layout
            self.details.set_margin_end(DETAILS_MARGIN + layout)
        if narrow == self.narrow:
            return
        self.narrow = narrow
        self.listbox.set_activate_on_single_click(narrow)
        self.update_pages()

    def update_pages(self) -> None:
        details = self.narrow and self.page == "details" and self.selected in self.rows
        # no app yet: the welcome page with its buttons fills the window instead of the (empty) list
        welcome = not self.all_rows and not self.pending
        self.side.set_visible(not details and not welcome)
        self.split.set_visible(not self.narrow and not welcome)
        self.detail_side.set_visible(not self.narrow or details or welcome)
        self.welcome_bar.set_visible(welcome)
        self.side.set_hexpand(self.narrow)
        self.back.set_visible(details)
        self.nothing.set_visible(bool(self.all_rows) and not self.visible_rows())

    def go_back(self) -> None:
        if self.narrow and self.page == "details":
            self.page = "list"
            self.update_pages()
            row = self.listbox.get_selected_row()
            (row or self.listbox).grab_focus()

    # -- list ----------------------------------------------------------------------------------------------
    def refresh(self) -> None:
        self.generation += 1
        generation = self.generation
        self.background(lambda: load_rows(self.paths),
                        lambda rows: generation == self.generation and self.show_rows(rows),
                        _("Cannot read the app list"), job=False)

    def on_apps_changed(self, _monitor, file: Gio.File, other: Gio.File | None, event: Gio.FileMonitorEvent) -> None:
        """An app's <pkg>.json is written last on install and removed on uninstall: reload the list once."""
        names = [f.get_basename() for f in (file, other) if f is not None]
        if event == Gio.FileMonitorEvent.ATTRIBUTE_CHANGED or not any(n.endswith(".json") for n in names):
            return
        if self.apps_changed:
            GLib.source_remove(self.apps_changed)
        self.apps_changed = GLib.timeout_add(300, self.reload_apps)

    def reload_apps(self) -> bool:
        self.apps_changed = 0
        self.refresh()
        return False

    def show_rows(self, rows: list[AppRow]) -> None:
        self.all_rows = rows
        self.rows = {r.package: r for r in rows}
        self.update_add_menu()
        self.stack.set_visible_child_name("list")
        if not rows and not self.pending:
            GLib.idle_add(self.focus_welcome_add)           # nothing else to do here but get an app
        self.show_list()

    def update_stack(self) -> None:
        """Installs and set-ups show their row also on the empty page; the first list load decides first."""
        if self.stack.get_visible_child_name() != "loading":
            self.stack.set_visible_child_name("list")

    def focus_welcome_add(self) -> bool:
        """Focused with the focus ring showing (GTK shows it only after a key otherwise): Enter = «Get apps»."""
        self.welcome_buttons[0].grab_focus()
        self.set_focus_visible(True)
        return GLib.SOURCE_REMOVE

    def make_about(self) -> Gtk.Window:
        """One window in the app's own style (no credit tabs): the info first, the components below it."""
        info = read_build_info(self.paths.build_info())
        website = "https://github.com/Jimbambuli/apk-starter"
        win = Gtk.Window(transient_for=self, modal=True, resizable=False, title="APK Starter", default_width=380)
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=10, margin_top=24, margin_bottom=20,
                      margin_start=24, margin_end=24)
        box.append(Gtk.Image(icon_name=APP_ID, pixel_size=96, halign=Gtk.Align.CENTER))
        box.append(label("APK Starter", "section-title", xalign=0.5, halign=Gtk.Align.CENTER))
        box.append(label(VERSION, "dim-label", xalign=0.5, halign=Gtk.Align.CENTER))
        box.append(label(_("Run Android apps on the Linux desktop"), xalign=0.5, halign=Gtk.Align.CENTER,
                         wrap=True, max_width_chars=40))
        box.append(Gtk.LinkButton(uri=website, label="GitHub", halign=Gtk.Align.CENTER))
        box.append(label(_("GPL-3.0-or-later. This program comes with absolutely no warranty."), "dim-label",
                         "caption", xalign=0.5, halign=Gtk.Align.CENTER, wrap=True, max_width_chars=48))
        box.append(Gtk.Separator(margin_top=8, margin_bottom=4))
        box.append(label(_("Components"), "section-title"))
        lines = component_lines(info, _("unknown"), splits.NATIVE_BRIDGE.is_file())
        for line in lines:
            box.append(label(line, "dim-label", selectable=True))
        box.append(ahl_note("AHL"))
        close = Gtk.Button(label=_("Close"), halign=Gtk.Align.END, margin_top=12)
        close.connect("clicked", lambda _b: win.destroy())
        box.append(close)
        win.set_child(box)
        win.set_default_widget(close)
        keys = Gtk.EventControllerKey()
        keys.connect("key-pressed", lambda _c, k, *_a: win.destroy() if k == Gdk.KEY_Escape else False)
        win.add_controller(keys)
        win.about_fields = [VERSION, "APK Starter", APP_ID, website, True]      # read by the layout probe
        win.about_sections = [(_("Components"), lines)]
        return win

    def show_about(self) -> None:
        self.make_about().present()

    def update_add_menu(self) -> None:
        """«Add apps»: «Get apps» sets Aurora Store up or starts it; microG only while it is not installed."""
        microg_todo = not microg.installed(self.paths)
        self.add_menu.remove_all()
        self.add_menu.append(_("Install APK…"), "win.choose-apk")
        self.add_menu.append(_("Get apps (Aurora Store)"), "win.get-apps")
        if microg_todo:
            self.add_menu.append(_("Set up microG…"), "win.setup-microg")

    def on_list_tooltip(self, box: Gtk.ListBox, _x: int, y: int, keyboard: bool, tooltip: Gtk.Tooltip) -> bool:
        """The package of the row under the pointer (the rows are made anew with every refresh, so a tooltip of
        the row that was there before must not stay)."""
        row = box.get_selected_row() if keyboard else box.get_row_at_y(y)
        text = getattr(row, "tip", None)
        if not text:
            return False
        tooltip.set_text(text)
        return True

    def visible_rows(self) -> list[AppRow]:
        return filter_rows(sort_rows(self.all_rows, self.sort), self.search.get_text())

    def show_list(self) -> None:
        rows = self.visible_rows()
        keep = self.selected
        self.filling = True
        self.listbox.remove_all()
        self.row_spinners = {}
        for title, text in self.pending.values():
            self.listbox.append(self.make_pending_row(title, text))
        chosen = None
        for r in rows:
            item = self.make_row(r)
            self.listbox.append(item)
            if r.package == keep:
                chosen = item
        if chosen is None and rows:
            chosen = self.listbox.get_row_at_index(len(self.pending))
        self.listbox.unselect_all()
        self.listbox.select_row(chosen)
        self.filling = False
        self.listbox.trigger_tooltip_query()        # a tooltip that is open belonged to a row that is gone
        self.selected = chosen.package if chosen is not None else (keep if keep in self.rows else None)
        self.show_details()
        self.update_pages()

    def make_row(self, r: AppRow) -> Gtk.ListBoxRow:
        box = Gtk.Box(spacing=12, margin_top=6, margin_bottom=6, margin_start=6, margin_end=6)
        box.append(app_image(r, 40))
        text = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, valign=Gtk.Align.CENTER, spacing=2)
        text.append(label(r.label, "row-name", ellipsize=Pango.EllipsizeMode.END))
        text.append(label(r.version or r.package, "dim-label", "caption", ellipsize=Pango.EllipsizeMode.END))
        text.set_hexpand(True)
        box.append(text)
        # margin_end: the overlay scroll bar lies over the right edge of the list
        spinner = Gtk.Spinner(spinning=True, visible=self.status_of(r.package) is not None, valign=Gtk.Align.CENTER,
                              margin_end=SCROLLBAR_SPACE)
        self.row_spinners[r.package] = spinner
        box.append(spinner)
        item = Gtk.ListBoxRow(child=box)
        item.tip = r.package
        item.package = r.package
        item.title = r.label
        return item

    def make_pending_row(self, title: str, text: str) -> Gtk.ListBoxRow:
        box = Gtk.Box(spacing=12, margin_top=6, margin_bottom=6, margin_start=6, margin_end=6)
        box.append(app_image(None, 40))
        names = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, valign=Gtk.Align.CENTER, spacing=2, hexpand=True)
        names.append(label(title, "row-name", ellipsize=Pango.EllipsizeMode.END))
        names.append(label(text, "dim-label", "caption", ellipsize=Pango.EllipsizeMode.END))
        box.append(names)
        box.append(Gtk.Spinner(spinning=True, valign=Gtk.Align.CENTER, margin_end=SCROLLBAR_SPACE))
        item = Gtk.ListBoxRow(child=box, selectable=False, activatable=False)
        item.tip = text
        item.package = None
        item.title = title
        return item

    def on_row_selected(self, _box, item) -> None:
        if getattr(self, "filling", False) or item is None or item.package is None:
            return
        self.selected = item.package
        self.show_details()

    def on_row_activated(self, _box, item) -> None:
        """Double click or Enter starts; in a narrow window a click opens the details page."""
        if item.package is None:
            return
        if self.narrow:
            self.selected = item.package
            self.page = "details"
            self.show_details()
            self.update_pages()
        else:
            self.start(item.package, None)

    def focus_list(self) -> None:
        row = self.listbox.get_selected_row() or self.listbox.get_row_at_index(0)
        if row is not None:
            self.listbox.select_row(row)
            row.grab_focus()

    def save_app_setting(self, pkg: str, **changes) -> bool:
        """Per app, for every start of it (also from its menu entry)."""
        try:
            save_settings(self.paths.settings(), load_settings(self.paths.settings()).with_app(pkg, **changes))
        except OSError as e:
            self.alert(_("Could not save the setting"), describe_error(e))
            return False
        return True

    def show_package(self, pkg: str) -> None:
        """The details of one app (also before the list is read: it is kept selected)."""
        self.selected = pkg
        self.search.set_text("")
        if self.narrow:
            self.page = "details"
        if self.rows:                               # else the list, when read, keeps it selected
            self.show_list()

    def set_sort(self, key: str) -> None:
        self.sort = key
        self.show_list()

    def on_key(self, _ctl, keyval: int, _code: int, state: Gdk.ModifierType) -> bool:
        focus = self.get_focus()
        in_search = focus is not None and (focus is self.search or focus.is_ancestor(self.search))
        name = Gdk.keyval_name(keyval) or ""
        action = key_action(name, bool(state & Gdk.ModifierType.CONTROL_MASK), in_search)
        if action == "search":
            self.search.grab_focus()
        elif action == "to-list":
            self.focus_list()
        elif action == "start" and self.selected in self.rows and isinstance(focus, Gtk.ListBoxRow):
            self.start(self.selected, None)
        elif action == "uninstall" and self.selected in self.rows:
            self.ask_uninstall(self.selected)
        elif action == "back" and self.narrow and self.page == "details":
            self.go_back()
        else:
            return False
        return True

    # -- details -------------------------------------------------------------------------------------------
    def show_details(self) -> None:
        focus = self.get_focus()
        refocus = focus is None or focus.is_ancestor(self.details)
        if refocus:
            self.set_focus(None)                    # never leave the focus on a widget that goes away
        self.start_button = None
        self.status_value = None
        while (child := self.details.get_first_child()) is not None:
            self.details.remove(child)
        r = self.rows.get(self.selected or "")
        if r is None:
            if not self.all_rows and not self.pending:
                self.details.append(self.welcome)
            return
        target = GLib.Variant("s", r.package)
        app = load_settings(self.paths.settings()).app(r.package)

        head = Gtk.Box(spacing=20)
        head.append(app_image(r, 96))
        names = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=4, valign=Gtk.Align.CENTER)
        self.details_title = label(r.label, "app-name", wrap=True, max_width_chars=TEXT_CHARS)
        names.append(self.details_title)
        names.append(label(r.package, "dim-label", selectable=True, wrap=True, focusable=False))
        head.append(names)
        self.details.append(head)

        # one row: Start, Delete data, Uninstall, a note while Debug is on
        if r.package in self.starting:              # until the app's first window is there (or it ended)
            start = Gtk.Button(sensitive=False, child=Gtk.Box(spacing=8, halign=Gtk.Align.CENTER))
            self.start_spinner = Gtk.Spinner(spinning=True)
            start.get_child().append(self.start_spinner)
            start.get_child().append(Gtk.Label(label=_("Starting…")))
        elif r.package not in self.jobs:            # the rebuild after an update does not hold the start back (it goes first)
            start = Gtk.Button(label=_("Start"), action_name="win.start", action_target=target)
        else:                                       # locked while it is deleted or uninstalled (an action would free it)
            start = Gtk.Button(label=_("Start"), sensitive=False)
        start.add_css_class("suggested-action")         # the main action in the theme's accent (KDE/GNOME)
        self.start_button = start
        uninstall = Gtk.Button(label=_("Uninstall…"), action_name="win.uninstall", action_target=target)
        uninstall.add_css_class("danger-text")         # calm until the question, which is red
        # a visible note instead of a dot: Debug makes the app slower and the archive grows
        self.debug_badge = label(_("Debug is on"), "caption", "accent", valign=Gtk.Align.CENTER,
                                 visible=app.debug or app.debug_full)
        # one font for all, only the theme draws them; they flow onto a second line where the window is too narrow
        # for one (a phone, long translations)
        actions = Gtk.FlowBox(selection_mode=Gtk.SelectionMode.NONE, column_spacing=8, row_spacing=8,
                              max_children_per_line=4, halign=Gtk.Align.START, focusable=False)
        actions.add_css_class("actions")
        for w in (start, Gtk.Button(label=_("Delete data…"), action_name="win.clear-data", action_target=target),
                  uninstall, self.debug_badge):
            actions.append(w)
            w.get_parent().set_focusable(False)         # Tab reaches the buttons, not their cells
        # a hidden badge takes no cell
        self.debug_badge.bind_property("visible", self.debug_badge.get_parent(), "visible",
                                       GObject.BindingFlags.SYNC_CREATE)
        self.details.append(actions)

        try:
            native = splits.abis(splits.collect([self.paths.apk(r.package), *self.paths.installed_splits(r.package)]))
            arch_text = splits.architecture(native)
        except (StarterError, OSError):
            arch_text = "–"
        facts = Gtk.Grid(column_spacing=24, row_spacing=8, margin_top=14, margin_bottom=14, margin_start=18,
                         margin_end=18)
        lines = ((_("Version"), r.version or "–"),
                 (_("Target SDK"), str(r.target_sdk) if r.target_sdk else "–"),
                 (_("Architecture"), arch_text),
                 (_("Installed"), when(r.installed)),
                 (_("Last started"), when(r.started)),
                 (_("Data"), GLib.format_size(r.size) if r.size else _("no data")),
                 (_("Status"), self.status_text(r)))
        for i, (key, value) in enumerate(lines):
            facts.attach(label(key, "dim-label", wrap=True), 0, i, 1, 1)     # two lines rather than too wide
            value_label = label(value, wrap=True, selectable=True, hexpand=True, focusable=False)
            facts.attach(value_label, 1, i, 1, 1)
        self.status_value = value_label
        self.details.append(Gtk.Frame(child=facts))
        self.details.append(self.make_sections(r, app))
        if refocus and (not self.narrow or self.page == "details"):
            start.grab_focus()                      # not the name (a focused label shows all of it selected)

    def make_sections(self, r: AppRow, app) -> Gtk.Box:
        """The sections of the app info, all visible: permissions, appearance (window bar, Android version, mouse as touch),
        Aurora's updates, advanced (Debug, recordings); everything remembered per app.

        The window bar is a group of option buttons, not a drop-down: the page keeps one size and nothing in it
        opens over the rest."""
        box = Gtk.Box(orientation=Gtk.Orientation.VERTICAL, spacing=8)
        self.sections = box
        # the dangerous permissions of the manifest, by group: off = ATL answers «denied» (default: all on)
        self.permission_switches = {}
        try:
            asked = cached_apk_info(self.paths, self.paths.apk(r.package), self.lang, read_apk_info).permissions
        except (StarterError, OSError):
            asked = ()
        keys = permissions.groups(asked)
        if keys:
            box.append(label(_("Permissions"), "section-title"))

        def switched(sw: Gtk.Switch, _param, pkg=r.package, key="") -> None:
            denied = set(load_settings(self.paths.settings()).app(pkg).denied)
            denied = denied - {key} if sw.get_active() else denied | {key}
            self.save_app_setting(pkg, denied=tuple(k for k, _l, _p in permissions.GROUPS if k in denied))
        for key in keys:
            row = Gtk.Box(spacing=12)
            row.append(label(_(permissions.LABELS[key]), hexpand=True))
            sw = Gtk.Switch(active=key not in app.denied, valign=Gtk.Align.CENTER)
            sw.connect("notify::active", switched, r.package, key)
            row.append(sw)
            box.append(row)
            self.permission_switches[key] = sw
        if keys:
            box.append(Gtk.Separator(margin_top=4))
        # the menu entry: none is fine (not wanted when installing), added or removed here; shown once the portal
        # has said whether there is one (not at all without the portal)
        menu_parts = (label(_("Menu entry"), "section-title", visible=False),
                      Gtk.Button(halign=Gtk.Align.START, visible=False), Gtk.Separator(margin_top=4, visible=False))
        menu_button = menu_parts[1]
        self.menu_entry_button = menu_button
        for w in menu_parts:
            box.append(w)

        def menu_state(there: bool | None) -> None:
            if there is None or self.menu_entry_button is not menu_button:     # no portal, or another app shown
                return
            menu_button.set_label(_("Remove from menu") if there else _("Add to menu"))
            menu_button.connect("clicked", lambda _b, pkg=r.package: self.change_menu_entry(pkg, remove=there))
            for w in menu_parts:
                w.set_visible(True)
        self.background(lambda pkg=r.package: has_menu_entry(pkg), menu_state, None, job=False)
        box.append(label(_("Appearance"), "section-title"))
        box.append(label(_("Window bar"), "dim-label"))
        names_ = {"atl": _("With back button"), "system": _("From the system"),
                  "system-navigation": _("From the system + navigation bar")}
        choice: dict[str, Gtk.CheckButton] = {}
        for key in TITLEBARS:                       # with back button (the default), from the system, + navigation
            b = Gtk.CheckButton(label=names_[key], active=key == app.titlebar,
                                group=next(iter(choice.values()), None))
            b.connect("toggled", lambda b, p=r.package, k=key: b.get_active() and self.save_app_setting(p, titlebar=k))
            choice[key] = b
            box.append(b)
        box.append(label(_("Android version"), "dim-label", margin_top=4))
        sdk_choice: dict[int | None, Gtk.CheckButton] = {}
        for key in (None, *SDK_CHOICES):            # the app's target SDK (the default), or a fixed level
            b = Gtk.CheckButton(label=_("Standard (target SDK)") if key is None else str(key), active=key == app.sdk,
                                group=next(iter(sdk_choice.values()), None))
            b.connect("toggled", lambda b, p=r.package, k=key: b.get_active() and self.save_app_setting(p, sdk=k))
            sdk_choice[key] = b
            box.append(b)
        self.sdk_choice = sdk_choice
        # the left mouse button as a finger on a touchscreen, for games that only take touches (off by default)
        box.append(label(_("Input"), "dim-label", margin_top=4))
        row = Gtk.Box(spacing=12)
        row.append(label(_("Mouse as touch"), hexpand=True))
        touch = Gtk.Switch(active=app.mouse_as_touch, valign=Gtk.Align.CENTER,
                           tooltip_text=_("The left mouse button acts as a finger, for games that ignore the mouse"))
        touch.connect("notify::active", lambda sw, _p, p=r.package: self.save_app_setting(p, mouse_as_touch=sw.get_active()))
        row.append(touch)
        box.append(row)
        self.aurora_updates_check = None
        if r.package == aurora.PACKAGE:             # Aurora Store: tell its updates (off by default)
            updates = Gtk.CheckButton(label=_("Report updates"), active=load_settings(self.paths.settings()).aurora_updates)

            def updates_toggled(b: Gtk.CheckButton) -> None:
                try:
                    save_settings(self.paths.settings(), dataclasses.replace(load_settings(self.paths.settings()),
                                                                             aurora_updates=b.get_active()))
                except OSError as e:
                    self.alert(_("Could not save the setting"), describe_error(e))
                    return
                if b.get_active():
                    self.check_updates()
            updates.connect("toggled", updates_toggled)
            box.append(Gtk.Separator(margin_top=4))
            box.append(label(_("Updates"), "section-title"))
            box.append(updates)
            self.aurora_updates_check = updates

        box.append(Gtk.Separator(margin_top=4))
        box.append(label(_("Advanced"), "section-title"))
        debug = Gtk.CheckButton(label=_("Debug"), active=app.debug and not app.debug_full)
        debug_full = Gtk.CheckButton(label=_("Debug full"), active=app.debug_full,
                                     tooltip_text=_("The archive contains everything in plain text, also passwords "
                                                    "and personal data – do not pass it on"))

        def debug_toggled(b: Gtk.CheckButton, pkg=r.package) -> None:
            """Remembered per app, for every start (also from its menu entry) until it is unticked. The two
            levels exclude each other."""
            full = b is debug_full
            if b.get_active():
                (debug if full else debug_full).set_active(False)
            now = load_settings(self.paths.settings()).app(pkg)
            want = {"debug_full": debug_full.get_active(), "debug": debug.get_active()}
            if (now.debug_full, now.debug) != (want["debug_full"], want["debug"]):
                self.save_app_setting(pkg, **want)
            on = debug.get_active() or debug_full.get_active()
            self.debug_badge.set_visible(on)
        debug.connect("toggled", debug_toggled)
        debug_full.connect("toggled", debug_toggled)
        self.debug_check, self.debug_full_check, self.titlebar_choice = debug, debug_full, choice
        for w in (debug, debug_full):
            box.append(w)
        box.append(label(_("While Debug is on, the app runs more slowly."), "dim-label", wrap=True,
                         max_width_chars=TEXT_CHARS))

        recs = diag.recordings(self.paths, r.package)
        debugs = [rec for rec in recs if rec.kind == "debug"]       # the plain logs are in the folder only
        self.recordings_shown = len(debugs[:RECORDINGS_SHOWN])
        if recs:
            if debugs:
                box.append(label(_("Recordings"), "dim-label", margin_top=4))
            for rec in debugs[:RECORDINGS_SHOWN]:
                box.append(label(f"{rec.started:%Y-%m-%d %H:%M} · {_('Debug full') if rec.full else _('Debug')}"))
            box.append(Gtk.Button(label=_("Open log folder"), action_name="win.open-logs",
                                  action_target=GLib.Variant("s", r.package), halign=Gtk.Align.START))
        return box

    # -- actions -------------------------------------------------------------------------------------------
    def start(self, pkg: str, level: str | None) -> None:
        """level None: as from the menu entry (Debug if it is ticked for the app), or "debug" / "debug-full"."""
        label_ = self.rows[pkg].label if pkg in self.rows else pkg
        if pkg in self.jobs or pkg in self.starting:
            return                                  # being deleted or uninstalled, or just started
        before = {rec.path for rec in diag.recordings(self.paths, pkg)}
        ready = self.paths.data(pkg) / READY_FILE
        ready.unlink(missing_ok=True)
        try:
            launcher = Gio.SubprocessLauncher.new(Gio.SubprocessFlags.NONE)
            launcher.setenv("APK_STARTER_FROM_WINDOW", "1", True)   # this window says a crash itself (crashed())
            launcher.setenv("ATL_READY_FILE", str(ready), True)     # ATL creates it when its window is on screen
            token = self.activation_token()
            if token:                               # the app's first window takes it (GTK reads it at startup)
                launcher.setenv("XDG_ACTIVATION_TOKEN", token, True)
                launcher.setenv("DESKTOP_STARTUP_ID", token, True)
            proc = launcher.spawnv(start_argv(self.launcher, pkg, level))
        except GLib.Error as e:
            self.alert(_("Cannot start {app}").format(app=label_), e.message)
            return
        self.set_starting(pkg, True)
        waited = [0]

        def poll() -> bool:                         # the first window; the end of the process stops it too
            waited[0] += 1
            if pkg not in self.starting:
                return False
            if ready.exists() or waited[0] * READY_POLL_MS >= START_TIMEOUT_S * 1000:
                ready.unlink(missing_ok=True)
                self.set_starting(pkg, False)
                return False
            return True
        GLib.timeout_add(READY_POLL_MS, poll)

        def ended(p: Gio.Subprocess, res) -> None:
            p.wait_finish(res)
            ready.unlink(missing_ok=True)
            self.set_starting(pkg, False)
            exited = p.get_if_exited()
            meaning = crash_meaning(exited, p.get_exit_status() if exited else p.get_term_sig())
            if meaning is not None:
                new = [rec for rec in diag.recordings(self.paths, pkg) if rec.path not in before]
                self.crashed(label_, meaning, new[0].path if new else None)
            if pkg in self.rows:
                self.refresh()                      # «last started», recordings
        proc.wait_async(None, ended)

    def activation_token(self) -> str | None:
        """A token of the desktop for the app's first window (xdg-activation / startup notification), so that the
        desktop's launch feedback ends when the window is there."""
        try:
            context = self.get_display().get_app_launch_context()
            return context.get_startup_notify_id(None, []) or None
        except (GLib.Error, TypeError, AttributeError):
            return None

    def set_starting(self, pkg: str, on: bool) -> None:
        """The Start button of an app shows «Starting…» (with a spinner) while it is in `starting`."""
        if on == (pkg in self.starting):
            return
        self.starting.add(pkg) if on else self.starting.discard(pkg)
        if self.selected == pkg and pkg in self.rows:
            self.show_details()

    def crashed(self, label_: str, meaning: str, recording: Path | None) -> None:
        """A real crash, not a normal end (exit 0, SIGTERM): what it means; atl-doctor reads the recordings.
        «Open log folder» shows the recording of this start."""
        Dialog(self, _("{app} ended unexpectedly.").format(app=label_), "",
               [("close", _("Close")), ("logs", _("Open log folder"))],
               lambda resp: self.open_logs(recording) if resp == "logs" else None,
               extra=label(meaning, "dim-label", "caption", wrap=True, max_width_chars=56), successor=label_).present()

    def open_logs(self, select: Path | None = None) -> None:
        """The log folder; with `select` the file manager shows that recording marked."""
        folder = self.paths.logs_dir()
        try:
            folder.mkdir(parents=True, exist_ok=True)
        except OSError as e:
            self.alert(_("Cannot open the log folder"), describe_error(e))
            return
        marked = select is not None and select.exists()
        launcher = Gtk.FileLauncher.new(Gio.File.new_for_path(str(select if marked else folder)))

        def opened(lnc: Gtk.FileLauncher, res) -> None:
            try:
                lnc.open_containing_folder_finish(res) if marked else lnc.launch_finish(res)
            except GLib.Error as e:
                self.alert(_("Cannot open the log folder"), f"{folder}: {e.message}")
        (launcher.open_containing_folder if marked else launcher.launch)(self, None, opened)

    def choose_apk(self) -> None:
        apks = Gtk.FileFilter(name=_("Android apps"))
        for suffix in ("apk", "apks", "xapk"):
            apks.add_suffix(suffix)
        apks.add_mime_type(APK_MIME)
        filters = Gio.ListStore.new(Gtk.FileFilter)
        filters.append(apks)
        dialog = Gtk.FileDialog(title=_("Install APK"), filters=filters, default_filter=apks)

        def chosen(d: Gtk.FileDialog, res) -> None:
            try:
                files = d.open_multiple_finish(res)
            except GLib.Error:                      # cancelled
                return
            self.install_dropped([f.get_path() for f in files if f.get_path()])
        dialog.open_multiple(self, None, chosen)    # several files: a split APK (base and its parts)

    def on_drop(self, _target, files, _x, _y) -> bool:
        self.drop_zone.set_reveal_child(False)
        paths = [f.get_path() for f in files.get_files() if f.get_path()]
        self.install_dropped(paths)
        return bool(paths)

    def install_dropped(self, names: list[str]) -> None:
        """One install per app: the parts of a split APK together, other APKs each on their own."""
        for group in group_parts([Path(n) for n in names]):
            self.install(group)

    def install(self, files: Path | list[Path]) -> None:
        files = [files] if isinstance(files, Path) else files
        warnings: list[str] = []
        name = files[0].name

        def done(info) -> None:
            new = info.package not in self.rows
            self.selected = info.package
            self.search.set_text("")
            if warnings:
                self.alert(_("{app} installed").format(app=info.label), "\n".join(warnings))
            if new and wants_microg(self.paths, info):      # asked once: when the app is new, not on updates
                self.ask_setup_microg(_("This app uses Google services. Set up microG?"), _("Not now"))
        progress, end = self.begin(name, _("Installing…"))
        self.background(lambda: installed(lambda: install_files(self.paths, files, self.lang, self.env, progress,
                                                               warnings.append), warnings),
                        done, _("Cannot install {file}").format(file=name), end=end)

    def get_apps(self) -> None:
        """Aurora Store: started when it is installed, else set up (asked first) and then started."""
        if self.paths.meta(aurora.PACKAGE).is_file():
            self.start(aurora.PACKAGE, None)
        else:
            self.ask_setup_aurora()

    def ask_setup_aurora(self) -> None:
        def setup() -> None:
            warnings: list[str] = []

            def done(info) -> None:
                self.selected = info.package
                self.search.set_text("")
                if warnings:
                    self.alert(_("{app} installed").format(app=info.label), "\n".join(warnings))
                self.start(info.package, None)
            progress, end = self.begin("Aurora Store", _("Downloading Aurora Store from F-Droid…"))
            self.background(lambda: installed(lambda: aurora.setup(self.paths, self.env, progress, warnings.append),
                                              warnings), done,
                            _("Cannot set up Aurora Store"), end=end)
        Dialog(self, _("Set up Aurora Store?"),
               _("Free apps from Google Play. Downloaded from F-Droid and checked.\n\n"
                 "Sign in anonymously: Google can block your own account."),
               [("cancel", _("Cancel")), ("ok", _("Set up"))],
               lambda resp: setup() if resp == "ok" else None).present()

    def setup_microg(self) -> None:
        warnings: list[str] = []

        def done(info) -> None:
            self.selected = info.package
            self.search.set_text("")
            self.alert(_("microG is set up"), "\n".join(warnings + [microg_hint()]))
        progress, end = self.begin("microG", _("Downloading microG…"))
        self.background(lambda: installed(lambda: setup_microg(self.paths, self.lang, self.env, progress,
                                                               warnings.append), warnings),
                        done, _("Cannot set up microG"), end=end)

    def ask_setup_microg(self, heading: str | None = None, cancel: str | None = None) -> None:
        """From the menu, or offered after installing an app that uses Google services (heading, cancel)."""
        Dialog(self, heading or _("Set up microG?"),
               _("Google services for apps (push messages, sign-in). Downloaded from the official microG "
                 "repository and checked."),
               [("cancel", cancel or _("Cancel")), ("ok", _("Set up"))],
               lambda resp: self.setup_microg() if resp == "ok" else None).present()

    def _confirm(self, heading: str, body: str, verb: str, then: Callable[[], None],
                 extra: Gtk.Widget | None = None) -> None:
        Dialog(self, heading, body, [("cancel", _("Cancel")), ("ok", verb)],
               lambda resp: then() if resp == "ok" else None, extra=extra, destructive="ok").present()

    def ask_clear_data(self, pkg: str) -> None:
        label_ = self.rows[pkg].label if pkg in self.rows else pkg
        self._confirm(_("Delete the data of {app}?").format(app=label_),
                      _("The app stays installed. Its settings, accounts and files are deleted. "
                        "Close the app first."), _("Delete Data"),
                      lambda: self.run_for(pkg, _("Deleting data…"), lambda: clear_data(self.paths, pkg), None,
                                           _("Cannot delete the data of {app}").format(app=label_)))

    def change_menu_entry(self, pkg: str, remove: bool) -> None:
        """No question first: the app stays installed and its entry can be added again."""
        label_ = self.rows[pkg].label if pkg in self.rows else pkg
        work = (lambda: remove_menu_entry(pkg)) if remove else (lambda: add_menu_entry(self.paths, pkg, self.lang))
        self.run_for(pkg, _("Updating the menu entry…"), work, lambda _r: self.show_details(),
                     _("Cannot change the menu entry of {app}").format(app=label_))

    def ask_uninstall(self, pkg: str) -> None:
        label_ = self.rows[pkg].label if pkg in self.rows else pkg
        purge = Gtk.CheckButton(label=_("Also delete app data"))

        def removed(warnings: list[str]) -> None:
            if self.selected == pkg:
                self.selected = None
                self.page = "list"
            if warnings:
                self.alert(_("{app} uninstalled").format(app=label_), "\n".join(warnings))
        self._confirm(_("Uninstall {app}?").format(app=label_),
                      _("The app and its menu entry are removed. Close the app first."), _("Uninstall"),
                      lambda: self.run_for(pkg, _("Uninstalling…"),
                                           lambda: remove_app(self.paths, pkg, purge.get_active()), removed,
                                           _("Cannot uninstall {app}").format(app=label_)),
                      extra=purge)


def installed(work: Callable[[], object], warnings: list[str]) -> object:
    """An app whose menu entry alone failed is installed: a warning, not «Cannot install»."""
    try:
        return work()
    except NoMenuEntry as e:
        warnings.append(str(e))
        return e.info


class ThemeWatcher:
    """The look of the desktop, followed live: the system's GTK theme and configuration (Spec 14, files) and colour
    scheme, accent and font from the settings portal (Spec 13)."""

    def __init__(self, display: Gdk.Display, env: Mapping[str, str] | None = None):
        self.display = display
        self.env = dict(os.environ if env is None else env)
        self.config_dir = theme.host_config_dir(self.env)
        self.css = Gtk.CssProvider()
        Gtk.StyleContext.add_provider_for_display(display, self.css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION + 1)
        self.user_css = Gtk.CssProvider()               # the host's gtk.css, as GTK loads it outside the sandbox
        Gtk.StyleContext.add_provider_for_display(display, self.user_css, Gtk.STYLE_PROVIDER_PRIORITY_USER)
        self.system = theme.SystemTheme()
        self.values: dict[tuple[str, str], object] = {}
        self.proxy = None
        self.monitors = []
        self.reload_source = 0
        try:
            monitor = Gio.File.new_for_path(str(self.config_dir / "gtk-4.0")).monitor_directory(
                Gio.FileMonitorFlags.WATCH_MOVES, None)
            monitor.connect("changed", self.on_file_changed)
            self.monitors.append(monitor)
        except GLib.Error:
            pass
        try:
            self.proxy = Gio.DBusProxy.new_for_bus_sync(
                Gio.BusType.SESSION,
                Gio.DBusProxyFlags.DO_NOT_AUTO_START_AT_CONSTRUCTION | Gio.DBusProxyFlags.DO_NOT_LOAD_PROPERTIES, None,
                "org.freedesktop.portal.Desktop", "/org/freedesktop/portal/desktop",
                "org.freedesktop.portal.Settings", None)
            all_ = self.proxy.call_sync("ReadAll", GLib.Variant("(as)", (list(theme.NAMESPACES),)),
                                        Gio.DBusCallFlags.NONE, 2000, None).unpack()[0]
            self.values = {(ns, k): v for ns, keys in all_.items() for k, v in keys.items()}
            self.proxy.connect("g-signal", self.on_signal)
        except GLib.Error:
            pass                                    # no portal: GTK's own defaults
        self.load_system()
        self.apply()
        # GTK also takes the icon theme from the settings portal (org.gnome.desktop.interface), maybe one that is
        # not in the sandbox (KDE: breeze): keep an installed one
        Gtk.Settings.get_for_display(display).connect("notify::gtk-icon-theme-name", self.on_icon_theme)
        self.on_icon_theme()

    def on_icon_theme(self, *_args) -> None:
        settings = Gtk.Settings.get_for_display(self.display)
        if not theme.icon_theme_available(settings.props.gtk_icon_theme_name, theme.icon_theme_dirs(os.environ)):
            settings.props.gtk_icon_theme_name = "Adwaita"

    def on_signal(self, _proxy, _sender, name: str, params: GLib.Variant) -> None:
        if name == "SettingChanged":
            ns, key, value = params.unpack()
            self.values[(ns, key)] = value
            self.apply()

    def on_file_changed(self, _monitor, _file, _other, event: Gio.FileMonitorEvent) -> None:
        """The desktop writes several files for one change: apply them together."""
        if event == Gio.FileMonitorEvent.ATTRIBUTE_CHANGED:
            return
        if self.reload_source:
            GLib.source_remove(self.reload_source)
        self.reload_source = GLib.timeout_add(200, self.reload)

    def reload(self) -> bool:
        self.reload_source = 0
        self.load_system()
        self.apply()
        return False

    def load_system(self) -> None:
        # where GTK in this process looks for themes (the sandbox's own folders)
        self.system = theme.read_system(self.config_dir, theme.theme_dirs(os.environ))
        settings = Gtk.Settings.get_for_display(self.display)
        for prop, value in (("gtk-theme-name", self.system.theme_name), ("gtk-icon-theme-name", self.system.icon_theme),
                            ("gtk-cursor-theme-name", self.system.cursor_theme),
                            ("gtk-cursor-theme-size", self.system.cursor_size)):
            if value is None or (prop == "gtk-theme-name" and not self.system.found):
                continue
            if prop == "gtk-icon-theme-name" and not theme.icon_theme_available(value, theme.icon_theme_dirs(os.environ)):
                continue                            # not installed for the runtime: Adwaita's icons stay
            settings.set_property(prop, value)
        if self.system.gtk_css:
            self.user_css.load_from_path(str(self.system.gtk_css))
        else:
            self.user_css.load_from_string("")

    def apply(self, t: theme.Theme | None = None) -> None:
        t = t or theme.from_settings(self.values)
        settings = Gtk.Settings.get_for_display(self.display)
        if settings.find_property("gtk-interface-color-scheme") is not None:     # GTK 4.20+
            scheme = {True: Gtk.InterfaceColorScheme.DARK, False: Gtk.InterfaceColorScheme.LIGHT}
            settings.set_property("gtk-interface-color-scheme",
                                  scheme.get(t.dark, Gtk.InterfaceColorScheme.DEFAULT))
        else:
            settings.set_property("gtk-application-prefer-dark-theme", bool(t.dark))
        font = self.system.font or t.font
        if font:
            settings.set_property("gtk-font-name", font)
        self.css.load_from_string(theme.window_css(t, self.system.found, theme.is_kde(os.environ)))


def install_styles(display: Gdk.Display) -> None:
    css = Gtk.CssProvider()
    css.load_from_string(CSS)
    Gtk.StyleContext.add_provider_for_display(display, css, Gtk.STYLE_PROVIDER_PRIORITY_APPLICATION)


def default_launcher() -> list[str]:
    """How to start an app: run this very program again (`/app/bin/apk-starter` inside the Flatpak)."""
    return [sys.executable, os.path.realpath(sys.argv[0])]


def make_app() -> Gtk.Application:
    """The window's application, one per session. A running app (ATL) owns the Flatpak's bus name for notification
    clicks and lets it be replaced: the window takes it over (REPLACE), the app queues and gets it back. The window
    itself cannot be replaced: a second start goes to it."""
    return Gtk.Application(application_id=ENTRY_PREFIX,     # a test build's window beside the one of stable
                           flags=Gio.ApplicationFlags.REPLACE)


def run(paths: Paths, env: Mapping[str, str], launcher: list[str] | None = None, show: str | None = None,
        setup_microg: bool = False) -> int:
    """show: open the details of this app (an app's «App info», Settings.ACTION_APPLICATION_DETAILS_SETTINGS);
    a window that is open already shows them. setup_microg: set microG up there (the user said yes to it after
    installing an app from an app store)."""
    app = make_app()
    lang = lang_from_env(env)

    def startup(_a: Gtk.Application) -> None:
        display = Gdk.Display.get_default()
        install_styles(display)
        app.theme = ThemeWatcher(display, env)

    def window(a: Gtk.Application) -> "Window":
        win = a.get_active_window() or next((w for w in a.get_windows() if isinstance(w, Window)), None)
        return win or Window(a, paths, lang, launcher or default_launcher(), env)

    def activate(a: Gtk.Application) -> None:
        win = window(a)
        win.present()
        if notice := native_notice(paths, env):
            win.alert(_("Without a sandbox"), notice)

    def show_app(_action, value: GLib.Variant) -> None:
        win = window(app)
        win.show_package(value.get_string())
        win.present()
    action = Gio.SimpleAction.new("show", GLib.VariantType.new("s"))
    action.connect("activate", show_app)
    app.add_action(action)

    def setup_microg_now(*_a) -> None:
        win = window(app)
        win.setup_microg()
        win.present()
    microg_action = Gio.SimpleAction.new("setup-microg", None)
    microg_action.connect("activate", setup_microg_now)
    app.add_action(microg_action)
    app.connect("startup", startup)
    app.connect("activate", activate)
    if show or setup_microg:
        app.register(None)
        if show:            # in the window that runs already, if there is one
            app.activate_action("show", GLib.Variant("s", show))
        else:
            app.activate_action("setup-microg", None)
        if app.get_is_remote():
            return 0
    return app.run([sys.argv[0]])
