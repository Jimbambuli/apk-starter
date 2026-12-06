#!/bin/bash
# Broker smoke test on an assembled tree: broker, then the shell client "am" (PackageManager queries, permission checks,
# latency, startActivity org.wegc.hello), which makes the broker start the app in a new process up to onResume. Checks
# include a provider of a second app (org.wegc.prov: query/call forwarded by the broker with the caller's uid and pid) and
# the apps' own pid namespaces (pids from the broker, the caller's as it sees itself; only its app's processes visible), broadcasts
# (registered, PendingIntent, ordered to a manifest receiver of org.wegc.prov with result) and a started+bound service;
# signatures as apps see them (signed test APKs) and no signature spoofing for org.wegc.hello, which asks for it (not microG),
# not even with a decision that grants it.
# usage: smoke.sh TREE OUTDIR [LOOPS]   exit 0 if the checks pass; logs OUTDIR/{broker,am,app}.log, OUTDIR/summary.txt
T=$1; O=$2; L=${3:-1000}
export WEGC_SYSTEM_BUS=${WEGC_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
export WEGC_A=$(readlink -f $T/art) WEGC_S=$(readlink -f $T/system) WEGC_B=$(readlink -f $T/broker)
export WEGC_BIO=$(readlink -f $T/bionic) WEGC_DGT=$(readlink -f $T/digitalis)   # native libraries of apps
export WEGC_RUN=$O/run WEGC_REG=$O/reg HOME=$O/run LANG=C.UTF-8
mkdir -p $WEGC_RUN $WEGC_REG/org.wegc.hello $WEGC_REG/org.wegc.prov
[ -d ${WEGC_RUN%/*}/apps ] && weg ${WEGC_RUN%/*}/apps $WEGC_RUN/sock > /dev/null
cp $WEGC_B/hello.apk $WEGC_REG/org.wegc.hello/base.apk; cp $WEGC_B/prov.apk $WEGC_REG/org.wegc.prov/base.apk
# registry: package, uid, the user's runtime-permission decisions (normal permissions follow the protection level)
echo "org.wegc.hello 10123 android.permission.CAMERA=granted android.permission.RECORD_AUDIO=denied android.permission.FAKE_PACKAGE_SIGNATURE=granted
org.wegc.prov 10124" > $WEGC_REG/packages.conf
B=$WEGC_B
bash $B/box.sh broker 2> $O/broker.log &
BP=$!
for i in $(seq 300); do [ -S $WEGC_RUN/sock/shell.sock ] && grep -q 'broker: serving' $O/broker.log && break; kill -0 $BP 2>/dev/null || break; sleep 0.1; done
[ -S $WEGC_RUN/sock/shell.sock ] && bash $B/box.sh am org.wegc.hello $L headless 2> $O/am.log
AL=${WEGC_RUN%/*}/log/org.wegc.hello.log
for i in $(seq 300); do grep -q 'HELLO onResume wall' $AL 2>/dev/null && break; sleep 0.1; done
for i in $(seq 100); do grep -q 'HELLO service connected' $AL 2>/dev/null && break; sleep 0.1; done   # bound service of org.wegc.prov
sleep 1   # let the app report back (activityResumed/activityIdle), the remaining broadcasts arrive
VM=$(grep -o 'broker pid [0-9]*' $O/broker.log | head -1 | cut -d' ' -f3)
[ -n "$VM" ] && grep -E '^(VmRSS|VmHWM|Threads)' /proc/$VM/status | tr -s ' \t' ' ' | tr '\n' ' ' > $O/broker-status.txt
kill $BP 2>/dev/null; wait $BP 2>/dev/null
cp $AL $O/app.log 2>/dev/null
{ grep -E '^D ' $O/broker.log; grep -E '^D |Exception' $O/am.log; grep -E 'HELLO|^D |Exception|FATAL' $O/app.log | head -40
  echo "broker status: $(cat $O/broker-status.txt 2>/dev/null)"; } | cut -c1-400 > $O/summary.txt
grep -E 'onResume|startActivity|attachApplication|activityResumed|FATAL|UNIMPLEMENTED' $O/summary.txt | cut -c1-200
grep -q 'HELLO onResume' $O/app.log && grep -q "attachApplication seq 1 from pid [0-9]* uid 10123 (cleared: uid $(id -u)" $O/broker.log \
  && grep -q 'checkSelfPermission(android.permission.CAMERA) = GRANTED' $O/app.log \
  && grep -q 'checkSelfPermission(android.permission.RECORD_AUDIO) = DENIED' $O/app.log \
  && grep -q 'activity_task.startActivity from uid 2000' $O/broker.log \
  && grep -q 'published provider org.wegc.prov (org.wegc.hello.Prov) from uid 10124' $O/broker.log \
  && grep -q 'provider private: SecurityException' $O/app.log \
  && grep -q 'service provider getType = vnd.android.cursor.item/vnd.wegc.answer' $O/app.log \
  && grep -q 'service provider query = answer=42 caller 10123' $O/app.log \
  && P=$(sed -n 's/.*own pid \([0-9]*\) uid 10123 processes visible [1-9]$/\1/p' $O/app.log | head -1) && [ -n "$P" ] \
  && grep -q "service provider call = ping/x from uid 10123 pid $P (own pid [0-9]*)" $O/app.log \
  && ! grep -q "service provider call = ping/x from uid 10123 pid $P (own pid $P)" $O/app.log \
  && grep -q 'broadcast registered got org.wegc.hello.PING x=direct' $O/app.log \
  && grep -q 'broadcast registered got org.wegc.hello.PING x=pending' $O/app.log \
  && grep -q 'ordered result from org.wegc.prov' $O/app.log \
  && grep -q "service connected org.wegc.hello.Svc answers uid 10123 pid $P (service pid [0-9]*)" $O/app.log \
  && ! grep -q "service connected org.wegc.hello.Svc answers uid 10123 pid $P (service pid $P)" $O/app.log \
  && grep -q 'service org.wegc.prov/org.wegc.hello.Svc stopped' $O/broker.log \
  && grep -q 'settings screen_off_timeout=60000 window_animation_scale=1.0 android_id=set ([0-9a-f]\{16\}) system write SecurityException' $O/app.log \
  && grep -q 'checkSelfPermission(android.permission.FAKE_PACKAGE_SIGNATURE) = DENIED' $O/app.log \
  && grep -q 'signature org.wegc.hello signatures a40da80a59d170ca signingInfo a40da80a59d170ca' $O/app.log
