# Smoke test "dexopt" (sourced by pkg.sh; dexopt.sh). Results in $O/summary.txt.
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi; }
ok=0
DX=$AHL_DEXOPT P=io.github.jimbambuli.ahl.split PD=$AHL_HOME/reg/$P BL=$AHL_HOME/log/broker.log L=$APPSLOG/$P.log OAT=$AHL_HOME/reg/$P/oat
end() { $CLI stop > /dev/null 2>&1; cp $BL $O/broker-$1.log; }
# the broker's own mappings (its apps' are theirs: SPLIT maps)
maps() { local p=$(grep -o 'broker pid [0-9]*' $BL | grep -o '[0-9]*'); cat /proc/$p/maps > $O/maps-$1.txt; }
procs() { pgrep -fc "dex2oat64.*$DX.*$1" || true; }   # of this run only: the image dir is below $DX (others may build at the same time)
run() { for f in $APPSLOG/$P*.log; do [ -f $f ] && : > $f; done; $CLI start $P > $O/start-$1.txt 2>&1; waitlog $L 'SPLIT maps app' 60
  for i in $(seq 100); do cat $APPSLOG/$P.*.log 2>/dev/null | grep -qa 'SPLIT maps iso' && break; sleep 0.1; done; cat $APPSLOG/$P*.log > $O/app-$1.log; }

