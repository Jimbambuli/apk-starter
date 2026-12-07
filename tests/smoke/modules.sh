#!/bin/bash
# Broker modules and life cycle on an assembled tree:
#   loaded  io.github.jimbambuli.ahl.mod with its window (a simple app): what the broker has loaded (modcheck.py), another installed package too
#   events  service manager answers, linkToDeath between apps, CONNECTIVITY_ACTION, BOOT_COMPLETED once per boot and not for
#           a package never started, a process with an activity (and one it is bound to) stays
#   end     processes without work end, an alarm keeps the broker and starts its app again, then the broker ends and leaves
#           nothing; a command of apk-starter alone: the broker ends after it
#   stands  apk-starter: an alarm and a persisted job make an autostart entry; `stop` ends a broker that hangs; another framework.jar counts
#           as a boot (BOOT_COMPLETED once, the alarm is gone, the job runs); then the entry goes
#   prio    thread priority: lowering, raising over the broker, HandlerThreads in a burst, another process' thread (below)
#   shell   the shell's permissions are not an app's to borrow, nor force-stopping another app (Instrument.Delegate), nor injecting input
#   launcher LauncherApps: own launcher activity, package enabled, no shortcut host (ahl.Launcher)
#   pass    a binder handed from one app to another: its death reaches the receiver (during the hand-over, and dead before it)
#   account AccountManager: no authenticator of its own, the secrets of another type are not its (SecurityException)
#   usage   app usage observers and limits are not an app's to register (SecurityException)
#   hal     a HAL of the Android world: the unchanged light HAL in its sandbox, AOSP's LightsService on it
#   ready   "background" (the starter's switch): the entry at once, the broker stays, `stop` ends it, the session starts it, a new version replaces it;
#           off: the entry goes, the broker ends
# usage: modules.sh TREE OUTDIR [PART...]   exit 0 if all pass; OUTDIR/summary.txt
#   env AHL_BOX as gui.sh (flatpak/fprun.sh: inside the Flatpak), for the part hal
T=$(readlink -f $1); O=$2; shift 2; PARTS=${*:-loaded events end cli stands ready prio shell launcher pass account usage hal}
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
[ -d $O ] && weg $O > /dev/null; mkdir -p $O; O=$(readlink -f $O); B=$(readlink -f $T/broker)
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$B AHL_J=$(readlink -f $T/java) AHL_N=$(readlink -f $T/own)
export AHL_BIO=$(readlink -f $T/bionic) AHL_DGT=$(readlink -f $T/digitalis)
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fi >> $O/summary.txt; }
P=io.github.jimbambuli.ahl.mod

loaded() {
  mkdir -p $O/noinput
  dbus-daemon --session --nofork --nopidfile --address=unix:path=$O/system_bus > /dev/null 2>&1 & local BUS=$!   # in the system bus' place: whether the broker stays connected
  export AHL_SYSTEM_BUS=unix:path=$O/system_bus DBUS_SYSTEM_BUS_ADDRESS=unix:path=$O/system_bus; sleep 0.3
  AHL_INPUT=$O/noinput AHL_EXTRA="$B/mod2.apk io.github.jimbambuli.ahl.mod2 10141" AHL_GUI_DRIVE="python3 -I $B/modcheck.py" AHL_HWUI_RENDERER=skiagl \
    bash $B/gui.sh $T $O/loaded $B/mod.apk io.github.jimbambuli.ahl.mod 10140 "" wait:3 > $O/loaded.txt 2>&1
  kill $BUS
  cat $O/loaded/drive-extra.txt >> $O/loaded.txt 2>/dev/null
  grep '^FAIL' $O/loaded/drive-extra.txt | sed 's/^FAIL/FAIL loaded:/' >> $O/summary.txt
  chk "an app without sound or codecs has none of their libraries" "grep -qF 'MOD media libraries []' $O/loaded/app.log"
  chk "... few fonts open, all of them there" "grep -q 'MOD fonts few glyphs true true true true true serif true mono true cjk true' $O/loaded/app.log"
  chk "... the system font map is nobody's to write" "grep -q 'MOD font map refused' $O/loaded/app.log"
  chk "SharedMemory" "grep -q 'MOD shared memory 4096 7 read only true' $O/loaded/app.log"
  chk "loaded" "grep -q '^modules ok' $O/loaded.txt"
}

