#!/bin/bash
# life.sh TREE OUTDIR [PART...] : the broker's life in the Flatpak (command apk-starter), in a private headless session
#   survive  it outlives the command (its instance, its pipe), has none of its variables; stop from another instance
#   double   20 cold starts, two commands at once; idle: it ends 10 s after the last command; guard: kill -9 -1 only in
#            the broker's own instance; portal: the world ends with the session's Flatpak portal (no new sandbox)
#   update   FP_UPDATE (a command that installs another commit of FP_REF) while an app runs, and while none does
#   boot     the Background portal (a fake): asked when an alarm stands, entry gone at the end, alarms taken over after a hard end, a boot of the machine, refusal
#   ready    "background" through the (fake) portal: asked at once, also after an earlier no; the broker stays; off: the entry goes, it ends
#   entry    the other way (AHL_AUTOSTART a directory, as natively): the entry is written and goes
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); shift 2; F=$(cd $(dirname $0) && pwd -P); export PARTS=${*:-survive double idle guard portal update boot ready entry}
RUN=$O/run; [ -d $RUN ] && weg $RUN > /dev/null; mkdir -p $RUN/xdg $RUN/home/.config $RUN/fs; chmod 700 $RUN/xdg; R=$O/summary.txt; : > $R
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config XDG_CACHE_HOME=$RUN/home/.cache
export LANG=C.UTF-8 AHL_HOME=$RUN/w T O F R RUN W=$RUN/w AHL_INPUT= AHL_PIPEWIRE= AHL_PULSE= AHL_DESKTOP_DATA= AHL_AUTOSTART= AHL_STARTER_APK=/nonexistent
mkdir -p $W; cp $T/broker/mod.apk $W/; cat > $RUN/inner.sh <<'IN'
kwin_wayland --virtual --no-lockscreen --socket ahl --width 1280 --height 800 > $O/kwin.log 2>&1 & KP=$!
for i in $(seq 50); do [ -S $XDG_RUNTIME_DIR/ahl ] && break; sleep 0.2; done; export WAYLAND_DISPLAY=ahl
P=io.github.jimbambuli.ahl.mod L=$W/log/io.github.jimbambuli.ahl.mod.log
export DBUS_SYSTEM_BUS_ADDRESS=$DBUS_SESSION_BUS_ADDRESS   # of the instances the portal starts: never the machine's own
portal() { /usr/libexec/flatpak-portal > $O/portal.log 2>&1 & PP=$!; sleep 1; }; portal
cli() { FP_COMMAND=apk-starter FP_PORTAL=1 bash $F/fprun.sh "$@"; }
box() { AHL_RUN=$W/run AHL_REG=$W/reg AHL_AM_URL=$1 FP_COMMAND=ahl-box bash $F/fprun.sh am $P 1 >> $O/am.txt 2>&1; }
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1"; fi >> $R; }
runs() { [ -e $W/broker.lock ] && ! flock -n $W/broker.lock true; }
until_() { local n=$(($1 * 5)); shift; for i in $(seq $n); do eval "$*" && return 0; sleep 0.2; done; return 1; }
# what is left of it: instances, their proxies, VMs, flatpak-spawn that were not there before the test; of this run only (other
# runs may be on the machine at the same time): descendants of LIFE_ROOT, which also takes in what lost its parent here
ours() { local p=$1; while [ "$p" -gt 1 ]; do [ "$p" = "$LIFE_ROOT" ] && return 0; p=$(awk '/^PPid:/ {print $2}' /proc/$p/status 2>/dev/null); [ -n "$p" ] || return 1; done; return 1; }
procs() { local p; for p in $(pgrep -u $(id -u) 'bwrap|xdg-dbus-proxy|dalvikvm64|main|flatpak-spawn|spawn|apk-starter'); do ours $p && echo $p; done; }
BEFORE=" $(echo $(procs)) "
left() { local p n=0; for p in $(procs); do case $BEFORE in *" $p "*) ;; *) n=$((n+1)); ps -o pid=,args= -p $p | cut -c1-150 >> $O/left.txt;; esac; done; echo $n; }
gone() { until_ 5 '[ $(left) = 0 ]' && [ -z "$(ls $W/run/sock 2>/dev/null)$(find $W/run/zyg -type s 2>/dev/null)" ]; }
serving() { grep -c 'broker: serving /' $W/log/broker.log; }
x=$(ONLYFIRST=1 cli install $W/mod.apk 2> $O/install.err); chk "install" "[ '$x' = Success ]"
for p in $PARTS; do case $p in
survive)
  x=$(timeout 60 env ONLYFIRST=1 AHL_HOME=$W FP_COMMAND=apk-starter FP_PORTAL=1 bash $F/fprun.sh start $P 2>&1); rc=$?; echo "$x" > $O/start.txt
  chk "start returns, its output is closed" "[ $rc = 0 ]"
  chk "the app runs after the command" "until_ 20 grep -q activityResumed $W/log/broker.log && sleep 3 && runs"
  bp=$(pgrep -u $(id -u) -f "dalvikvm64.*ahl.D broker /data/app $W/run/sock" | head -1)
  chk "no variable of the command" "[ -n '$bp' ] && ! tr '\0' '\n' < /proc/$bp/environ | grep -q ONLYFIRST"
  chk "the session's variables" "tr '\0' '\n' < /proc/$bp/environ | grep -q '^WAYLAND_DISPLAY='"
  echo "processes_while_it_runs=$(left)" >> $O/times.txt; : > $O/left.txt; chk "they are seen" "grep -qE 'while_it_runs=[1-9]' $O/times.txt"
  cli list > $O/list.txt 2>&1; chk "a second instance" "grep -q '^$P ' $O/list.txt"
  s=$(date +%s%N); cli stop > $O/stop.txt 2>&1; chk "stop from a second instance" "grep -q '^stopped' $O/stop.txt"; echo "stop_ms=$(( ($(date +%s%N)-s)/1000000 ))" >> $O/times.txt
  chk "nothing is left" gone;;
