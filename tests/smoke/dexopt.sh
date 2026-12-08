#!/bin/bash
# Smoke test "dexopt": compiled code on the device-ART path as on a device (AHL draft 7.2 §4), the broker started as apk-starter
# starts it (broker/device-world.sh, in a sandbox like the one of part sysserv):
#  - pm.dexopt.install is the device build's (runtime_libart.mk: speed-profile), not overridden;
#  - the shell installs two apps through the unchanged PackageManagerService: hello (small, Java only) and work (2.6 MB,
#    androidx WorkManager, Room, AppCompat); PMS has the unchanged ART Service compile them at install (DexOptHelper),
#    ART Service asks artd, the lazy native service, which the broker starts on the first lookup as init would
#    (interface aidl artd), and artd runs the device build's dex2oat on the APK;
#  - their code lies next to the APK, /data/app/~~X/PKG-Y/oat/x86_64/base.odex and base.vdex, and ART Service reports
#    it (cmd package art dump: the filter speed-profile, or verify for an APK without a profile, reason install);
#  - both start through the unchanged ActivityManagerService; the time ActivityTaskManager reports for each ("Displayed",
#    am start -W TotalTime) is written to OUTDIR/times.txt (no limit: AHL draft 7.2 §2.3, start time is orientation);
#  - the broker's system server code is the device build's (/system/framework/oat, /apex/.../javalib/oat or
#    the ART APEX's boot image extension: odex files mapped by the broker's process);
#  - every process ends with the broker.
# usage: dexopt.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt; B=$T/broker
rm -f $O/done $O/maps-*.txt   # of an earlier run in this OUTDIR (bau keeps its log directory): the sandbox would end at once
H=$(mktemp -d /tmp/ahl-dexopt.XXXXXX)   # short: its sockets' paths have at most 108 bytes
mkdir -p $O/xdg $O/home; chmod 700 $O/xdg
export HOME=$O/home XDG_RUNTIME_DIR=$O/xdg
export DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus DBUS_SESSION_BUS_ADDRESS=unix:path=/nonexistent/session_bus
unset PULSE_SERVER WAYLAND_DISPLAY DISPLAY AHL_RUN
SB=(bwrap --unshare-pid --unshare-ipc --die-with-parent --cap-drop ALL --tmpfs / --dev /dev --tmpfs /dev/shm --proc /proc --ro-bind /usr /usr
  --symlink usr/lib /lib --symlink usr/lib64 /lib64 --symlink usr/bin /bin --symlink usr/sbin /sbin --ro-bind /etc /etc --tmpfs /tmp
  --dev-bind-try /dev/udmabuf /dev/udmabuf --dev-bind-try /dev/dri /dev/dri --ro-bind /sys /sys --bind $O $O --bind $H $H --setenv AHL_TREE /app/ahl --setenv AHL_HOME $H)
for e in $T/*; do SB+=(--ro-bind $(readlink -f $e) /app/ahl/${e##*/}); [ -L $e ] && SB+=(--ro-bind $(readlink -f $e) $(readlink -f $e)); done
# the world's log (logd), read in the sandbox while it runs (OUTDIR/logcat.txt); the compiled code processes have mapped,
# read in the sandbox (OUTDIR/maps-NAME.txt when OUTDIR/maps-NAME is asked for)
setsid nice -n 19 "${SB[@]}" bash -c 'bash /app/ahl/broker/device-world.sh & w=$!
  for i in $(seq 300); do [ -S /dev/socket/logdr ] && break; sleep 0.1; done
  env -i /system/bin/logcat -b all > '$O'/logcat.txt 2>&1 &
  for i in $(seq 3000); do [ -e '$O'/done ] && break; kill -0 $w || break
    for q in '$O'/maps-*; do [ -e "$q" ] && [ "${q%.txt}" = "$q" ] || continue
      for p in /proc/[0-9]*; do grep -oE "[^ ]+[.](odex|oat|vdex|art)$" $p/maps 2>/dev/null | sort -u | sed "s|^|$(tr "\0" " " < $p/cmdline | grep -q "ahl.D broker" && echo broker || cat $p/comm) ${p#/proc/}: |"; done > $q.tmp; mv $q.tmp $q.txt; rm -f $q; done
    sleep 0.1; done
  kill $w; wait $w' > $O/broker.log 2>&1 & BW=$!