# one broker in a headless KWin with a fake NetworkManager: run NAME, body follows on stdin ($D its directory, am CMD, has SECONDS PATTERN FILE)
run() {
  local D=$O/$1; mkdir -p $D/run $D/reg/$P $D/reg/${P}2 $D/home $D/xdg; chmod 700 $D/xdg
  cp $B/mod.apk $D/reg/$P/base.apk; cp $B/mod2.apk $D/reg/${P}2/base.apk
  printf '%s\n' "$P 10140 started" "${P}2 10141" > $D/reg/packages.conf
  { cat <<IN
D=$D; B=$B; export AHL_RUN=$D/run AHL_REG=$D/reg HOME=$D/home XDG_RUNTIME_DIR=$D/xdg XDG_DATA_HOME=$D/home/d XDG_CONFIG_HOME=$D/home/c XDG_CACHE_HOME=$D/home/k LANG=C.UTF-8 QT_QPA_PLATFORM=wayland
unset PULSE_SERVER DISPLAY AHL_PULSE AHL_INPUT AHL_PIPEWIRE AHL_DESKTOP_DATA
kwin_wayland --virtual --no-lockscreen --socket ahl > $D/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $D/xdg/ahl ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahl AHL_HWUI_RENDERER=skiagl
python3 -I $B/nmfake.py $D/nm.ctl host > $D/nmfake.log 2>&1 & NM=\$!
for i in \$(seq 50); do grep -q '^bus ' $D/nmfake.log && break; sleep 0.1; done
export AHL_SYSTEM_BUS=\$(sed -n 's/^bus //p' $D/nmfake.log)
L=$D/log/$P.log L2=$D/log/${P}2.log
start() { ${AHL_BOX:-bash $B/box.sh} broker 2> $D/\$1.log & BP=\$!; BL=$D/\$1.log
  for i in \$(seq 300); do grep -q 'broker: serving /' \$BL && break; sleep 0.1; done; }
am() { AHL_AM_URL=\$1 bash $B/box.sh am $P 1 2>> $D/am.log; }
has() { for i in \$(seq \$((\$1 * 10))); do grep -qE "\$2" \$3 2>/dev/null && return 0; sleep 0.1; done; return 1; }
IN
    cat; echo 'kill $BP 2>/dev/null; wait $BP; kill $NM $KP 2>/dev/null; wait'; } > $D/inner.sh
  nice -n 19 ionice -c3 timeout 200 dbus-run-session --config-file=$T/data/bus.conf -- bash $D/inner.sh > $D/out.txt 2>&1
}

