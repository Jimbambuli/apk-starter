from pathlib import Path

import pytest

from apk_starter.apkinfo import ApkInfo
from apk_starter.errors import UsageError
from apk_starter.settings import Settings, save_settings
from apk_starter.launch import (build_command, build_env, parse_size, prepare_apk, remember_size,
                                remembered_size, sdk_for)
from apk_starter.paths import Paths

P = Paths(Path("/nonexistent"), Path("/nonexistent"), Path("/app"))


def info(path=Path("/x/a.apk"), target_sdk=34):
    return ApkInfo(path, "org.example.demo", "Demo", "1.2", 7, 21, target_sdk, None)


def test_sdk_default_clamped_and_override():
    assert sdk_for(info(target_sdk=36), None) == 36
    assert sdk_for(info(target_sdk=40), None) == 36         # above ATL's maximum
    assert sdk_for(info(target_sdk=28), None) == 28
    assert sdk_for(info(target_sdk=10), None) == 21         # not below the floor
    assert sdk_for(info(target_sdk=None), None) == 36       # unknown: ATL's maximum
    m = ApkInfo(Path("/x/a.apk"), "org.example.demo", "Demo", "1.2", 7, 30, 28, None)
    assert sdk_for(m, None) == 30                           # not below the app's minSdk
    assert sdk_for(info(target_sdk=35), 34) == 34           # the override wins
    assert sdk_for(info(target_sdk=None), 35) == 35


@pytest.mark.parametrize("bad", ["1200", "0x0", "12x10", "1200x850x1", "abc"])
def test_parse_size_rejects(bad):
    with pytest.raises(UsageError):
        parse_size(bad)


def test_size_is_remembered(tmp_path):
    p = Paths(tmp_path / "d", tmp_path / "c", tmp_path / "p")
    assert remembered_size(p, "org.example.demo") is None
    remember_size(p, "org.example.demo", (800, 600))
    assert remembered_size(p, "org.example.demo") == (800, 600)
    (p.data("org.example.demo") / "apk-starter.json").write_text("{kaputt")
    assert remembered_size(p, "org.example.demo") is None


def test_same_package_same_data_dir_regardless_of_filename(tmp_path):
    p = Paths(tmp_path / "d", tmp_path / "c", tmp_path / "p")
    a = prepare_apk(p, info(path=tmp_path / "app-v1.apk"))
    b = prepare_apk(p, info(path=tmp_path / "x.apk"))
    assert a == b == p.launch_dir() / "org.example.demo.apk" and b.resolve() == (tmp_path / "x.apk").resolve()


def test_command_with_the_systems_trust_store(tmp_path):
    """AppImage: Java trusts the system's CA bundle (APK_STARTER_TRUST_STORE) through ATL's AndroidCAStore."""
    p = Paths.from_env({"HOME": str(tmp_path), "APK_STARTER_PREFIX": "/m/lib/apk-starter",
                        "APK_STARTER_TRUST_STORE": "/etc/pki/tls/certs/ca-bundle.crt"})
    cmd = build_command(p, Path("/a/x.apk"), size=(800, 600), sdk=None, atl_args=[], app_id="a.b")
    assert cmd[-4:] == ["-X", "-Djavax.net.ssl.trustStore=/etc/pki/tls/certs/ca-bundle.crt",
                        "-X", "-Djavax.net.ssl.trustStoreType=AndroidCAStore"]


def test_command_and_env(tmp_path):
    p = Paths(tmp_path / "d", tmp_path / "c", Path("/app"))
    cmd = build_command(p, Path("/a/org.example.demo.apk"), size=(1200, 850), sdk=34, atl_args=["-X", "-verbose:jni"],
                        app_id="io.github.Jimbambuli.ApkStarter.org.example.demo")
    assert cmd == ["android-translation-layer", "/a/org.example.demo.apk", "-w", "1200", "-h", "850", "--sdk-int", "34",
                   "--gapplication-app-id", "io.github.Jimbambuli.ApkStarter.org.example.demo",
                   "-X", f"-Djavax.net.ssl.trustStore={p.prefix}/share/apk-starter/cacerts", "-X", "-verbose:jni"]
    env = build_env(p, "org.example.demo", {"LD_LIBRARY_PATH": "/x", "LANG": "de_CH.UTF-8"})
    assert env["LD_LIBRARY_PATH"] == f"{p.prefix}/lib/art:/x" and env["LANG"] == "de_CH.UTF-8"
    assert env["ANDROID_APP_DATA_DIR"] == str(p.data("org.example.demo")) and env["ATL_UGLY_ENABLE_WEBVIEW"] == "1"
    assert p.data("org.example.demo").is_dir()
    assert "ATL_SYSTEM_TITLEBAR" not in env and env["ATL_TITLEBAR"] == "atl"
    assert env["ATL_NAVIGATION_TOOLTIPS"] == "Back\nStart page of the app\nOpen pages of the app"
    program = str(p.program())                      # what an app store and «App info» hand back to the starter
    assert env["ATL_UNINSTALL_COMMAND"] == f"{program} --uninstall-request"
    assert env["ATL_APP_DETAILS_COMMAND"] == f"{program} --details"


def test_titlebar_of_the_app_reaches_atl(tmp_path):
    p = Paths(tmp_path / "d", tmp_path / "c", Path("/app"))
    save_settings(p.settings(), Settings().with_app("org.a", titlebar="system").with_app("org.b", titlebar="system-navigation"))
    assert build_env(p, "org.a", {})["ATL_TITLEBAR"] == "system"
    assert build_env(p, "org.b", {})["ATL_TITLEBAR"] == "system-navigation"
    env = build_env(p, "org.c", {"ATL_SYSTEM_TITLEBAR": "1", "ATL_TITLEBAR": "system"})
    assert env["ATL_TITLEBAR"] == "atl" and "ATL_SYSTEM_TITLEBAR" not in env
    assert "ATL_APP_ICON" not in env
    p.icon("org.c").parent.mkdir(parents=True, exist_ok=True)
    p.icon("org.c").write_bytes(b"png")
    assert build_env(p, "org.c", {})["ATL_APP_ICON"] == str(p.icon("org.c"))


def test_mouse_as_touch_of_the_app_reaches_atl(tmp_path):
    p = Paths(tmp_path / "d", tmp_path / "c", Path("/app"))
    save_settings(p.settings(), Settings().with_app("org.a", mouse_as_touch=True))
    assert build_env(p, "org.a", {})["ATL_MOUSE_AS_TOUCH"] == "1"
    assert "ATL_MOUSE_AS_TOUCH" not in build_env(p, "org.b", {"ATL_MOUSE_AS_TOUCH": "1"})
