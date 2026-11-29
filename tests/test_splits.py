"""Split APKs: base and configuration parts, as files or as a bundle, and the ABI choice."""
import zipfile

import pytest

from apk_starter import splits
from apk_starter.errors import ApkError
from apkgen import axml_manifest, make_apk

PKG = "org.example.demo"


def part(tmp, name, split=None, package=PKG, files=None):
    return make_apk(tmp / name, manifest=axml_manifest(package=package, split=split), files=files)


def test_collect_finds_base_and_sorts_parts(tmp_path):
    base = part(tmp_path, "base.apk")
    mdpi = part(tmp_path, "m.apk", "config.mdpi")
    abi = part(tmp_path, "a.apk", "config.x86_64", files={"lib/x86_64/liba.so": b"x"})
    s = splits.collect([mdpi, abi, base])
    assert s.package == PKG and s.base == base
    assert [n for n, _p in s.splits] == ["config.mdpi", "config.x86_64"]


@pytest.mark.parametrize("files,msg", [
    (lambda t: [part(t, "m.apk", "config.mdpi")], "no base"),
    (lambda t: [part(t, "a.apk"), part(t, "b.apk")], "more than one base"),
    (lambda t: [part(t, "a.apk"), part(t, "b.apk", "config.de", package="org.other.app")], "different apps"),
    (lambda t: [part(t, "a.apk"), part(t, "b.apk", "config.de"), part(t, "c.apk", "config.de")], "twice"),
])
def test_collect_refuses_inconsistent_sets(tmp_path, files, msg):
    with pytest.raises(ApkError, match=msg):
        splits.collect(files(tmp_path))


def test_select_keeps_x86_64_and_drops_other_abis(tmp_path):
    s = splits.collect([part(tmp_path, "b.apk"),
                        part(tmp_path, "x.apk", "config.x86_64", files={"lib/x86_64/l.so": b"x"}),
                        part(tmp_path, "a.apk", "config.arm64_v8a", files={"lib/arm64-v8a/l.so": b"x"}),
                        part(tmp_path, "d.apk", "config.xxhdpi")])
    assert [n for n, _p in splits.select(s, "Demo").splits] == ["config.x86_64", "config.xxhdpi"]


@pytest.mark.parametrize("base_files,parts", [
    ({"lib/arm64-v8a/l.so": b"x", "lib/armeabi-v7a/l.so": b"x"}, []),
    ({}, [("config.arm64_v8a", {"lib/arm64-v8a/l.so": b"x"})]),
    ({}, [("config.arm64_v8a", {})]),                                   # the name alone tells the ABI
    ({}, [("feature", {"lib/arm64-v8a/l.so": b"x"}), ("config.de", {})]),   # lib/ in any part
])
def test_select_refuses_arm_only_apps(tmp_path, base_files, parts):
    s = splits.collect([part(tmp_path, "b.apk", files=base_files)]
                       + [part(tmp_path, f"{n}.apk", n, files=f) for n, f in parts])
    with pytest.raises(splits.IncompatibleError, match="only for ARM processors") as e:
        splits.select(s, "Demo")
    assert e.value.code == 7


def test_app_without_native_code_needs_no_abi(tmp_path):
    s = splits.collect([part(tmp_path, "b.apk"), part(tmp_path, "d.apk", "config.de")])
    assert splits.select(s, "Demo") == s


@pytest.mark.parametrize("suffix", [".apks", ".xapk"])
def test_bundles_are_unpacked(tmp_path, suffix):
    src = tmp_path / "src"
    src.mkdir()
    b = part(src, "base-master.apk")
    d = part(src, "base-xxhdpi.apk", "config.xxhdpi")
    bundle = tmp_path / f"demo{suffix}"
    with zipfile.ZipFile(bundle, "w") as z:
        z.write(b, "splits/base-master.apk")
        z.write(d, "splits/base-xxhdpi.apk")
        z.writestr("manifest.json", "{}")
        z.writestr("toc.pb", b"")
    out = tmp_path / "out"
    files = splits.expand([bundle], out)
    assert len(files) == 2 and all(f.parent.parent == out for f in files)
    s = splits.collect(files)
    assert s.package == PKG and [n for n, _p in s.splits] == ["config.xxhdpi"]


