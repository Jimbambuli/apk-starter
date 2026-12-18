# Building APK Starter and translations

For developers and packagers. Users: install the Flatpak, see the [README](../README.md).

## Native build (without sandbox)

APK Starter is released as a Flatpak only; there are no native packages. The native build below is kept for
development.

APK Starter can also be built and installed without Flatpak, from the same sources at the same commits as the
Flatpak (the manifest is the one place where they are set; `tools/check-native-pins.py` keeps `native/` equal to it).

> **Warning: without the Flatpak sandbox the apps run with all the rights of your user account**: they can read and
> change all your files, use the network and the devices. None of the limits in «Permissions» above apply. Install
> only apps you trust. The starter says so once when it starts.

Install the build dependencies of your distribution (the lists are tested on Debian 13, Fedora 45 and Arch Linux):

```
sudo apt install --no-install-recommends $(grep -v '^#' native/packages-debian.txt)   # Debian 13
sudo dnf install $(grep -v '^#' native/packages-fedora.txt)                           # Fedora 45
sudo pacman -S --needed $(grep -v '^#' native/packages-arch.txt)                      # Arch Linux
```

Then build and install into a folder of your own (no root needed; the build takes a while, ART alone is large):

```
cd native
meson setup build --prefix ~/.local/opt/apk-starter
meson install -C build
```

`meson setup` names a missing package (by its pkg-config name) before the long part starts, and fetches the
components (`subprojects/*.wrap`). Start the starter with `~/.local/opt/apk-starter/bin/apk-starter`; for the
application menu link its entry:

```
ln -s ~/.local/opt/apk-starter/share/applications/io.github.Jimbambuli.ApkStarter.desktop ~/.local/share/applications/
```

Differences to the Flatpak: the data of the starter and the apps lives in `~/.local/share/io.github.Jimbambuli.ApkStarter`
and `~/.cache/io.github.Jimbambuli.ApkStarter` (instead of `~/.var/app/…`); the apps' menu entries are written
directly into `~/.local/share/applications` (no portal); the system's own themes and icons are used. After new
commits in the manifest: `meson subprojects update --reset` in `native/`, then `meson install -C build` again.
The libraries and programs are installed without debug information; for a build with it, configure a new build
directory with `-Dstrip=false`.

## AppImage (without sandbox)

The AppImage is the native build above (on x86_64 with Digitalis for arm64-only apps), packed with Python, GTK 4,
WebKitGTK, Mesa and the other libraries of Debian 13 by
[quick-sharun](https://github.com/pkgforge-dev/Anylinux-AppImages) (sharun, uruntime). Every program in it starts with
the bundled C library and dynamic loader, so one file per architecture runs on old and new distributions, with glibc
or musl:

```
chmod +x APK_Starter-*-x86_64.AppImage
./APK_Starter-*-x86_64.AppImage
```

What the computer needs: Linux on x86_64 or aarch64, a Wayland or X11 session, and FUSE or unprivileged user
namespaces (with neither, the AppImage unpacks itself into `/tmp` on every start). Nothing else is taken from the
system: no C library, no graphics or sound libraries. Graphics use the bundled Mesa (Intel, AMD, software rendering);
with NVIDIA's own driver the AppImage loads the system's NVIDIA libraries, which is untested. Sound goes to the
system's PulseAudio or PipeWire. Tested on x86_64 with Debian 12 and 13, Ubuntu 22.04, AlmaLinux 8, openSUSE Leap 15.6
and Alpine 3.24 (containers with kernel 7.3; older kernels are untested). Of the aarch64 AppImage only the start
(`--version`) was checked, under qemu on Alpine 3.24 and Ubuntu 22.04. HTTPS in apps (WebView and
Java) trusts the system's CA certificates, including CAs added locally (the bundle at
`/etc/ssl/certs/ca-certificates.crt`, `/etc/pki/tls/certs/ca-bundle.crt`, `/etc/ssl/ca-bundle.pem` or the like).
To unpack it once instead: `./APK_Starter-*.AppImage --appimage-extract`, then start `AppDir/AppRun`.

Data and menu entries are those of the native build (`~/.local/share/io.github.Jimbambuli.ApkStarter`, entries in
`~/.local/share/applications`); the Flatpak's data in `~/.var/app/…` are not touched. The entries of the apps start
the AppImage file: after moving or renaming it, start the starter once from the new place and add the entries again
(app page, «Add to menu»). The Flatpak and the AppImage use the same application IDs: do not run both at the same
time, and an app installed in both has one menu entry, that of the one that made it last.

> **The AppImage has no sandbox.** Unlike the Flatpak, the starter and every app run with all the rights of your user
> account: they can read and change all your files, use the network, the camera, the microphone and the other
> devices. None of the limits in «Permissions» above apply (switched-off permissions are still answered «denied» to
> the app, but nothing stops native code that ignores that). WebKit's own sandbox for web pages in apps (WebView)
> is off as well: its helper processes run from a place inside the AppImage that its sandbox cannot set up. Install
> only apps you trust; use the Flatpak where you can.

Build (as root in a throwaway Debian 13 container or VM, x86_64 or aarch64: the script installs into it; the network
is needed for apt, the Digitalis bundle, the GTK release, quick-sharun with its pinned downloads, and Rust for sharun):
`packaging/collect-sources.sh OUT` makes the source bundle, then
`packaging/appimage/build.sh OUT/apk-starter-VERSION.tar.xz OUTDIR`. `packaging/appimage/ct-test.sh` tests it in a
fresh container of another distribution.

## Translations

The window, `--help`, the messages and the menu/AppStream texts follow the system language. Included: German,
French, Italian, Spanish, Brazilian Portuguese, Dutch, Polish, Czech, Ukrainian, Russian, Japanese and simplified
Chinese; English is the source language. The translations are machine-assisted; corrections are welcome as issues or
pull requests against `po/<language>.po`.

After changing texts, update the template and the catalogs:

```
xgettext --from-code=UTF-8 --keyword=_ --keyword=N_ --add-comments=Translators --package-name=apk-starter \
  -f <(grep -v '^#' po/POTFILES) -o po/apk-starter.pot
for l in $(cat po/LINGUAS); do msgmerge --update --backup=none po/$l.po po/apk-starter.pot; done
```

**Status:** 0.9.2 (own Flatpak repository, not on Flathub).

