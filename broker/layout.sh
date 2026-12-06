# layout.sh: the data directory of APK Starter and what is in it, the one place that names these paths (sourced by
# apk-starter and box.sh; the broker reads them from the environment). ahl_layout HOME exports:
#   AHL_HOME   HOME ($XDG_DATA_HOME/ahl by default; in the Flatpak ~/.var/app/<id>/data/ahl)
#   AHL_REG    reg/       installed packages (Android's /data/app)
#   AHL_APPS   apps/PKG/  an app's data: ce/ and de/ (its /data/user/0/PKG, /data/user_de/0/PKG), root/ (its /data)
#   AHL_SYS    broker/    the broker's /data (system/: settings, permissions, signers; app-lib/: the apps' native libraries)
#   AHL_STORE  storage/   the shared storage (/storage/emulated/0: Download, Android/data ...)
#   AHL_LOG    log/       broker.log, shell-CMD.log, PKG.log and PKG.UID.log (an app's processes), dexopt.log,
#                          debug/ (recordings). An app's log over 4 MB becomes PKG.log.1 when a process starts, as logcat keeps
#                          its buffers (that one .2); dexopt.log likewise at a broker start; broker.log and shell-CMD.log
#                          begin anew with each broker and command
#   AHL_RUN    run/       only what lives while the broker runs (sockets, locks, the sandboxes' views): no data
# All of them in one file system: the broker makes hard links between reg/ and run/. The data of a version before 0.9.9
# (under run/ and HOME) is neither taken over nor touched.
ahl_layout() {   # HOME [RUN: tests name another one]
  export AHL_HOME=$1 AHL_REG=$1/reg AHL_APPS=$1/apps AHL_SYS=$1/broker AHL_STORE=$1/storage AHL_LOG=$1/log AHL_RUN=${2:-$1/run}
}
# FILE: keep it under 4 MB as logcat keeps its buffers: FILE -> FILE.1 -> FILE.2 (before a writer opens it anew)
ahl_rotate() {
  [ "$(stat -c %s "$1" 2>/dev/null || echo 0)" -gt 4194304 ] || return 0
  mv -f "$1.1" "$1.2" 2>/dev/null || true; mv -f "$1" "$1.1"
}
