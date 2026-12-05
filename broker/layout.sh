# layout.sh: the data directory of APK Starter and what is in it, the one place that names these paths (sourced by
# apk-starter and box.sh; the broker reads them from the environment). wegc_layout HOME exports:
#   WEGC_HOME   HOME ($XDG_DATA_HOME/wegc by default; in the Flatpak ~/.var/app/<id>/data/wegc)
#   WEGC_REG    reg/       installed packages (Android's /data/app)
#   WEGC_APPS   apps/PKG/  an app's data: ce/ and de/ (its /data/user/0/PKG, /data/user_de/0/PKG), root/ (its /data)
#   WEGC_SYS    broker/    the broker's /data (system/: settings, permissions, signers; app-lib/: the apps' native libraries)
#   WEGC_STORE  storage/   the shared storage (/storage/emulated/0: Download, Android/data ...)
#   WEGC_LOG    log/       broker.log, shell-CMD.log, PKG.log and PKG.UID.log (an app's processes), dexopt.log,
#                          debug/ (recordings). An app's log over 4 MB becomes PKG.log.1 when a process starts, as logcat keeps
#                          its buffers (that one .2); dexopt.log likewise at a broker start; broker.log and shell-CMD.log
#                          begin anew with each broker and command
#   WEGC_RUN    run/       only what lives while the broker runs (sockets, locks, the sandboxes' views): no data
# All of them in one file system: the broker makes hard links between reg/ and run/. The data of a version before 0.9.9
# (under run/ and HOME) is neither taken over nor touched.
wegc_layout() {   # HOME [RUN: tests name another one]
  export WEGC_HOME=$1 WEGC_REG=$1/reg WEGC_APPS=$1/apps WEGC_SYS=$1/broker WEGC_STORE=$1/storage WEGC_LOG=$1/log WEGC_RUN=${2:-$1/run}
}
# FILE: keep it under 4 MB as logcat keeps its buffers: FILE -> FILE.1 -> FILE.2 (before a writer opens it anew)
wegc_rotate() {
  [ "$(stat -c %s "$1" 2>/dev/null || echo 0)" -gt 4194304 ] || return 0
  mv -f "$1.1" "$1.2" 2>/dev/null || true; mv -f "$1" "$1.1"
}
