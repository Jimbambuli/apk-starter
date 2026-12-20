# APK Starter

**Run Android apps on Linux as native windows. No emulator, no container.**

> **Successor:** [AHL](https://jimbambuli.github.io/ahl/) runs Android's own framework, each app in its own window
> and sandbox. The first beta is available on its [release page](https://github.com/Jimbambuli/ahl/releases).

APK Starter runs Android apps (APK files) on the Linux desktop: each app gets its own window, a menu entry and its
own data folder. It is a Flatpak built on
[Android Translation Layer (ATL)](https://gitlab.com/android_translation_layer/android_translation_layer); apps are
normal Linux processes, there is no Android system, image or virtual machine. For x86_64 PCs and aarch64 devices
(for example phones with postmarketOS and Phosh). Apps that are ARM-only also run on x86_64: they are translated
on the fly through Digitalis (Berberis), for example Angry Birds 2.

![The APK Starter window listing Angry Birds 2, Aurora Store, Firefox, microG settings, Organic Maps, Translate, VLC, WhatsApp and Wikipedia; Angry Birds 2 is selected and its Architecture row reads ARM64 (translated)](pages/screenshot.png?v=0.9.5)

The window above shows Angry Birds 2, an ARM-only game, running on x86_64 through Digitalis. Screenshots of third-party apps for
illustration; APK Starter is not affiliated with their developers.

More screenshots and the list of tested apps: [project page](https://jimbambuli.github.io/apk-starter/).

## Install

```
flatpak install --user https://jimbambuli.github.io/apk-starter/io.github.Jimbambuli.ApkStarter.flatpakref
```

The repository is signed and serves x86_64 and aarch64; `flatpak update` keeps APK Starter current. The runtime
(GNOME) comes from Flathub. Downloads and checksums are on the [releases page](https://github.com/Jimbambuli/apk-starter/releases).

The releases also have AppImages, one file per architecture (x86_64, aarch64) for any Linux of that architecture:
it brings its own C library, Mesa and the other libraries, so it does not depend on the age of the distribution
and also runs on musl systems such as Alpine. Apps from an AppImage run without a sandbox, with all the rights of
your user account; the Flatpak is the recommended way. Details and limits: [docs/BUILDING.md](docs/BUILDING.md).

## First steps

1. Open **APK Starter** from the application menu.
2. Install an APK: click **+**, drop the file onto the window, or double-click it in the file manager. The app starts
   in its own window and gets a menu entry.
3. Optional: **+ → Get apps (Aurora Store)** installs the Aurora Store to find apps; **+ → Set up microG** adds
   Google services for apps that need them. Both are downloaded from their official sources, not shipped.
4. Remove apps with **Uninstall** in the window. Before uninstalling APK Starter run `apk-starter --remove-all`.

Bring your own APKs or use Aurora Store; APK Starter ships no apps. All options, the command line, input
methods, permissions and recordings for bug reports: [docs/USAGE.md](docs/USAGE.md).

## Limits

- Apps with x86_64-only code do not run on ARM.
- Without microG, apps see no Google Play services, like Android without Google.
- Not every app or game runs; a test without a crash does not prove every
  function works.
- Games that only take touches: switch on **Mouse as touch** in the app's details.

## APK Starter and AHL

[AHL (AOSP Host Layer)](https://jimbambuli.github.io/ahl/) is the successor of APK Starter and grew out of it.
APK Starter translates Android calls through ATL: it is light and starts apps quickly. AHL runs Android's own
framework, unchanged, each app in its own window and sandbox: it aims at full compatibility and needs more memory.
The first beta is on the [AHL release page](https://github.com/Jimbambuli/ahl/releases). The two keep their app data
apart; there is no migration from one to the other.

## Help

Questions and bugs: [issues](https://github.com/Jimbambuli/apk-starter/issues). Please attach a **Debug** recording
(app details, ⚙ menu); it is cleaned of personal data. Build from source, AppImage and translations:
[docs/BUILDING.md](docs/BUILDING.md).
Ideas, bug reports and contributors are always welcome: open an issue or a pull request.

APK Starter is vibe coded: the starter and its fixes in ATL, ART and bionic_translation were written by an AI coding
assistant (Claude by Anthropic) under the direction of the maintainer, and checked with test runs on real apps.

## Credits and licence

Built on [Android Translation Layer](https://gitlab.com/android_translation_layer/android_translation_layer) by
Mis012, Julian Winkler and other contributors. Thank you! Our forks are under
[github.com/Jimbambuli](https://github.com/Jimbambuli).

GPL-3.0-or-later, see [LICENSE](LICENSE). ATL (GPL-3.0), art_standalone (Apache-2.0), bionic_translation, wolfSSL
(GPL). Not affiliated with Google; Android is a trademark of Google LLC. App icon: CC BY 3.0, details in
[docs/USAGE.md](docs/USAGE.md#credits).