double)
  n=0; for i in $(seq 20); do
    cli list > $O/d1.txt 2>&1 & A=$!; cli list > $O/d2.txt 2>&1; b=$?; wait $A; a=$?
    if [ $a = 0 ] && [ $b = 0 ] && [ "$(serving)" = 1 ] && cli stop > $O/dstop.txt 2>&1; then n=$((n+1)); else cp $W/log/broker.log $O/double-$i.log; cat $O/d[12].txt >> $O/double-$i.txt; cli stop > /dev/null 2>&1; fi
  done; chk "20 double starts ($n)" "[ $n = 20 ]"; chk "nothing is left" gone;;
idle)
  cli list > /dev/null 2>&1; s=$(date +%s); until_ 30 '! runs'; e=$(( $(date +%s)-s )); echo "idle_end_s=$e" >> $O/times.txt
  chk "ends when idle ($e s)" "! runs && [ $e -ge 8 ] && grep -q 'nothing to do' $W/log/broker.log"; chk "nothing is left" gone
  cli list > /dev/null 2>&1; box finish; chk "an app's start through the shell" "until_ 20 \"grep -q 'cmd finish' $L\""
  chk "ends after the last app" "until_ 70 '! runs'"; chk "nothing is left" gone;;
guard)   # the internal command started in the caller's own instance: what else runs there survives it
  mkdir -p $RUN/fs/g; cat > $RUN/fs/g.sh <<G
sleep 1000 & S=\$!
AHL_HOME=$RUN/fs/g timeout 60 bash /app/ahl/broker/apk-starter broker "\$(readlink /proc/self/ns/pid)"
AHL_HOME=$RUN/fs/g timeout 60 bash /app/ahl/broker/apk-starter broker
kill -0 \$S && echo alive; kill \$S
G
  FP_FILESYSTEMS=$RUN/fs FP_COMMAND=bash bash $F/fprun.sh $RUN/fs/g.sh > $O/guard.txt 2>&1
  chk "no kill -9 -1 in the caller's instance" "grep -q '^alive' $O/guard.txt && [ \$(grep -c 'nothing to do' $O/guard.txt) = 2 ]";;
