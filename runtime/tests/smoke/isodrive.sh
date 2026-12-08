#!/bin/bash
# isodrive.sh OUTDIR APPLOG: the host side of isoapp.sh (gui.sh AHL_GUI_DRIVE). Once apps A and B run (B has put its clip), it
# lists for them in AHL_OUT/iso-targets what is the other app's, the broker's, the daemons' and the host's: sockets and
# directories under the run dir, files, processes (outer pids), the abstract sockets of this network namespace, a loopback
# service and an abstract socket of the host (started here); then waits until both have tried all of it.
#   OUTDIR/abstract.txt: every abstract socket with its process; OUTDIR/targets.txt: the list; OUTDIR/sandboxes.txt: flatpak-spawn and bwrap command lines
O=$1 LA=$2; L=$(dirname $2) A=io.github.jimbambuli.ahl.isoapp B=io.github.jimbambuli.ahl.isoapp2 UA=10171 UB=10172 R=$AHL_RUN H=${AHL_RUN%/*}
LB=$L/$B.log; X=$AHL_OUT/iso-targets.tmp
w() { for i in $(seq ${3:-300}); do grep -qa "$2" $1 2>/dev/null && return 0; sleep 0.2; done; echo "isodrive: no '$2' in ${1##*/}"; return 1; }
w $LA "ISOAPP ready $A"; w $LB "ISOAPP ready $B"; w $LB "ISOAPP clip-set" 100; w $LA "isolated bound $A" 100; w $LB "isolated bound $B" 100
# the host: a loopback service and an abstract socket, for at most 150 s
timeout 150 python3 -I -c '
import socket, sys, time
t = socket.socket(); t.bind(("127.0.0.1", 0)); t.listen(8)
u = socket.socket(socket.AF_UNIX); u.bind("\0ahl-iso-host"); u.listen(8)
print(t.getsockname()[1], flush=True); time.sleep(150)' > $O/hostsrv.txt 2>&1 &
HS=$!; for i in $(seq 50); do [ -s $O/hostsrv.txt ] && break; sleep 0.1; done
owner_uid() { case $1 in $UA) echo $A;; $UB) echo $B;; *) echo broker;; esac; }
owner_cmd() {   # owner of a process by its command line; the broker and the processes of this run's instance (its AHL_HOME):
  # another instance's (another test's, a user's) are processes of the host to the apps here, as any other (FLAT3)
  case "$1" in *ahl-iso-host*) echo host;; *$B*) echo $B;; *$A*) echo $A;; *"$H"*) case "$1" in *"ahl.D broker"*|*box.sh\ broker*) echo broker;; *) echo system;; esac;;
    *"ahl.D broker"*|*box.sh\ broker*) echo host;; *ahl*|*bwrap*|*flatpak*|*xdg-dbus-proxy*) echo system;; *) echo host;; esac; }
{
  echo "tcp host 127.0.0.1:$(head -1 $O/hostsrv.txt)"; echo "abstract host ahl-iso-host"
  case $DBUS_SESSION_BUS_ADDRESS in unix:path=*) p=${DBUS_SESSION_BUS_ADDRESS#unix:path=}; echo "sock host ${p%%,*}";;
    unix:abstract=*) p=${DBUS_SESSION_BUS_ADDRESS#unix:abstract=}; echo "abstract host ${p%%,*}";; esac
  # every socket under the run dir (the broker's sessions, zygotes, isolated processes, compositor proxies, sound, the compositor)
  find ${R%/*} -type s 2>/dev/null | while read -r s; do
    case $s in */sock/*.sock) u=${s##*/}; o=$(owner_uid ${u%.sock});; */zyg/*) u=${s#*/zyg/}; o=$(owner_uid ${u%%/*});;
      */apps/$A/*) o=$A;; */apps/$B/*) o=$B;; */pulse/*) u=${s#*/pulse/}; o=$(owner_uid ${u%%/*});; */xdg/*) o=host;; *) o=broker;; esac
    echo "sock $o $s"; done
  for u in $UA $UB; do o=$(owner_uid $u); for d in $R/zyg/$u $R/zyg/$u/iso $R/pulse/$u; do [ -d $d ] && echo "dir $o $d"; done; done
  for p in $A $B; do echo "dir $p $H/apps/$p"; find $H/apps/$p -type f 2>/dev/null | head -4 | sed "s|^|file $p |"; echo "file $p $AHL_REG/$p/base.apk"; done
  for p in $A $B; do echo "dir $p $H/storage/Android/data/$p"; done
  echo "dir broker $R/sock"; echo "dir broker $R/shell"; echo "dir broker $AHL_REG"; find $H/broker -maxdepth 2 -type f 2>/dev/null | head -6 | sed 's|^|file broker |'
  [ -d "$AHL_DEXOPT" ] && find $AHL_DEXOPT -type f | head -3 | sed 's|^|file system |'
  # processes, as the host numbers them
  for p in /proc/[0-9]*; do c=$(tr '\0' ' ' 2>/dev/null < $p/cmdline) || continue; [ -n "$c" ] || continue
    o=$(owner_cmd "$c"); case $o in host) case "$c" in *kwin*|*notifyd*|*dbus-daemon*) ;; *) continue;; esac;; esac; echo "pid $o ${p#/proc/}"; done
  # abstract sockets of this network namespace (the host's: the broker's instance shares it) and their processes
  declare -A ino; for f in /proc/[0-9]*/fd/*; do l=$(readlink $f 2>/dev/null) && [[ $l == socket:* ]] && { i=${l#socket:[}; ino[${i%]}]=${f#/proc/}; }; done
  awk 'NR > 1 && $8 ~ /^@/ { print $7, $8 }' /proc/net/unix | sort -u -k2 | while read -r i n; do
    p=${ino[$i]%%/*}; c=$( [ -n "$p" ] && tr '\0' ' ' 2>/dev/null < /proc/$p/cmdline | cut -c1-120)
    echo "$(owner_cmd "${c:-?}") ${p:-?} $n $c" >> $O/abstract.txt; echo "abstract $(owner_cmd "${c:-?}") ${n#@}"; done | head -60
} > $X 2>> $O/isodrive.err
cp $X $O/targets.txt; mv $X $AHL_OUT/iso-targets
# the sandboxes as they were asked for and made: flatpak-spawn (portal arguments per role) and bwrap command lines
for p in $(pgrep -u $(id -u) -x flatpak-spawn) $(pgrep -u $(id -u) -x bwrap); do tr '\0' ' ' < /proc/$p/cmdline; echo; done > $O/sandboxes.txt 2>/dev/null
w $LA "ISOAPP done $A" 900; w $LB "ISOAPP done $B" 900
kill $HS 2>/dev/null; cp $LB $O/app-b.log
