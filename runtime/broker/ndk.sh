#!/bin/bash
# What native code of apps and the framework's native methods find, on an assembled tree (org.wegc.ndktest, data/*-exceptions.txt):
#   ndk       every public name of the NDK's libraries as the app's linker resolves it (x86_64)
#   arm64     the same for arm64 code: names its libraries (Berberis' proxies) have; what the host lacks is the x86_64 list
#   jni       native methods of the boot class path that nothing is registered for
#   services  managers and binder services of Context.getSystemService that are not there
#   works     what is there works (x86_64, and the NDK part as arm64)
# usage: ndk.sh TREE OUTDIR [PART...]   exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); shift 2; PARTS=${*:-ndk arm64 jni services works}
B=$(readlink -f $T/broker); X=$(dirname $(readlink -f $0)); D=$T/data
export WEGC_HWUI_RENDERER=skiagl; : > $O/summary.txt
P=org.wegc.ndktest
# run NAME PART PERMS: the app's part
run() {
  WEGC_AM_URL=$2 timeout 120 bash $X/gui.sh $T $O/$1 $B/ndktest.apk $P 10150 "$3" "waitlog:NDKT (done|FAILED) $2" > $O/$1.txt 2>&1
  grep -ao 'NDKT .*' $O/$1/app.log > $O/$1.lines
  grep -q "^NDKT done $2" $O/$1.lines || { echo "FAIL $1 did not finish: $(grep -a 'NDKT FAILED' $O/$1.lines)" >> $O/summary.txt; return 1; }
}
gaps() { python3 -I $X/ndkcheck.py "$@" | sed "s/^\(FAIL\|ok  \) /\1 $N: /" >> $O/summary.txt; }
chk() { if grep -qE "^NDKT works $2$" $O/$1.lines; then echo "ok   $1: $2"; else echo "FAIL $1: $2: $(grep -a "^NDKT works ${2%%:*}:" $O/$1.lines)"; fi >> $O/summary.txt; }
works() {
  chk $1 'fonts: 50 fonts, 1 readable, Roboto 1, U\+6F22 CJK run 1'
  chk $1 'decode: create 0 decode 0 2x1 image/png 255,0,0,255 0,0,255,255'
  chk $1 'bitmap: 2x1 format 1 flags 0 same 1 pixel 255,0,0,255 dataspace 142671872, then ff010203'
  chk $1 'sharedmem: size 8192 setProt 0 read-only 1 content x, cut -1'
  chk $1 'binder: activity remote ping 0, none null, wait found, java same, thermal yes status 0, INTERNET 0 0 CAMERA 0 -1'
  chk $1 'signals: 0 0 next 2 2 blocked 1 level 1 sigaction64 0'
  chk $1 'input: motion type 2 x 7, key type 1 code 29'
  chk $1 'rest: trace 0 obb null drm 0 null -10003 crypto 0 null crc cbf43926 sync -1'
}
for N in $PARTS; do case $N in
  ndk) run ndk ndk "" && gaps $O/ndk.lines $D/ndk-exceptions.txt missing;;
  arm64) run arm64 ndk "abi=arm64-v8a" && gaps $O/arm64.lines $D/ndk-arm64-exceptions.txt missing;;
  jni) run jni jni "" && { nm -D --defined-only $T/art/lib64/*.so | sed -n 's/.* T \(Java_\)/\1/p' > $O/exports.txt
      gaps $O/jni.lines $D/jni-exceptions.txt @$O/exports.txt missing; }; grep '^NDKT native methods' $O/jni.lines >> $O/summary.txt;;
  services) run services services "" && gaps $O/services.lines $D/service-exceptions.txt no-manager no-service;;
  works) run works works "" && { works works
      chk works 'pixels: \[-1, 0, 0, -1, 0, 0, -1, -1\]'
      chk works 'memory: true true true exclusive 0'
      chk works 'priority: true'
      chk works 'system memory: descriptor refused( fonts refused)* mapping refused'
      chk works 'cursor: refused 100000'
      chk works 'surface parcel: java.lang.RuntimeException, empty valid false rest 42'
      chk works 'drm: false \[\] unsupported false unsupported'
      chk works 'etc1: 4x4 true true'
      chk works 'visibility: [12]'
      chk works 'gl: texture 255,128,0 6408 EGL_BAD_MATCH no sync .* 0x0'
      chk works 'pdf: true true'
      chk works 'final field: written'; }
    run works64 works "abi=arm64-v8a" && works works64;;
  *) echo "part? $N"; exit 2;;
esac; done
! grep -q '^FAIL' $O/summary.txt && grep -q '^ok' $O/summary.txt