# 1 first start: the app runs without waiting for the image; a broker killed while it is made
mkdir -p $PD; cp $T/broker/split.apk $PD/base.apk; cp $T/broker/split_de.apk $PD/split_config.de.apk
echo "$P 10150 started" > $AHL_HOME/reg/packages.conf
$CLI start $P > $O/start-1.txt 2>&1; waitlog $L 'SPLIT maps app' 60; cp $L $O/app-1.log
p=$(grep -o 'broker pid [0-9]*' $BL | grep -o '[0-9]*'); cp $BL $O/broker-1.log
for i in $(seq 50); do [ -e $DX/.tmp-*/x86_64/boot.oat ] && break; sleep 0.1; done
ls -d $DX/.tmp-* > $O/tmp-killed.txt 2>&1; kill -9 $p; sleep 1; procs boot.art > $O/left-killed.txt; flock -n $AHL_HOME/broker.lock true && echo gone >> $O/left-killed.txt
# 2 the next one makes it, and the packages' code
$CLI list > /dev/null; waitlog $BL "dexopt: boot image .* made" 120; waitlog $BL "dexopt: $P speed, 2 files" 120; ls -A $DX > $O/dx-2.txt; ls -s $DX/*/fontmap > $O/fontmap.txt 2>&1; end 2
ls $OAT/x86_64 > $O/oat-2.txt; K=$(ls $DX | grep -E '^[0-9a-f]{32}$')
# 3 with both
$CLI list > /dev/null; run 3; maps 3; end 3
# 4 an install compiles before its result
$CLI uninstall $P > $O/un-4.txt 2>&1; [ -e $PD ] && echo left || echo gone > $O/gone-4.txt
$CLI install $T/broker/split.apk $T/broker/split_de.apk > $O/install-4.txt 2>&1; cat $OAT/state > $O/state-4.txt; run 4; end 4
# ... an app without code, started while others are compiled: verified first, compiled later
{ $CLI uninstall $P; $CLI install $T/broker/split.apk $T/broker/split_de.apk; $CLI stop; } > /dev/null 2>&1; find $AHL_HOME/reg -path '*/oat*' -depth -delete
run 4b; cp $OAT/state $O/state-4b.txt; waitlog $BL "dexopt: $P speed" 120; end 4b
# 5 broken files: the app starts. The damage is the same in every run: bytes of a compressed jar of the tree
JAR=$T/system/framework/framework.jar
for b in odex vdex; do dd if=$JAR of=$OAT/x86_64/base.$b bs=4096 skip=50 count=1 conv=notrunc status=none; $CLI list > /dev/null; run 5-$b; end 5-$b; done
dd if=$JAR of=$DX/$K/x86_64/boot.art bs=4096 skip=100 seek=100 count=244 conv=notrunc status=none; $CLI list > $O/list-5.txt 2>&1
# not the failed start that was to come: what runs then (once seen: the broker did not answer within 30 s, F2f4)
waitlog $O/list-5.txt 'did not' 40 > /dev/null; grep -q 'did not start' $O/list-5.txt || { ps -eo pid,ppid,pgid,stat,wchan:32,etimes,args > $O/ps-5.txt; cp $BL $O/broker-5-first.log; }
$CLI list > $O/list-5b.txt 2>&1; waitlog $BL "dexopt: boot image .* made" 120; end 5-damaged
truncate -s 100000 $DX/$K/x86_64/boot-framework.art; $CLI list > /dev/null; run 5-art; end 5-art
weg $DX/$K > /dev/null; $CLI list > /dev/null; waitlog $BL "dexopt: boot image .* made" 120; end 5-again
# 6 another version: the new image, the old one gone; every package again; the app starts meanwhile
cp -a --reflink=auto $DX $O/dx2; DX=$O/dx2; export AHL_DEXOPT=$DX
echo other > $TREE2/art/key; OLDSTATE=$(head -1 $OAT/state); CLI2=$TREE2/broker/apk-starter
export AHL_TREE=$TREE2; $CLI start $P > $O/start-6.txt 2>&1; waitlog $BL "dexopt: boot image .* made" 120; waitlog $BL "dexopt: $P speed, 2 files" 120
waitlog $BL "dexopt: com.android.documentsui speed" 120; ls -A $DX > $O/dx-6.txt; cat $OAT/state > $O/state-6.txt; end 6
# 7 what dex2oat reaches in its sandbox: in its place a script that tries
cat > $TREE2/art/bin/dex2oat64.new <<'X'
#!/bin/bash
exec 2>&1
t() { if "${@:2}" > /dev/null 2>&1; then echo "REACHED $1"; else echo "refused $1"; fi; }
t network bash -c 'echo > /dev/tcp/1.1.1.1/53'
t localhost bash -c 'echo > /dev/tcp/127.0.0.1/22'
t home ls /home/*
t registry ls /data/app
t run ls /run/user
t bus ls /run/dbus
for d in / /tmp /dev /dev/shm /run /run/ahl /usr /system /apex /apex/com.android.art /run/ahl/boot /run/ahl/boot/x86_64 /proc/self/cwd /var /var/tmp /home; do t "write $d" bash -c "echo > $d/ahl-x"; done
t "another process" bash -c 'for p in /proc/[0-9]*; do grep -qa 'ahl[.]D' $p/cmdline && exit 0; done; exit 1'
t "a broker descriptor" bash -c 'for f in /proc/$$/fd/*; do readlink $f; done | grep -E "\.sock|socket:|packages.conf"'
printf 'FDS '; ls /proc/$$/fd | sort -n | while read n; do [ $n -gt 2 ] && [ $n != 255 ] && l=$(readlink /proc/$$/fd/$n) && echo -n "$n:$(sed -n 's/^flags:.*\(.\)$/\1/p' /proc/$$/fdinfo/$n):${l##*/} "; done; echo
echo "NNP $(grep -E '^(NoNewPrivs|CapEff|Uid)' /proc/self/status | tr '\t\n' '  ') idle $(chrt -p $$ 2>/dev/null | grep -o SCHED_IDLE)"
echo end; exit 1
X
mv $TREE2/art/bin/dex2oat64 $TREE2/art/bin/dex2oat64.real; mv $TREE2/art/bin/dex2oat64.new $TREE2/art/bin/dex2oat64; chmod +x $TREE2/art/bin/dex2oat64
: > $AHL_HOME/log/dexopt.log; weg $OAT > /dev/null; $CLI list > /dev/null; waitlog $BL "dexopt: $P base speed not compiled" 30; sleep 1; cp $AHL_HOME/log/dexopt.log $O/sandbox.txt
cp $BL $O/broker-7.log; run 7; end 7
mv $TREE2/art/bin/dex2oat64.real $TREE2/art/bin/dex2oat64
# 8 uninstall
$CLI uninstall $P > $O/un-8.txt 2>&1; find $AHL_HOME/reg $DX -name '*io.github.jimbambuli.ahl.split*' > $O/left-8.txt; end 8
unset AHL_TREE
{
chk "first start: the app runs while the image is made" "grep -q 'SPLIT maps app' $O/app-1.log && ! grep -q 'boot image .* made' $O/broker-1.log && ! grep -q boot.art $O/app-1.log"
chk "killed: nothing runs on" "grep -q tmp- $O/tmp-killed.txt && grep -qx 0 $O/left-killed.txt && grep -qx gone $O/left-killed.txt"
chk "the next start makes it; nothing unfinished left" "[ \$(grep -c tmp- $O/dx-2.txt) = 0 ] && [ \$(grep -cE '^[0-9a-f]{32}\$' $O/dx-2.txt) = 1 ]"
chk "the broker has image and code of services.jar, the ART path is fixed" "grep -q '/boot-framework.art' $O/maps-3.txt && grep -q 'system@framework@services.jar@classes.vdex' $O/maps-3.txt && grep -q ' /apex/com.android.art/framework/core-oj' $O/maps-3.txt"
chk "app: image and compiled code of base and split, executable" "grep 'SPLIT maps app' $O/app-3.log | grep 'boot-framework.art' | grep 'r-x boot-framework.oat' | grep 'r-x base.odex' | grep -q 'r-x split_config.de.odex'"
chk "isolated process: the same" "grep 'SPLIT maps iso' $O/app-3.log | grep 'boot-framework.art' | grep -q 'r-x base.odex'"
chk "split code runs" "grep -q 'SPLIT code from the split' $O/app-3.log"
chk "forks with image: none refused" "! grep -q 'refused' $O/broker-3.log && ! grep -q 'fork of seq' $O/app-3.log"
chk "the app cannot write code or image" "[ \$(grep -c 'SPLIT refused' $O/app-3.log) = 3 ] && ! grep -q 'SPLIT wrote' $O/app-3.log"
chk "uninstall removes code" "grep -qx gone $O/gone-4.txt"
chk "install: compiled before its result" "grep -qx Success $O/install-4.txt && grep -qx speed $O/state-4.txt && grep -q 'r-x split_config.de.odex' $O/app-4.log"
chk "an app without code: verified before its start, compiled later" "grep -q 'dexopt: $P verify, 2 files' $O/broker-4b.log && grep -q 'dexopt: $P speed, 2 files' $O/broker-4b.log && [ \$(grep -n 'dexopt: $P verify' $O/broker-4b.log | cut -d: -f1) -lt \$(grep -n 'zygote of $P uid .* launched' $O/broker-4b.log | head -1 | cut -d: -f1) ] && grep 'SPLIT maps app' $O/app-4b.log | grep -q base.vdex"
for b in odex vdex art; do chk "broken $b: the app starts" "grep -q 'SPLIT maps app' $O/app-5-$b.log"; done
chk "an image ART dies of: one failed start, then a new image" "grep -q 'did not start' $O/list-5.txt && grep -q '^$P ' $O/list-5b.txt && grep -q 'boot image .* made' $O/broker-5-damaged.log"
chk "the system font map beside it" "grep -q '^ *[1-9].*/fontmap' $O/fontmap.txt"
chk "a removed image is made again" "grep -q 'boot image .* made' $O/broker-5-again.log"
chk "another version: one image, the new one" "[ \$(grep -cE '^[0-9a-f]{32}\$' $O/dx-6.txt) = 1 ] && ! grep -q $K $O/dx-6.txt"
chk "... all packages again, the app started meanwhile" "[ \"\$(head -1 $O/state-6.txt)\" != \"$OLDSTATE\" ] && grep -qx speed $O/state-6.txt && grep -q 'dexopt: com.android.documentsui speed' $O/broker-6.log"
chk "dex2oat's sandbox: ran" "grep -qx end $O/sandbox.txt"
chk "... reaches nothing" "! grep -q REACHED $O/sandbox.txt && [ \$(grep -c '^refused' $O/sandbox.txt) -ge 24 ]"
chk "... has only its files, the outputs alone writable" "grep -q 'FDS 10:0:base.apk 11:2:.tmp-base.odex 12:2:.tmp-base.vdex \$' $O/sandbox.txt"
chk "... no capabilities, no new privileges, idle" "grep -q 'CapEff: 0000000000000000 NoNewPrivs: 1.*SCHED_IDLE' $O/sandbox.txt"
chk "compiling failed: the app starts, nothing left" "grep -q 'SPLIT maps app' $O/app-7.log && ! grep -q odex $O/app-7.log"
chk "nothing left after uninstall" "! [ -s $O/left-8.txt ]"
} > $O/summary.txt
bash $T/broker/dexruntest.sh $T/broker/dexrun $O/summary.txt 30; grep -q '^FAIL' $O/summary.txt && ok=1
cat $O/summary.txt
[ $ok = 0 ]