events() {
  run events <<'IN'
start broker
am sm,net,rem; has 20 'MOD connected io.github.jimbambuli.ahl.mod$' $L
has 10 'manifest io.github.jimbambuli.ahl.mod android.intent.action.BOOT' $L
echo none > $D/nm.ctl; has 8 'MOD net change .*DISCONNECTED' $L
echo ethernet > $D/nm.ctl; has 8 'MOD net change .*[0-9] CONNECTED' $L
am death; has 10 'MOD disconnected' $L
echo none > $D/nm.ctl; has 8 'manifest io.github.jimbambuli.ahl.mod2 android.net' $L2
sleep 36
kill $BP; wait $BP
start broker2; am none; has 10 'cmd none' $L; sleep 3
IN
  local L=$O/events/log/$P.log L2=$O/events/log/${P}2.log BL=$O/events/broker.log
  chk "service manager calls without arguments are answered, all implemented" "[ \$(grep -c 'MOD sm [a-zA-Z]* -> ' $L) -ge 5 ] && ! grep -q 'MOD sm .*UnsupportedOperationException' $L"
  chk "no such service: null" "grep -q 'MOD sm none null' $L"
  chk "listServices without loading" "grep -q 'MOD sm list .* connectivity true' $L"
  chk "package_native answers as the package manager" "grep -q 'MOD sm package_native feature as PackageManager true name $P\$' $L"
  chk "first use by many threads: one object" "grep -q 'MOD sm race objects 1$' $L"
  chk "linkToDeath between apps" "grep -q 'MOD binderDied alive false' $L"
  chk "onServiceDisconnected" "grep -q 'MOD disconnected io.github.jimbambuli.ahl.mod2' $L"
  chk "CONNECTIVITY_ACTION sticky" "grep -q 'MOD net sticky type 9 CONNECTED none false' $L"
  chk "CONNECTIVITY_ACTION lost" "grep -q 'MOD net change type 9 DISCONNECTED none true' $L"
  chk "CONNECTIVITY_ACTION back" "grep -q 'MOD net change type 9 CONNECTED none false' $L"
  chk "CONNECTIVITY_ACTION in the manifest only up to API 23" "grep -q 'manifest io.github.jimbambuli.ahl.mod2 android.net' $L2 && ! grep -q 'manifest io.github.jimbambuli.ahl.mod android.net' $L"
  chk "LOCKED_BOOT_COMPLETED, BOOT_COMPLETED" "grep -o 'manifest io.github.jimbambuli.ahl.mod android.intent.action.*BOOT_COMPLETED' $L | head -2 | tr '\n' ' ' | grep -q 'LOCKED_BOOT_COMPLETED .*action.BOOT_COMPLETED'"
  chk "once per boot" "[ \$(grep -c 'manifest io.github.jimbambuli.ahl.mod android.intent.action.BOOT' $L) = 1 ]"
  chk "not for a package never started" "! grep -q 'manifest io.github.jimbambuli.ahl.mod2 .*BOOT' $L2"
  chk "a process with an activity, and one bound by it, stay" "! grep -qE 'process io.github.jimbambuli.ahl.mod(:rem)? pid .* ended' $BL"
  chk "the broker survived" "! grep -qi 'FATAL\|abort' $BL && grep -q 'broker: serving /' $O/events/broker2.log && grep -c 'cmd ' $L | grep -q 3"
}

end() {
  run end <<'IN'
start broker
am bind,alarm,finish; has 10 'MOD connected' $L
has 60 'alarm fired rtc' $L; echo "alarm $?"
for i in $(seq 700); do kill -0 $BP 2>/dev/null || break; sleep 0.1; done
kill -0 $BP 2>/dev/null && echo "broker still runs" || { wait $BP; echo "broker ended rc $?"; }
pgrep -af "$D/" | grep -v "inner.sh\|nmfake\|nm.ctl\|dbus\|pgrep\|kwin" | sed 's/^/left process /'
find $D/run/sock $D/run/zyg $D/run/pulse $D/xdg -mindepth 1 2>/dev/null | grep -v '/xdg/ahl\(.lock\)\?$\|/dbus\|/bus$\|/xdg/[^/]*kwin\|ICE' | sed 's/^/left file /'
grep -F "$D/" /proc/self/mountinfo | sed 's/^/left mount /'
IN
  local BL=$O/end/broker.log L=$O/end/log/$P.log
  chk "a process without work ends" "[ \$(grep -c 'process io.github.jimbambuli.ahl.mod pid .* ended' $BL) = 2 ]"
  chk "what only such a process is bound to ends" "grep -q 'process io.github.jimbambuli.ahl.mod2 pid .* ended' $BL"
  chk "the zygotes end" "[ \$(grep -c 'zygote of .* ended (exit 0)' $BL) -ge 3 ]"
  chk "alarms keep the broker and start the app" "grep -q 'alarm fired null' $L && grep -q 'alarm fired rtc' $L && [ \$(grep -c 'zygote of io.github.jimbambuli.ahl.mod uid .* launched' $BL) = 2 ]"
  chk "the broker ends" "grep -q 'broker ended rc 0' $O/end/out.txt"
  chk "nothing is left" "! grep -q '^left' $O/end/out.txt"
}