def test_bundle_without_apk_is_refused(tmp_path):
    bundle = tmp_path / "empty.apks"
    with zipfile.ZipFile(bundle, "w") as z:
        z.writestr("toc.pb", b"")
    with pytest.raises(ApkError, match="no APK"):
        splits.expand([bundle], tmp_path / "out")


def test_base_with_x86_64_part_is_allowed(tmp_path):
    s = splits.collect([part(tmp_path, "b.apk"), part(tmp_path, "x.apk", "config.x86_64", files={"lib/x86_64/l.so": b"x"})])
    assert splits.select(s, "Demo") == s


@pytest.fixture
def bridge(tmp_path, monkeypatch):
    """An x86_64 computer with ATL's native bridge installed."""
    lib = tmp_path / "libberberis_arm64.so"
    lib.write_bytes(b"")
    monkeypatch.setattr(splits, "NATIVE_BRIDGE", lib)
    monkeypatch.setattr(splits.platform, "machine", lambda: "x86_64")


def test_arm_only_app_runs_through_the_native_bridge(tmp_path, bridge):
    s = splits.collect([part(tmp_path, "b.apk"),
                        part(tmp_path, "a.apk", "config.arm64_v8a", files={"lib/arm64-v8a/l.so": b"x"}),
                        part(tmp_path, "v.apk", "config.armeabi_v7a", files={"lib/armeabi-v7a/l.so": b"x"})])
    assert [n for n, _p in splits.select(s, "Demo").splits] == ["config.arm64_v8a"]
    assert splits.primary_abi(splits.abis(s)) == "arm64-v8a" and splits.translated("arm64-v8a")


def test_x86_64_code_is_preferred_to_the_native_bridge(tmp_path, bridge):
    s = splits.collect([part(tmp_path, "b.apk", files={"lib/arm64-v8a/l.so": b"x", "lib/x86_64/l.so": b"x"})])
    assert splits.primary_abi(splits.abis(s)) == "x86_64" and not splits.translated("x86_64")


def test_32_bit_arm_only_app_is_refused_with_the_bridge(tmp_path, bridge):
    s = splits.collect([part(tmp_path, "b.apk", files={"lib/armeabi-v7a/l.so": b"x"})])
    with pytest.raises(splits.IncompatibleError):
        splits.select(s, "Demo")


def test_arm64_runs_natively_on_aarch64(tmp_path, monkeypatch):
    monkeypatch.setattr(splits.platform, "machine", lambda: "aarch64")
    monkeypatch.setattr(splits, "NATIVE_BRIDGE", tmp_path / "missing.so")
    s = splits.collect([part(tmp_path, "b.apk", files={"lib/arm64-v8a/l.so": b"x", "lib/x86_64/l.so": b"x"})])
    assert splits.primary_abi(splits.abis(s)) == "arm64-v8a" and not splits.translated("arm64-v8a")


def test_arm64_part_is_kept_and_x86_only_app_refused_on_aarch64(tmp_path, monkeypatch):
    monkeypatch.setattr(splits.platform, "machine", lambda: "aarch64")
    monkeypatch.setattr(splits, "NATIVE_BRIDGE", tmp_path / "missing.so")
    s = splits.collect([part(tmp_path, "b.apk"),
                        part(tmp_path, "x.apk", "config.x86_64", files={"lib/x86_64/l.so": b"x"}),
                        part(tmp_path, "a.apk", "config.arm64_v8a", files={"lib/arm64-v8a/l.so": b"x"})])
    assert [n for n, _p in splits.select(s, "Demo").splits] == ["config.arm64_v8a"]
    s = splits.collect([part(tmp_path, "c.apk", files={"lib/x86_64/l.so": b"x"})])
    with pytest.raises(splits.IncompatibleError, match="only for x86 processors"):
        splits.select(s, "Demo")


def test_x86_64_part_is_kept_with_the_bridge(tmp_path, bridge):
    s = splits.collect([part(tmp_path, "b.apk"),
                        part(tmp_path, "x.apk", "config.x86_64", files={"lib/x86_64/l.so": b"x"}),
                        part(tmp_path, "a.apk", "config.arm64_v8a", files={"lib/arm64-v8a/l.so": b"x"})])
    assert [n for n, _p in splits.select(s, "Demo").splits] == ["config.x86_64"]
    assert not splits.translated(splits.primary_abi(splits.abis(s)))


