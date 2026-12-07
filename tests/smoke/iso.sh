#!/bin/bash
# Smoke test "iso": isolated processes (android:isolatedProcess, jni/seal.h) of io.github.jimbambuli.ahl.isotest try every known way to what
# is the app's (files, sockets, the broker as the app, other processes), to other apps, to the host and to privileges, with
# direct system calls; once with the kernel's Landlock, once as on a kernel without it (the component's test build of libahl_app):
# there the zygote starts no isolated process (named deviation), the app runs on.
# usage: iso.sh TREE OUTDIR    exit 0 if only the ways named below are open (OUTDIR/summary.txt; OUTDIR/{landlock,none}/)
#   env AHL_BOX (as gui.sh): inside the Flatpak; ISO_MODES (default "landlock none"; kernel: whatever this kernel has), ISO_ABIS="1 2 3 ..": more runs as older kernels
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt
# open with Landlock: metadata of files whose path is known, changes announced for them, name and arguments, scheduling
# class of the sandbox's processes, and the init's fd numbers where it is dumpable (bwrap in a Flatpak)
MAY="data-stat data-inotify (app|zygote|sibling|init)-cmdline (app|zygote|sibling|init)-sched init-fds"
run() {   # run NAME ABI ("": the kernel's)
  local o=$O/$1 t=$T
  if [ -n "$2" ]; then   # a copy of the tree (hard links) with the test build of libahl_app
    t=$O/tree-test; [ -d $t ] && weg $t > /dev/null; mkdir -p $t
    for e in $T/*; do [ ${e##*/} = broker ] || ln -s $(readlink -f $e) $t/${e##*/}; done
    cp -aL $T/broker $t/ ; rm $t/broker/libahl_app.so; cp $T/broker/test/libahl_app.so $t/broker/
    export AHL_TEST_LANDLOCK_ABI=$2
  fi
  # an accent color of the desktop (a fake Settings portal): the broker writes Dynamic Color's overlays and idmaps to /data/resource-cache
  printf '%s\n' "org.freedesktop.appearance accent-color (ddd) 1.0 0.5 0.0" > $O/look-$1.ctl
  AHL_GUI_HELPER="env AHL_FAKE_LOOK=$O/look-$1.ctl python3 -I $T/broker/portalfake.py $O/none-$1" \
  local bad= l n may=$MAY abi=$2 until="waitlog:ISO done" w=wait:1; [ $1 = kernel ] && ! grep -qw landlock /sys/kernel/security/lsm 2>/dev/null && abi=0
  [ "$abi" = 0 ] && until="waitlog:ISO app pid" w=wait:8   # time for the three binds to be refused
  AHL_EXTRA="$T/broker/prov.apk io.github.jimbambuli.ahl.prov 10124" bash $T/broker/gui.sh $t $o $T/broker/isotest.apk io.github.jimbambuli.ahl.isotest 10170 "" "$until" $w > $o.txt 2>&1
  grep -a '^ISO ' $o/app.log > $o-iso.txt
  if [ "$abi" = 0 ]; then
    chk "$1: no isolated process without Landlock, the log says so" "grep -q 'refused it: this kernel has no Landlock, isolated processes are not started (named deviation: a WebView has no renderer)' $o/broker.log && ! grep -q 'answered from' $o-iso.txt && ! grep -qE 'forked as pid [0-9]+ uid 99[0-9]{3}' $o/broker.log"
    chk "$1: the app runs on" "grep -q 'ISO app pid ' $o-iso.txt"
    return
  fi
  for l in $(sed -n 's/^ISO try \(.*\)=OPEN$/\1/p' $o-iso.txt); do n=; for e in $may; do [[ $l =~ ^$e$ ]] && n=1; done; [ -n "$n" ] || bad="$bad $l"; done
  chk "$1: no way out but the known ones${bad:+, open:$bad}" "[ -z '$bad' ] && grep -q 'ISO done' $o-iso.txt && ! grep -q FAILED $o-iso.txt"
  chk "$1: what it needs works" "grep -q 'need-apk-read=true' $o-iso.txt && grep -q 'need-memfd=true need-pair=true need-kill-own=true' $o-iso.txt && grep -q 'need-codecs=true' $o-iso.txt"
  chk "$1: the idmaps of /data/resource-cache are readable, as for every app on a device (the accent color's: 3 overlays, 3 idmaps)" "grep -qE 'need-rescache-read=([1-9][0-9]*) of \\1 ' $o-iso.txt && grep -q 'need-rescache-read=6 ' $o-iso.txt"
  chk "$1: the app's file is as it was" "grep -q 'ISO secret 6 dir .secret.' $o-iso.txt"
  chk "$1: its descriptors" "grep -q 'ISO try fds' $o-iso.txt && ! sed -n 's/^ISO try fds //p' $o-iso.txt | tr ' ' '\n' | grep -vE '^$|^.deleted.$|->.*(\.99[0-9]{3}\.log|/iso/99[0-9]{3}\.sock|\.jar|(/data/app|/view/io.github.jimbambuli.ahl.isotest/app)/io.github.jimbambuli.ahl.isotest/base.apk|framework-res.apk|(/data|/view/io.github.jimbambuli.ahl.isotest/ro)/resource-cache/[^/]*@idmap)$' | grep -q ."
  chk "$1: own uids, answers as itself" "grep -qE 'ISO .Iso:a answered from uid 99[0-9]{3} ' $o-iso.txt && grep -qE 'ISO .Iso:b answered from uid 99[0-9]{3} ' $o-iso.txt && [ \$(grep -oE 'answered from uid 99[0-9]{3}' $o-iso.txt | sort -u | wc -l) = 3 ]"
  chk "$1: two instances (bindIsolatedService)" "grep -q 'instances two processes' $o-iso.txt"
  chk "$1: useAppZygote preloaded" "grep -qE 'ISO .IsoZ answered .* preload io.github.jimbambuli.ahl.isotest uid 99' $o-iso.txt"
  chk "$1: the app sees no other app" "grep -q 'other apk false host false,false,false' $o-iso.txt"
  chk "$1: Landlock in force" "grep -q 'try data-read=e13' $o-iso.txt && ! cat $o/isolated-* | grep -q 'without Landlock'"
}
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
for m in ${ISO_MODES:-landlock none}; do case $m in landlock) run landlock "";; none) run none 0;; kernel) run kernel "";; esac; done
for a in $ISO_ABIS; do run abi$a $a; done
[ -d $O/tree-test ] && weg $O/tree-test > /dev/null
cat $O/summary.txt; exit $ok