portal)
  # as a desktop ends its session: its services stop (KDE's plasma-shutdown stops flatpak-portal.service before the reboot)
  cli start $P > /dev/null 2>&1; until_ 20 grep -q activityResumed $W/log/broker.log; kill $PP; wait $PP
  chk "the session's Flatpak portal ends: the world shuts down as a device (ahl.SessionEnd)" \
    "until_ 30 '! runs' && grep -q 'session end: the session.s Flatpak portal ended' $W/log/broker.log && grep -q 'ShutdownThread: Performing low-level shutdown' $W/log/system.log"
  chk "... and starts no sandbox after it (no new portal)" "! sed -n '/session end: /,\$p' $W/log/broker.log | grep -q 'hals: started\|forked by AOSP.s zygote'"
  portal; : > $O/left.txt; left > /dev/null; sed 's/^/after the portal: /' $O/left.txt >> $O/times.txt
  chk "... no process of the world is left" "! grep -q dalvikvm64 $O/left.txt"
  # known: the empty outer bwrap of a sub-sandbox stays when the portal that watched it is gone
  for q in $(awk '/ bwrap --args/ {print $1}' $O/left.txt | sort -u); do kill -9 $q; done; chk "nothing else is left" gone;;
update) [ -n "$FP_UPDATE" ] || { echo "FAIL FP_UPDATE not set" >> $R; continue; }
  cli start $P > /dev/null 2>&1; v=$(cat $W/run/version); eval "$FP_UPDATE" > $O/update.txt 2>&1
  cli list > $O/u1.txt 2>&1; chk "update while an app runs: told, the previous one goes on" "grep -q 'was updated' $O/u1.txt && grep -q '^$P ' $O/u1.txt && [ '$v' = \$(cat $W/run/version) ]"
  for q in $(pgrep -u $(id -u) -f "zygote $P "); do ours $q || continue; case $BEFORE in *" $q "*) ;; *) kill -9 $q;; esac; done; sleep 2;   # the app crashed
  cli list > $O/u2.txt 2>&1
  chk "no app has work: the new one at once" "! grep -q 'was updated' $O/u2.txt && grep -q '^$P ' $O/u2.txt && [ '$v' != \$(cat $W/run/version) ] && [ $(serving) = 1 ]"
  cli stop > /dev/null 2>&1; chk "nothing is left" gone;;
