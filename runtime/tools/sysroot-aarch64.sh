#!/bin/bash
# Fetch org.freedesktop.Sdk (aarch64) into a private flatpak user dir and expose it as cross sysroot for cross/aarch64.ini.
# Nothing is run inside flatpak (no portal, no session bus). usage: sysroot-aarch64.sh [BRANCH]
set -e
B=${1:-25.08}; C=${AHL_WORK:-${AHL_BASE:-$HOME/ahl-build}/work}; S=$C/sysroot-aarch64
export FLATPAK_USER_DIR=$C/flatpak-sdk HOME=$C/home XDG_DATA_HOME=$C/home/.local/share XDG_CONFIG_HOME=$C/home/.config \
  XDG_CACHE_HOME=$C/home/.cache DBUS_SESSION_BUS_ADDRESS=disabled: FLATPAK_SYSTEM_DIR=$C/flatpak-sdk-system
flatpak --user remote-add --if-not-exists flathub https://dl.flathub.org/repo/flathub.flatpakrepo
nice -n 19 ionice -c3 flatpak --user install -y --noninteractive --no-related --arch=aarch64 flathub org.freedesktop.Sdk//$B
F=$FLATPAK_USER_DIR/runtime/org.freedesktop.Sdk/aarch64/$B/active
mkdir -p $S; ln -sfn $(readlink -f $F)/files $S/usr; ln -sfn usr/lib $S/lib
echo "org.freedesktop.Sdk/aarch64/$B $(basename $(readlink -f $F))" > $S/.id; cat $S/.id