cli() {
  local D=$O/cli; mkdir -p $D/home $D/xdg $D/w; chmod 700 $D/xdg
  cat > $D/inner.sh <<IN
export HOME=$D/home XDG_RUNTIME_DIR=$D/xdg XDG_DATA_HOME=$D/home/d XDG_CONFIG_HOME=$D/home/c AHL_HOME=$D/w AHL_TREE=$T AHL_INPUT= AHL_PIPEWIRE= AHL_PULSE= AHL_DESKTOP_DATA= AHL_STARTER_APK=/nonexistent
unset WAYLAND_DISPLAY DISPLAY PULSE_SERVER
# the first broker in a new home compiles the system packages in the background (dexopt) and ends 10 s after that: measure
# a second one, which has nothing but the command to do
bash $B/apk-starter list > $D/list0.txt 2>&1; t=\$(date +%s)
while ! flock -n $D/w/broker.lock true && [ \$((\$(date +%s) - t)) -lt 90 ]; do sleep 0.2; done
bash $B/apk-starter list > $D/list.txt 2>&1; t=\$(date +%s)
while ! flock -n $D/w/broker.lock true && [ \$((\$(date +%s) - t)) -lt 40 ]; do sleep 0.2; done
echo "ended after \$((\$(date +%s) - t)) s"
ls $D/w/run/sock | sed 's/^/left /'
bash $B/apk-starter list > $D/list2.txt 2>&1; echo "again rc \$?"; bash $B/apk-starter stop
IN
  timeout 160 dbus-run-session --config-file=$T/data/bus.conf -- bash $D/inner.sh > $D/out.txt 2>&1
  chk "the broker ends after a command" "grep -qE 'ended after ([89]|1[0-9]) s' $D/out.txt && ! grep -q '^left' $D/out.txt"
  chk "and starts again" "grep -q 'again rc 0' $D/out.txt && cmp -s $D/list.txt $D/list2.txt"
}

