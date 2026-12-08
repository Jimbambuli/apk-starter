#!/bin/bash
# Broker smoke test on an assembled tree: broker, then the shell client "am" (PackageManager queries, permission checks,
# latency, startActivity io.github.jimbambuli.ahl.hello), which makes the broker start the app in a new process up to onResume. Checks
# include a provider of a second app (io.github.jimbambuli.ahl.prov: query/call forwarded by the broker with the caller's uid; pid 0, as
# the caller has none in the receiver's pid namespace) and the apps' own pid namespaces (only its app's processes visible), broadcasts
# (registered, PendingIntent, ordered to a manifest receiver of io.github.jimbambuli.ahl.prov with result) and a started+bound service;
# signatures as apps see them (signed test APKs) and no signature spoofing for io.github.jimbambuli.ahl.hello, which asks for it (not microG),
# not even with a decision that grants it.
# usage: smoke.sh TREE OUTDIR [LOOPS]   exit 0 if the checks pass; logs OUTDIR/{broker,am,app}.log, OUTDIR/summary.txt
T=$1; O=$2; L=${3:-1000}
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
export AHL_A=$(readlink -f $T/art) AHL_S=$(readlink -f $T/system) AHL_B=$(readlink -f $T/broker)
export AHL_BIO=$(readlink -f $T/bionic) AHL_DGT=$(readlink -f $T/digitalis)   # native libraries of apps
export AHL_RUN=$O/run AHL_REG=$O/reg HOME=$O/run LANG=C.UTF-8
mkdir -p $AHL_RUN $AHL_REG/io.github.jimbambuli.ahl.hello $AHL_REG/io.github.jimbambuli.ahl.prov
[ -d ${AHL_RUN%/*}/apps ] && weg ${AHL_RUN%/*}/apps $AHL_RUN/sock > /dev/null
cp $AHL_B/hello.apk $AHL_REG/io.github.jimbambuli.ahl.hello/base.apk; cp $AHL_B/prov.apk $AHL_REG/io.github.jimbambuli.ahl.prov/base.apk
# registry: package, uid, the user's runtime-permission decisions (normal permissions follow the protection level)
echo "io.github.jimbambuli.ahl.hello 10123 android.permission.CAMERA=granted android.permission.RECORD_AUDIO=denied android.permission.FAKE_PACKAGE_SIGNATURE=granted
io.github.jimbambuli.ahl.prov 10124" > $AHL_REG/packages.conf
B=$AHL_B
bash $B/box.sh broker 2> $O/broker.log &
BP=$!
for i in $(seq 300); do [ -S $AHL_RUN/sock/shell.sock ] && grep -q 'broker: serving /' $O/broker.log && break; kill -0 $BP 2>/dev/null || break; sleep 0.1; done
[ -S $AHL_RUN/sock/shell.sock ] && bash $B/box.sh am io.github.jimbambuli.ahl.hello $L headless 2> $O/am.log
AL=${AHL_RUN%/*}/log/io.github.jimbambuli.ahl.hello.log
for i in $(seq 300); do grep -q 'HELLO onResume wall' $AL 2>/dev/null && break; sleep 0.1; done
# what the checks below look at and arrives after the app's own steps (the bound service of io.github.jimbambuli.ahl.prov and its
# stop, the provider's process publishing, the broadcasts): waited for, at most 30 s; then the app reports back (activityIdle)
for i in $(seq 300); do grep -q 'HELLO service connected' $AL 2>/dev/null && grep -q 'PING x=pending' $AL && grep -q 'ordered result from io.github.jimbambuli.ahl.prov' $AL \
  && grep -q 'published provider io.github.jimbambuli.ahl.prov ' $O/broker.log && grep -q 'service io.github.jimbambuli.ahl.prov/io.github.jimbambuli.ahl.hello.Svc stopped' $O/broker.log \
  && break; sleep 0.1; done
sleep 1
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
  && grep -q 'published provider io.github.jimbambuli.ahl.prov (io.github.jimbambuli.ahl.hello.Prov) from uid 10124' $O/broker.log \
  && grep -q 'provider private: SecurityException' $O/app.log \
  && grep -q 'service provider getType = vnd.android.cursor.item/vnd.ahl.answer' $O/app.log \
  && grep -q 'service provider query = answer=42 caller 10123' $O/app.log \
  && P=$(sed -n 's/.*own pid \([0-9]*\) uid 10123 processes visible [1-9]$/\1/p' $O/app.log | head -1) && [ -n "$P" ] \
  && grep -q "service provider call = ping/x from uid 10123 pid 0 (own pid [1-9][0-9]*)" $O/app.log \
  && grep -q 'broadcast registered got io.github.jimbambuli.ahl.hello.PING x=direct' $O/app.log \
  && grep -q 'broadcast registered got io.github.jimbambuli.ahl.hello.PING x=pending' $O/app.log \
  && grep -q 'ordered result from io.github.jimbambuli.ahl.prov' $O/app.log \
  && grep -q "service connected io.github.jimbambuli.ahl.hello.Svc answers uid 10123 pid 0 (service pid [1-9][0-9]*)" $O/app.log \
  && grep -q 'service io.github.jimbambuli.ahl.prov/io.github.jimbambuli.ahl.hello.Svc stopped' $O/broker.log \
  && grep -q 'settings screen_off_timeout=60000 window_animation_scale=1.0 android_id=set ([0-9a-f]\{16\}) system write SecurityException' $O/app.log \
  && grep -q 'checkSelfPermission(android.permission.FAKE_PACKAGE_SIGNATURE) = DENIED' $O/app.log \
  && grep -q 'signature io.github.jimbambuli.ahl.hello signatures a40da80a59d170ca signingInfo a40da80a59d170ca' $O/app.log
