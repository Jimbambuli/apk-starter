# APK Starter, branch noATL (work in progress, version 0.9.9)

This branch holds the next generation of APK Starter. It no longer uses ATL.
Android apps run on the unchanged AOSP 16 framework with ART, hwui and Skia;
each app gets its own Wayland window, and a small broker provides Android's
system services over binder on Unix sockets. Each app runs in its own sandbox.

- `runtime/`: broker, window layer, build system (`bau`), AOSP patches
- `starter-app/`: the starter itself, an Android app (Material 3)

Not released yet. The stable version is 0.9.5 on `main`.
Ideas and contributors are welcome.