for i in $(seq 1200); do grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BW 2>/dev/null || break; sleep 0.1; done
export AHL_A=$T/art AHL_S=$T/system AHL_B=$B; . $B/layout.sh; ahl_layout $H
sh() { timeout 300 bash $B/box.sh am cmd cmd "$@"; }   # the shell's cmd SERVICE ARGS (Shell: cmd)
maps() { : > $O/maps-$1; for i in $(seq 100); do [ -e $O/maps-$1.txt ] && break; sleep 0.1; done; }
declare -A PK=([hello]=io.github.jimbambuli.ahl.hello [work]=io.github.jimbambuli.ahl.work)
: > $O/times.txt
for a in hello work; do
  p=${PK[$a]}; t0=$(date +%s%N)
  sh package install -S $(stat -c %s $B/$a.apk) < $B/$a.apk > $O/install-$a.txt 2>&1
  echo "$a install $(( ($(date +%s%N) - t0) / 1000000 )) ms" >> $O/times.txt
  sh package list packages $p > $O/packages-$a.txt 2>&1
  sh package art dump $p > $O/status-$a.txt 2>&1
  find $AHL_REG -path "*/$p-*/oat/*" -type f -printf '%P %s\n' 2>/dev/null | sort > $O/oat-$a.txt
  sh activity start-activity -W -n $p/.Main > $O/start-$a.txt 2>&1
  sed -n 's/^TotalTime: /'$a' TotalTime /p' $O/start-$a.txt >> $O/times.txt
  sleep 2; maps $a; [ $a = hello ] && maps broker
  sh activity force-stop $p > /dev/null 2>&1   # one app at a time
done
grep -a 'ActivityTaskManager: Displayed' $O/logcat.txt | sed 's/.*Displayed //' >> $O/times.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "the broker serves in the device ART" "grep -q 'broker: serving /' $O/broker.log"
chk "pm.dexopt.install is the device build's" "[ \"\$(sed -n 's/^pm.dexopt.install=//p' $AHL_RUN/device/props.txt)\" = \"\$(sed -n 's/^pm.dexopt.install=//p' $T/device/system/build.prop | tail -1)\" ] && grep -qx 'pm.dexopt.install=speed-profile' $AHL_RUN/device/props.txt"
for a in hello work; do p=${PK[$a]}
  chk "$a: installed through PackageManagerService" "grep -q '^Success' $O/install-$a.txt && grep -qx 'package:$p' $O/packages-$a.txt"
  chk "$a: its code next to the APK (oat/x86_64/base.odex, base.vdex)" "grep -q '/oat/x86_64/base.odex [1-9]' $O/oat-$a.txt && grep -q '/oat/x86_64/base.vdex [1-9]' $O/oat-$a.txt"
  chk "$a: ART Service reports the code of the install (speed-profile or verify)" "grep -qE 'base.apk' $O/status-$a.txt && grep -qE '\\[status=(speed-profile|verify)\\] \\[reason=install' $O/status-$a.txt"
  chk "$a: started through ActivityManagerService" "grep -q '^Status: ok' $O/start-$a.txt"
done
chk "artd started on its first lookup, dex2oat run by it" "grep -q 'hals: started artd' $O/broker.log && grep -aq 'artd *: Running dex2oat' $O/logcat.txt"
chk "no dexopt failed" "! grep -aqE 'ArtService: (Unexpected package-level exception|Failed to dexopt)' $O/logcat.txt"
chk "the broker runs the device build's system server code" "grep -q '^broker [0-9]*: .*/oat/x86_64/services.odex$' $O/maps-broker.txt"
chk "no linker refusal" "! grep -q 'not accessible for the namespace' $O/broker.log $H/log/*.log"
touch $O/done; for i in $(seq 100); do kill -0 $BW 2>/dev/null || break; sleep 0.1; done
kill -KILL -- -$BW 2>/dev/null; for i in $(seq 100); do pgrep -s $BW > /dev/null || break; sleep 0.1; done   # up to 10 s: under load a killed process takes a while to end (A1-1)
chk "every process ended with the broker" "! pgrep -s $BW > /dev/null"
mkdir -p $O/log; cp -r $H/log/. $O/log/ 2>/dev/null; findmnt -rn -o TARGET | grep -q "^$H" || rm -rf $H
cat $O/times.txt; cat $O/summary.txt; exit $ok
