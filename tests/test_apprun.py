"""packaging/appimage/apprun.py: the desktop's language where the bundled C library has no locale for it."""
import importlib.util
import locale
from pathlib import Path

import pytest

from apk_starter.cli import lang_from_env

spec = importlib.util.spec_from_file_location("apprun", Path(__file__).parent.parent / "packaging/appimage/apprun.py")
apprun = importlib.util.module_from_spec(spec)
spec.loader.exec_module(apprun)


@pytest.mark.parametrize("env, known, language", [
    ({"LC_ALL": "C.UTF-8", "LANG": "de_CH.UTF-8"}, False, "de_CH"),
    ({"LC_ALL": "en_US.UTF-8", "LANG": "pt_BR.UTF-8"}, False, "pt_BR"),
    ({"LC_ALL": "en_US.UTF-8", "LC_MESSAGES": "fr_FR.UTF-8", "LANG": "de_CH.UTF-8"}, False, "fr_FR"),
    ({"LC_ALL": "en_US.UTF-8", "LANG": "de_CH.UTF-8"}, True, None),        # the user's own LC_ALL
    ({"LC_ALL": "C.UTF-8", "LANG": "de_CH.UTF-8", "LANGUAGE": "it"}, False, None),
    ({"LANG": "de_CH.UTF-8"}, True, None),
    ({"LC_ALL": "C.UTF-8"}, True, None),
])
def test_lost_language(monkeypatch, env, known, language):
    def setlocale(_category, _name):
        if not known:
            raise locale.Error("unsupported locale setting")
    monkeypatch.setattr(apprun.locale, "setlocale", setlocale)
    assert apprun.lost_language(env) == language


def test_app_labels_follow_language():
    assert lang_from_env({"LC_ALL": "C.UTF-8", "LANGUAGE": "de_CH:en"}) == "de"
    assert lang_from_env({"LANG": "fr_FR.UTF-8"}) == "fr"
    assert lang_from_env({"LC_ALL": "C.UTF-8", "LANG": "fr_FR.UTF-8"}) is None
