"""A native build (native/, no Flatpak): menu entries written by the starter itself, the one-time sandbox notice."""
import os
from pathlib import Path
from apk_starter.cli import native_notice
from apk_starter.paths import Paths
from apk_starter.portal import install_launcher, launcher_entry, uninstall_launcher


def _native(monkeypatch, tmp_path, prefix: str):
    monkeypatch.setenv("APK_STARTER_MENU_DIR", str(tmp_path / "applications"))
    monkeypatch.setenv("APK_STARTER_PREFIX", prefix)
    monkeypatch.setenv("XDG_DATA_HOME", str(tmp_path / "data"))
    monkeypatch.setenv("DBUS_SESSION_BUS_ADDRESS", "unix:path=/nonexistent")    # the portal is never asked


def test_menu_entry_without_portal(monkeypatch, tmp_path):
    _native(monkeypatch, tmp_path, "/opt/apk starter")
    install_launcher("org.x.y", "Demo", b"\x89PNG", mime_types=["x-scheme-handler/demo"])
    entry = tmp_path / "applications/io.github.Jimbambuli.ApkStarter.org.x.y.desktop"
    icon = tmp_path / "data/menu-icons/io.github.Jimbambuli.ApkStarter.org.x.y"
    text = entry.read_text()
    assert 'Exec="/opt/apk starter/bin/apk-starter" --uri %u org.x.y\n' in text
    assert f"Icon={icon}\n" in text and icon.read_bytes() == b"\x89PNG"
    assert launcher_entry("org.x.y") == text
    uninstall_launcher("org.x.y")
    assert not entry.exists() and not icon.exists()
    assert launcher_entry("org.x.y") is None
    uninstall_launcher("org.x.y")                   # gone already: no error


def test_exec_quoting(monkeypatch, tmp_path):
    _native(monkeypatch, tmp_path, '/o/a"b$c\\d%e')
    install_launcher("org.x.y", "Demo", b"")
    assert 'Exec="/o/a\\\\"b\\\\$c\\\\\\\\d%%e/bin/apk-starter" org.x.y\n' in launcher_entry("org.x.y")


def test_notice_once_and_only_native(tmp_path):
    paths = Paths(data_home=tmp_path / "d", cache_home=tmp_path / "c", prefix=tmp_path / "p")
    assert native_notice(paths, {}) is None
    assert "without a sandbox" in native_notice(paths, {"APK_STARTER_NATIVE": "1"})
    assert native_notice(paths, {"APK_STARTER_NATIVE": "1"}) is None


def test_starter_entry_exec_quoted():
    """native/build.py: the starter's own menu entry, a prefix with a space quoted like the apps' entries."""
    import importlib.util
    from pathlib import Path
    spec = importlib.util.spec_from_file_location("native_build", Path(__file__).parent.parent / "native/build.py")
    build = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(build)
    assert build.desktop_exec_arg("/opt/apk starter/bin/apk-starter") == '"/opt/apk starter/bin/apk-starter"'
    assert build.desktop_exec_arg('/o/a"b$c\\d%e') == '"/o/a\\\\"b\\\\$c\\\\\\\\d%%e"'


def test_appimage_program(monkeypatch, tmp_path):
    """An AppImage: menu entries and ATL's call-backs run the AppImage file, not a file below its mount point."""
    _native(monkeypatch, tmp_path, "/tmp/.mount_APKxyz/usr/lib/apk-starter")
    monkeypatch.setenv("APK_STARTER_PROGRAM", "/home/u/Apps/APK Starter.AppImage")
    install_launcher("org.x.y", "Demo", b"")
    assert 'Exec="/home/u/Apps/APK Starter.AppImage" org.x.y\n' in launcher_entry("org.x.y")
    assert Paths.from_env({"APK_STARTER_PROGRAM": "/a/b.AppImage"}).program().as_posix() == "/a/b.AppImage"
    assert Paths.from_env({"APK_STARTER_PREFIX": "/p"}).program().as_posix() == "/p/bin/apk-starter"


def test_appimage_entry_names_differ_from_the_flatpak(tmp_path):
    """APK_STARTER_ENTRY_SUFFIX (set by the AppImage) gives its own entry, icon and window ids; without it the ids are the Flatpak's."""
    import subprocess, sys
    code = ("import os; from apk_starter.portal import desktop_file_id, desktop_entry; from apk_starter.cli import _desktop_id;"
            "print(desktop_file_id('org.x.y'), _desktop_id('org.x.y')); print(desktop_entry('org.x.y', 'D'))")
    def run(**extra):
        env = {**os.environ, **extra, "PYTHONPATH": str(Path(__file__).parent.parent / "src")}
        if not extra:
            env.pop("APK_STARTER_ENTRY_SUFFIX", None)
        return subprocess.run([sys.executable, "-c", code], env=env, capture_output=True, text=True, check=True).stdout
    own = run(APK_STARTER_ENTRY_SUFFIX="AppImage")
    assert own.startswith("io.github.Jimbambuli.ApkStarter.AppImage.org.x.y.desktop io.github.Jimbambuli.ApkStarter.AppImage.org.x.y.desktop")
    assert "StartupWMClass=io.github.Jimbambuli.ApkStarter.AppImage.org.x.y\n" in own
    assert run().startswith("io.github.Jimbambuli.ApkStarter.org.x.y.desktop ")
    assert run(APK_STARTER_ENTRY_SUFFIX="../x").startswith("io.github.Jimbambuli.ApkStarter.org.x.y.desktop ")