def test_fewer_x86_64_libraries_than_arm64_ones_still_x86_64(tmp_path, bridge):
    """AOSP's rule: the first ABI of the device's list that the app has, however many libraries it has"""
    files = {"lib/x86_64/a.so": b"x", **{f"lib/arm64-v8a/l{i}.so": b"x" for i in range(5)}}
    s = splits.collect([part(tmp_path, "b.apk", files=files)])
    assert splits.primary_abi(splits.abis(s)) == "x86_64"


@pytest.mark.parametrize("files", [{"lib/x86/l.so": b"x"}, {"lib/armeabi-v7a/l.so": b"x", "lib/x86/l.so": b"x"}])
def test_32_bit_only_app_is_refused(tmp_path, bridge, files):
    s = splits.collect([part(tmp_path, "b.apk", files=files)])
    with pytest.raises(splits.IncompatibleError, match="only for 32-bit x86 or ARM processors, which is not supported") as e:
        splits.select(s, "Demo")
    assert e.value.code == 7


def test_device_abi_list_puts_the_host_first(bridge):
    assert splits.supported_abis() == ("x86_64", "arm64-v8a")


def test_architecture_line(monkeypatch):
    from apk_starter import splits
    bridge = type("B", (), {"is_file": lambda self: True})()
    monkeypatch.setattr(splits, "NATIVE_BRIDGE", bridge)
    monkeypatch.setattr(splits.platform, "machine", lambda: "x86_64")
    a = splits.architecture
    assert a(set()) == "Java only"
    assert a({"x86_64"}) == "x86_64"
    assert a({"arm64-v8a"}) == "ARM64 (translated)"
    assert a({"arm64-v8a", "x86_64", "armeabi-v7a"}) == "x86_64 (also contains ARM64)"
    assert a({"armeabi-v7a"}) == "Not supported (armeabi-v7a)"
    monkeypatch.setattr(splits.platform, "machine", lambda: "aarch64")
    monkeypatch.setattr(splits, "NATIVE_BRIDGE", type("B", (), {"is_file": lambda self: False})())
    assert a({"arm64-v8a"}) == "ARM64"
    assert a({"arm64-v8a", "x86_64"}) == "ARM64 (also contains x86_64)"


def needy(tmp, name, **kw):
    return make_apk(tmp / name, manifest=axml_manifest(package=PKG, **kw))


def typed_part(tmp, name, split, types):
    return make_apk(tmp / name, manifest=axml_manifest(package=PKG, split=split, split_types=types))


def test_base_needing_parts_is_refused_alone(tmp_path):
    base = needy(tmp_path, "b.apk", required_split_types="base__abi,base__density")
    with pytest.raises(splits.IncompatibleError, match="additional parts"):
        splits.select(splits.SplitSet(PKG, base, ()), "Demo")


def test_base_needing_parts_is_refused_with_too_few(tmp_path):
    base = needy(tmp_path, "b.apk", required_split_types="base__abi,base__density")
    s = splits.SplitSet(PKG, base, (("config.mdpi", typed_part(tmp_path, "m.apk", "config.mdpi", "base__density")),))
    with pytest.raises(splits.IncompatibleError, match="additional parts"):
        splits.select(s, "Demo")


def test_base_needing_parts_is_accepted_with_all(tmp_path):
    base = needy(tmp_path, "b.apk", required_split_types="base__abi,base__density")
    parts = (("config.mdpi", typed_part(tmp_path, "m.apk", "config.mdpi", "base__density")),
             ("config.x86_64", typed_part(tmp_path, "a.apk", "config.x86_64", "base__abi")))
    assert splits.select(splits.SplitSet(PKG, base, parts), "Demo").splits == parts


def test_legacy_split_required_needs_parts(tmp_path):
    base = needy(tmp_path, "b.apk", split_required=True)
    with pytest.raises(splits.IncompatibleError):
        splits.select(splits.SplitSet(PKG, base, ()), "Demo")
    parts = (("config.de", part(tmp_path, "d.apk", "config.de")),)
    assert splits.select(splits.SplitSet(PKG, base, parts), "Demo").splits == parts


def test_app_without_requirement_needs_no_parts(tmp_path):
    base = part(tmp_path, "b.apk")
    assert splits.select(splits.SplitSet(PKG, base, ()), "Demo").splits == ()