boot) cli stop > /dev/null 2>&1   # a broker without autostart
  python3 -I $F/../tests/smoke/portalfake.py $O/refuse > $O/bg.txt 2>&1 & BG=$!; export AHL_AUTOSTART=portal; sleep 1; n() { grep -c "RequestBackground.*'autostart': $1" $O/bg.txt; }
  cli list > /dev/null 2>&1; box finish; until_ 20 "grep -q 'cmd finish' $L"; sleep 12; chk "not asked without a reason" "[ $(n True) = 0 ]"
  box alarm,finish; chk "asked when an alarm stands" "until_ 25 '[ \$(n True) = 1 ]' && grep -q \"'commandline': \['apk-starter', 'boot'\]\" $O/bg.txt"
  B=$(grep -c 'manifest io.github.jimbambuli.ahl.mod android.intent.action.BOOT' $L)
  flatpak kill ${FP_REF%%//*}; until_ 10 '! runs'; cli boot > $O/boot.txt 2>&1
  chk "after a hard end: the next broker takes the alarm over" "grep -q 'alarm of $P taken over' $W/log/broker.log && until_ 45 \"grep -q 'alarm fired rtc' $L\""
  chk "no second BOOT_COMPLETED, no window" "sleep 2; [ \$(grep -c 'manifest io.github.jimbambuli.ahl.mod android.intent.action.BOOT' $L) = $B ] && ! grep -q activityResumed $W/log/broker.log"
  chk "ends when nothing stands, the entry goes" "until_ 80 '! runs' && [ \$(n False) = 1 ]"; chk "nothing is left" gone
  cli list > /dev/null 2>&1; box alarm,finish; until_ 25 '[ $(n True) = 2 ]'; cli stop > /dev/null 2>&1
  python3 -I - $W/broker/system <<'PY'
import sys
d=sys.argv[1]; i=open(d+'/boot_id').read().strip(); o='0'+i[1:] if i[0]!='0' else '1'+i[1:]
for f,e in (('schedule','utf-16-le'),('boot_id','ascii')):
    b=open(d+'/'+f,'rb').read(); assert i.encode(e) in b,f; open(d+'/'+f,'wb').write(b.replace(i.encode(e),o.encode(e)))
PY
  cli boot > $O/boot2.txt 2>&1; chk "after a boot of the machine: BOOT_COMPLETED once, the alarm is gone, the entry goes" "until_ 20 '[ \$(grep -c \"manifest io.github.jimbambuli.ahl.mod android.intent.action.BOOT\" $L) = $((B+1)) ]' && ! grep -q 'taken over' $W/log/broker.log && until_ 80 '! runs' && [ \$(n False) = 2 ]"
  touch $O/refuse; cli list > /dev/null 2>&1; box alarm,finish; chk "refused" "until_ 25 '[ \$(n True) = 3 ]' && sleep 1 && [ -e $W/broker/system/autostart-refused ]"; chk "ends" "until_ 130 '! runs'"
  cli list > /dev/null 2>&1; box alarm,finish; sleep 15; chk "never asked again" "[ $(n True) = 3 ] && [ $(n False) = 2 ]"; cli stop > /dev/null 2>&1; kill $BG; find $O/refuse -delete;;
ready) cli stop > /dev/null 2>&1; find $W/broker/system \( -name 'autostart-*' -o -name schedule \) -delete   # the alarm of the part before
  python3 -I $F/../tests/smoke/portalfake.py $O/refuse2 > $O/bg2.txt 2>&1 & BG=$!; export AHL_AUTOSTART=portal; sleep 1; n2() { grep -c "RequestBackground.*'autostart': $1" $O/bg2.txt; }
  S=io.github.jimbambuli.apkstarter; on() { cli shell config put $S background 1 > $O/on.txt 2>&1; }
  touch $O/refuse2; on; chk "asked at once, refused" "until_ 5 '[ \$(n2 True) = 1 ]' && until_ 5 '[ -e $W/broker/system/autostart-refused ]'"
  sleep 14; chk "stays all the same" runs
  find $O/refuse2 -delete; cli shell config put $S background > /dev/null 2>&1; on; chk "switched on again: asked again" "until_ 5 '[ \$(n2 True) = 2 ]' && until_ 5 '[ -e $W/broker/system/autostart-entry ]'"
  cli stop > /dev/null 2>&1; cli boot > /dev/null 2>&1; sleep 14; chk "with the session: starts and stays" runs
  cli shell config put $S background > /dev/null 2>&1; chk "off: the entry goes, it ends" "until_ 8 '[ \$(n2 False) = 1 ]' && until_ 20 '! runs' && [ ! -e $W/broker/system/autostart-entry ]"; chk "nothing is left" gone
  kill $BG;;
entry) cli stop > /dev/null 2>&1; mkdir -p $W/as; export AHL_AUTOSTART=$W/as; e=$W/as/io.github.Jimbambuli.ApkStarter.desktop
  cli list > /dev/null 2>&1; box alarm,finish; chk "entry written" "until_ 25 '[ -s $e ]' && grep -q '^Exec=/app/ahl/broker/apk-starter boot$' $e"
  chk "entry gone at the end" "until_ 130 '! runs' && [ ! -e $e ]";;
esac; done
kill $PP $KP; wait
IN
# LIFE_ROOT: a child subreaper around the session, so that what an ended parent leaves behind stays below it (and is reaped)
nice -n 19 python3 -I -c '
import ctypes, os, sys
ctypes.CDLL(None).prctl(36, 1, 0, 0, 0)   # PR_SET_CHILD_SUBREAPER
os.environ["LIFE_ROOT"] = str(os.getpid()); c = os.fork()
if c == 0: os.execvp(sys.argv[1], sys.argv[1:])
while True:
    p, s = os.waitpid(-1, 0)
    if p == c: sys.exit(os.waitstatus_to_exitcode(s))' dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
cat $R $O/times.txt; ! grep -q '^FAIL' $R
