#!/bin/bash
# build.sh OUTDIR: the stylus test compositor (comp.c) against the machine's wlroots 0.18 to 0.20. Env WEGC_WLR_ROOT: wlroots'
# headers unpacked into that directory (packages extracted without installing), the library from there or the machine's.
# The protocol headers wlroots includes are generated from wayland-protocols. Prints the binary's path; exit 1 with the reason.
O=$1; D=$(cd "$(dirname "$0")" && pwd); R=$WEGC_WLR_ROOT; mkdir -p $O/gen
# (wlroots.pc is not asked: its Requires.private name every backend's development package)
WLR=$(for v in 0.20 0.19 0.18; do [ -d $R/usr/include/wlroots-$v ] && { echo wlroots-$v; break; }; done)
[ -n "$WLR" ] || { echo "no wlroots headers (include/wlroots-0.18..0.20)"; exit 1; }
INC=$R/usr/include/$WLR
for d in $R/usr/lib64 $R/usr/lib/x86_64-linux-gnu; do [ -n "$R" ] && [ -d $d ] && LDX="$LDX -L$d -Wl,--disable-new-dtags,-rpath,$d"; done   # wlroots and its libraries from there too
P=$(pkg-config --variable=pkgdatadir wayland-protocols)
T=$(grep -o '"tablet[a-z0-9-]*-protocol.h"' $INC/wlr/types/wlr_tablet_v2.h | tr -d '"')   # 0.18: generated protocol headers (0.19+: wayland-protocols' enum headers)
X=$P/unstable/tablet/tablet-unstable-v2.xml
[ -z "$T" ] || wayland-scanner server-header $P/stable/xdg-shell/xdg-shell.xml $O/gen/xdg-shell-protocol.h || exit 1
[ -z "$T" ] || wayland-scanner server-header $X $O/gen/$T || exit 1
cc -O1 -DWLR_USE_UNSTABLE -I$O/gen -I$INC $(pkg-config --cflags wayland-server pixman-1 xkbcommon libdrm) -o $O/comp $D/comp.c \
   $LDX -l${WLR#lib} $(pkg-config --libs wayland-server) || exit 1
echo $O/comp