stands() {
  local D=$O/stands; mkdir -p $D/home $D/xdg $D/w; chmod 700 $D/xdg
  cat > $D/inner.sh <<IN
export HOME=$D/home XDG_RUNTIME_DIR=$D/xdg XDG_DATA_HOME=$D/home/d XDG_CONFIG_HOME=$D/home/c XDG_CACHE_HOME=$D/home/k AHL_HOME=$D/w AHL_TREE=$T AHL_INPUT= AHL_PIPEWIRE= AHL_PULSE= AHL_DESKTOP_DATA= AHL_STARTER_APK=/nonexistent LANG=C.UTF-8 QT_QPA_PLATFORM=wayland
unset DISPLAY PULSE_SERVER AHL_AUTOSTART
kwin_wayland --virtual --no-lockscreen --socket ahl > $D/kwin.log 2>&1 & KP=\$!
for i in \$(seq 50); do [ -S $D/xdg/ahl ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahl
L=$D/w/log/$P.log E=$D/home/c/autostart/io.github.Jimbambuli.ApkStarter.desktop
has() { for i in \$(seq \$((\$1 * 10))); do grep -qE "\$2" \$3 2>/dev/null && return 0; sleep 0.1; done; echo "timeout: \$2"; return 1; }
bash $B/apk-starter install $B/mod.apk
AHL_AM_URL=alarm,job AHL_RUN=$D/w/run AHL_REG=$D/w/reg WAYLAND_DISPLAY= bash $B/box.sh am $P 1 2> $D/am.log; has 10 'job set 1' \$L
for i in \$(seq 150); do [ -f \$E ] && break; sleep 0.1; done; cat \$E; sleep 5; cp \$L $D/app1.log
# the pid in the broker's log is the one in the device world's pid namespace: stopped is only the process of this run's broker
# (it holds the broker lock, fd 7) whose pid in its own namespace that is (NSpid), never a number of this namespace
I=\$(grep -o 'broker pid [0-9]*' $D/w/log/broker.log | grep -o '[0-9]*'); cp $D/w/log/broker.log $D/broker1.log; V=
for f in \$(find /proc/[0-9]*/fd/7 -lname $D/w/broker.lock 2>/dev/null); do p=\${f#/proc/}; p=\${p%%/*}
  [ "\$(awk '/^NSpid:/{print \$NF}' /proc/\$p/status 2>/dev/null)" = "\$I" ] && V=\$p; done; echo "broker outer pid \${V:-none}"
[ -n "\$V" ] && kill -STOP \$V; t=\$(date +%s); bash $B/apk-starter stop; echo "stop rc \$? after \$((\$(date +%s) - t)) s"; sleep 1
find /proc/[0-9]*/fd/7 -lname $D/w/broker.lock 2>/dev/null | sed 's/^/left /'
python3 -I -c "
import struct; f='$D/w/broker/system/schedule'; b=bytearray(open(f,'rb').read()); n,=struct.unpack_from('<q',b,80); print('framework',n); struct.pack_into('<q',b,80,n+1); open(f,'wb').write(b)"
bash $B/apk-starter boot; sleep 1; cp $D/w/log/broker.log $D/broker2.log
has 20 'manifest $P android.intent.action.BOOT_COMPLETED' \$L; has 45 'job ran 7' \$L
for i in \$(seq 600); do flock -n $D/w/broker.lock true && break; sleep 0.1; done
[ -f \$E ] && echo "entry left" || echo "entry gone"
bash $B/apk-starter stop; kill \$KP; wait
IN
  timeout 240 dbus-run-session --config-file=$T/data/bus.conf -- bash $D/inner.sh > $D/out.txt 2>&1
  local L=$D/w/log/$P.log
  chk "autostart entry with the own configuration directory" "grep -q 'Exec=.*apk-starter.* boot' $D/out.txt && grep -q 'autostart entry $D/home/c/autostart' $D/broker1.log"
  chk "stop ends a broker that hangs" "grep -qE 'stop rc 0 after [5-9] s' $D/out.txt && grep -q 'does not answer, killed' $D/out.txt && ! grep -q '^left' $D/out.txt"
  chk "no BOOT_COMPLETED for a package installed since" "grep -q 'job set 1' $D/app1.log && ! grep -q 'android.intent.action.*BOOT_COMPLETED' $D/app1.log"
  chk "another framework.jar: as after a boot" "grep -q 'schedule of another framework' $D/broker2.log && [ \$(grep -c 'manifest $P android.intent.action.BOOT_COMPLETED' $L) = 1 ]"
  chk "... the alarm is gone" "! grep -q 'alarm fired' $L"
  chk "... the persisted job runs" "grep -q 'job 7 of $P taken over' $D/broker2.log && grep -q 'MOD job ran 7 ä' $L"
  chk "the entry goes when nothing stands" "grep -q 'entry gone' $D/out.txt"
}

ready() {
  local D=$O/ready; mkdir -p $D/home $D/xdg $D/w; chmod 700 $D/xdg
  cat > $D/inner.sh <<IN
export HOME=$D/home XDG_RUNTIME_DIR=$D/xdg XDG_DATA_HOME=$D/home/d XDG_CONFIG_HOME=$D/home/c XDG_CACHE_HOME=$D/home/k AHL_HOME=$D/w AHL_TREE=$T AHL_INPUT= AHL_PIPEWIRE= AHL_PULSE= AHL_DESKTOP_DATA= AHL_STARTER_APK=$B/ststarter.apk LANG=C.UTF-8
unset WAYLAND_DISPLAY DISPLAY PULSE_SERVER AHL_AUTOSTART
E=$D/home/c/autostart/io.github.Jimbambuli.ApkStarter.desktop S=io.github.jimbambuli.apkstarter
CLI="bash $B/apk-starter"
runs() { ! flock -n $D/w/broker.lock true; }
pid() { grep -o 'broker pid [0-9]*' $D/w/log/broker.log; }
\$CLI install $B/mod.apk
for i in \$(seq 600); do grep -q 'boot image .* made\|no boot image' $D/w/log/broker.log && break; runs || break; sleep 0.1; done; sleep 12
echo "off: runs \$(runs && echo yes || echo no) entry \$(ls \$E 2>/dev/null | wc -l)"
\$CLI shell config put \$S background 2; echo "wrong value rc \$?"
\$CLI shell config put io.github.jimbambuli.ahl.mod background 1; echo "another package rc \$?"
\$CLI shell config put \$S background 1; for i in \$(seq 30); do [ -f \$E ] && break; sleep 0.1; done
echo "on: entry \$(grep -c 'apk-starter boot' \$E)"; sleep 14; echo "on: runs \$(runs && echo yes || echo no)"
P=\$(pid); echo another > $D/w/run/version; \$CLI list > /dev/null; [ "\$P" != "\$(pid)" ] && echo "replaced: runs \$(runs && echo yes || echo no) entry \$(ls \$E | wc -l)"
\$CLI stop; sleep 2; echo "stopped: runs \$(runs && echo yes || echo no) entry \$(ls \$E | wc -l)"
\$CLI boot; sleep 14; echo "boot: runs \$(runs && echo yes || echo no)"
\$CLI shell config put \$S background; t=\$(date +%s); for i in \$(seq 30); do [ -f \$E ] || break; sleep 0.1; done; echo "off again: entry \$(ls \$E 2>/dev/null | wc -l)"
while runs && [ \$((\$(date +%s) - t)) -lt 40 ]; do sleep 0.2; done; echo "off again: ended after \$((\$(date +%s) - t)) s"
\$CLI stop
IN
  timeout 180 dbus-run-session --config-file=$T/data/bus.conf -- bash $D/inner.sh > $D/out.txt 2>&1
  chk "background off: no entry, the broker ends" "grep -qx 'off: runs no entry 0' $D/out.txt"
  chk "only 1, only of the starter" "grep -q 'wrong value rc [1-9]' $D/out.txt && grep -q 'another package rc [1-9]' $D/out.txt"
  chk "on: the entry at once, the broker stays" "grep -qx 'on: entry 1' $D/out.txt && grep -qx 'on: runs yes' $D/out.txt"
  chk "a new version replaces it" "grep -qx 'replaced: runs yes entry 1' $D/out.txt"
  chk "stop ends it until the next start, the entry stays" "grep -qx 'stopped: runs no entry 1' $D/out.txt"
  chk "with the session: it starts and stays" "grep -qx 'boot: runs yes' $D/out.txt"
  chk "off: the entry goes, it ends after 10 s" "grep -qx 'off again: entry 0' $D/out.txt && grep -qE 'off again: ended after ([89]|1[0-4]) s' $D/out.txt"
}

# thread priority (jni/ahlprio.c, jni/prio.c, ahl.Priority) at niceness 19: io.github.jimbambuli.ahl.mod's prio command (PRIO_N=100:
# 100 timed raises); system bus: the fake NetworkManager's (no rtkit), PRIO_SYSTEM_BUS: another (a machine's rtkit)
prio() {
  run prio <<'IN'
[ -n "$PRIO_SYSTEM_BUS" ] && export AHL_SYSTEM_BUS=$PRIO_SYSTEM_BUS
start broker
am prio$PRIO_N; has 150 'MOD prio done' $L
IN
  local L=$O/prio/log/$P.log BL=$O/prio/broker.log
  chk "thread priority: lowering is the kernel's" "grep -q 'MOD prio lower 19' $L"
  chk "... raising succeeds (rtkit, else the nearest allowed niceness)" "grep -q 'MOD prio raise ok' $L"
  chk "... the broker asked for that thread" "grep -q 'broker: thread priority of uid 10140 pid [0-9]* tid [0-9]* to 0: -\?[0-9]* ' $BL"
  chk "... the broker's own threads" "grep -q 'broker: thread priority of its thread' $BL"
  chk "... 50 HandlerThreads at once from niceness 19 all run" "grep -q 'MOD prio burst 50 of 50 running' $L"
  chk "... a thread of another process: SecurityException" "grep -q 'MOD prio other process SecurityException' $L"
}

# a binder of one app handed to another through the broker (RpcForwarder): its death reaches the receiver as the kernel
# binder delivers it (BC_REQUEST_DEATH_NOTIFICATION of a dead node: at once); io.github.jimbambuli.ahl.mod's pass command, C = io.github.jimbambuli.ahl.mod2
pass() {
  run pass <<'IN'
start broker
am pass; has 60 'MOD pass after (linked|linkToDeath)' $L2
sleep 2
IN
  local L=$O/pass/log/$P.log L2=$O/pass/log/${P}2.log
  chk "a binder handed on, its process ends right after: the receiver hears binderDied" "grep -q 'MOD pass during linked' $L2 && grep -q 'MOD pass during binderDied' $L2"
  chk "a binder dead before it is handed on: its obituary at once, linkToDeath says DEAD_OBJECT" "grep -q 'MOD pass own binderDied true' $L && grep -q 'MOD pass after alive false' $L2 && grep -q 'MOD pass after linkToDeath DeadObjectException' $L2"
}

# the shell's permissions (ahl.Instrument.Delegate) only for the shell's instrumentations: io.github.jimbambuli.ahl.mod's shell command
shell() {
  run shell <<'IN'
start broker
am shell; has 60 'MOD shell forceStopPackage' $L
IN
  local L=$O/shell/log/$P.log
  chk "an app asking for the shell's permissions: SecurityException" "grep -q 'MOD shell startDelegateShellPermissionIdentity SecurityException' $L"
  chk "an app force-stopping another: SecurityException" "grep -q 'MOD shell forceStopPackage SecurityException' $L"
  chk "an app injecting a key into its own window: SecurityException" "grep -q 'MOD shell injectInputEvent SecurityException' $L"
  chk "an app asking how many users could be added: SecurityException" "grep -q 'MOD shell users SecurityException' $L"
}

# LauncherApps (ahl.Launcher, started on first use): io.github.jimbambuli.ahl.mod's launcher command
launcher() {
  run launcher <<'IN'
start broker
am launcher; has 60 'MOD launcher shortcuts' $L
IN
  local L=$O/launcher/log/$P.log
  chk "launcher apps: its own launcher activity, package enabled, no shortcut host" "grep -q 'MOD launcher own 1 io.github.jimbambuli.ahl.mod.Main enabled true host false' $L"
  chk "... shortcuts without the host permission: SecurityException" "grep -q 'MOD launcher shortcuts SecurityException' $L"
}

# AccountManager (AOSP's AccountManagerService): io.github.jimbambuli.ahl.mod has no authenticator; the secrets of another type are not its
account() {
  run account <<'IN'
start broker
am account; has 60 'MOD account password' $L
IN
  local L=$O/account/log/$P.log
  chk "accounts: none of a type nobody authenticates, no authenticator of its own" "grep -q 'MOD account types 0 accounts 0' $L"
  chk "... the password of another app's account type: SecurityException" "grep -q 'MOD account password SecurityException' $L"
}

# app usage limits (Usage: AppTimeLimitController): observing other apps' usage is not an app's (OBSERVE_APP_USAGE, SUSPEND_APPS)
usage() {
  run usage <<'IN'
start broker
am usage; has 60 'MOD usage limit' $L
IN
  local L=$O/usage/log/$P.log
  chk "usage observers: an app registering one: SecurityException" "grep -q 'MOD usage observer SecurityException' $L"
  chk "... and a usage limit: SecurityException" "grep -q 'MOD usage limit SecurityException' $L"
}

# a HAL of the Android world (ahl.Hals): AOSP's unchanged light HAL of the device build (bionic) starts on the first lookup
# of its declared instance, in a sandbox of its own, and adds the instance over /dev/socket/rpc_servicemanager as its init
# user (nobody); AOSP's LightsService runs on it (dumpsys lights: the HAL's three lights)
hal() {
  run hal <<'IN'
start broker
sleep 2; grep -q 'hals: started' $D/broker.log && echo "HAL before its lookup"
${AHL_BOX:-bash $B/box.sh} am cmd dumpsys lights > $D/dumpsys.txt 2>&1
sleep 1; grep -q 'ILights/default died' $D/broker.log || echo "HAL running"
IN
  local D=$O/hal
  chk "hal: not started before its instance is looked up" "! grep -q 'HAL before' $D/out.txt"
  chk "... its instance declared, added by its init user's uid" "grep -q 'hals: android.hardware.light.ILights/default added by uid 9999' $D/broker.log"
  chk "... LightsService on it" "grep -q '^Service: aidl' $D/dumpsys.txt && [ \$(grep -c '^  Light id=[123] ordinal=[123] color=00000000' $D/dumpsys.txt) = 3 ]"
  chk "... the HAL process stays" "grep -q 'HAL running' $D/out.txt && [ \$(grep -c 'hals: started' $D/broker.log) = 1 ]"
}

for p in $PARTS; do $p & done; wait
cat $O/summary.txt
! grep -q '^FAIL' $O/summary.txt
