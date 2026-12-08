#!/bin/bash
# What native code of apps and the framework's native methods find, on an assembled tree (io.github.jimbambuli.ahl.ndktest, data/*-exceptions.txt):
#   ndk       every public name of the NDK's libraries as the app's linker resolves it (x86_64)
#   arm64     the same for arm64 code: names its libraries (Berberis' proxies) have; what the host lacks is the x86_64 list
#   jni       native methods of the boot class path that nothing is registered for
#   services  managers and binder services of Context.getSystemService that are not there (with the system apps, as apk-starter
#             seeds them: CompanionDeviceManagerService needs the permission controller at its start)
#   works     what is there works (x86_64, and the NDK part as arm64)
#   vsync, hz the display's vsync: regular, at its rate (hz: 144 Hz), on any thread; no CPU time when nobody waits
# usage: ndk.sh TREE OUTDIR [PART...]   exit 0 if all pass; OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); shift 2; PARTS=${*:-ndk arm64 jni services works vsync hz}
B=$(readlink -f $T/broker); X=$(dirname $(readlink -f $0)); D=$T/data
export AHL_HWUI_RENDERER=skiagl; : > $O/summary.txt
P=io.github.jimbambuli.ahl.ndktest
# run NAME PART PERMS: the app's part
run() {
  AHL_AM_URL=$2 timeout 120 bash $X/gui.sh $T $O/$1 $B/ndktest.apk $P 10150 "$3" "waitlog:NDKT (done|FAILED) $2" > $O/$1.txt 2>&1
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
  chk $1 'buffers: send 0 recv 0 same unchanged 1 forged refused cut 0'
  chk $1 'hints: manager 1 session null rate -1 headroom 95 95 window 1000 500 token 1'
  chk $1 'rest: trace 0 obb null drm 0 null -10003 crypto 0 null crc cbf43926 sync -1'
  chk $1 'procnet: bound true ndk 0 same 1, unbound 0 0 0, java now null'
  chk $1 'renderscript: grey ff4c4c4c ff1d1d1d, inverted ff00ffff ffffff00'
}
vsync() {   # LOG HZ
  awk -v n=$1 -v hz=$2 'function chk(ok, what) { print (ok ? "ok   " : "FAIL ") n ": " what " | " $0 }
    function near(x, y) { return x > y * 0.999 && x < y * 1.001 }
    { sub(/^NDKT /, "") }
    /^vsync display/ { chk(near($3, hz) && near($6, hz), "refresh rate of the display") }
    # left out: at most 3, plus one per period the thread waited on the run queue (v[13], ms; v[6] and v[10] are the 95 of p95): frames the machine had no CPU for
    /^vsync (main|thread|native):/ { split($0, v, /[^0-9.]+/); q = v[13] > 0 ? int(v[13] * hz / 1000) : 0
      chk(near(v[3], 1e9 / hz) && v[4] <= 3 + q && v[7] < 100, "frame times on the display\047s grid"); if ($2 == "main:") qm = q }
    /^vsync native refresh/ { chk(near($5, 1e9 / hz), "refresh rate callback") }
    /^vsync native, main/ { chk($(NF-1) < 66, "not held up by a busy main thread") }
    # the drawing rate over the main thread\047s measurement (320 frames): less by the frames its run-queue time cost (qm)
    /^vsync drawing/ { chk($3 > hz * 0.97 - qm * hz / 320, "a view that draws every frame") }
    /^vsync idle/ { chk($4 < 8, "no CPU time when nobody waits") }' $O/$1.lines >> $O/summary.txt
}
for N in $PARTS; do case $N in
  ndk) run ndk ndk "" && gaps $O/ndk.lines $D/ndk-exceptions.txt missing;;
  arm64) run arm64 ndk "abi=arm64-v8a" && gaps $O/arm64.lines $D/ndk-arm64-exceptions.txt missing;;
  jni) run jni jni "" && { nm -D --defined-only $T/art/lib64/*.so | sed -n 's/.* T \(Java_[^@]*\).*/\1/p' > $O/exports.txt
      gaps $O/jni.lines $D/jni-exceptions.txt @$O/exports.txt missing; }; grep '^NDKT native methods' $O/jni.lines >> $O/summary.txt;;
  services) AHL_SYSAPPS=1 run services services "" && gaps $O/services.lines $D/service-exceptions.txt no-manager no-service;;
  works) run works works "" && { works works
      chk works 'pixels: \[-1, 0, 0, -1, 0, 0, -1, -1\]'
      chk works 'memory: true true true exclusive 0'
      # in the Flatpak the system cannot read an app's /proc/PID/smaps_rollup (apps are not dumpable, as on Android, and the broker
      # has no CAP_SYS_PTRACE in their user namespace; the sandbox is not loosened for it). AOSP has no way to ask the app instead:
      # IApplicationThread.dumpMemInfo only prints the MemoryInfo the system read. So all zero, as AMS's Debug.getMemoryInfo failing.
      if [ -f /.flatpak-info ]; then chk works 'process memory: 2 false false other 0'; else chk works 'process memory: 2 true true other 0'; fi
      chk works 'priority: true'
      chk works 'system memory: descriptor refused( fonts refused)* mapping refused'
      chk works 'java hints: null -1 headroom unsupported'
      chk works 'transfer token: true false'
      chk works 'locales: fr-FR config fr-FR, reset true true'
      chk works 'gender: 2 config 2, reset 0 config 0'
      chk works 'dropbox: true next SecurityException'
      chk works 'media projection: com.android.systemui/.mediaprojection.permission.MediaProjectionPermissionActivity SecurityException'
      chk works 'restrictions: true false'
      chk works 'usb names: 1002 /dev/bus/usb/001/002'
      chk works 'sensor privacy: false false'
      chk works 'profiles: 0'
      chk works 'hardware properties: SecurityException'   # no device owner, no DEVICE_POWER
      chk works 'slices: 0'
      chk works 'security state: [0-9]+\.[0-9]+\.[0-9]+ true'   # the running kernel's version
      chk works 'options panel: 85 rotation 0'   # landscape output, not turned: DisplayContent's RIGHT|BOTTOM
      chk works 'battery: true -1'   # no battery: on mains, no charge steps measured
      chk works 'tasks: 1 \.Main true, app tasks 1 \.Main true'
      chk works 'pending tag: p:io\.github\.jimbambuli\.ahl\.TAG'
      chk works 'network activity: true removed'   # no idle timers: always active
      chk works 'netstats: SecurityException, own 0 buckets, usage callback removed'   # no usage access; no counters per uid
      chk works 'net owner: -1, diagnostics removed'
      chk works 'http engine: failed .*net::ERR_CLEARTEXT_NOT_PERMITTED.*'   # Cronet asks NetworkSecurityPolicy: no cleartext at target SDK 36
      chk works 'serial: SecurityException'   # target SDK 36, no READ_PRIVILEGED_PHONE_STATE
      chk works 'features: true true false'
      chk works 'predictor: false false none'   # AOSP's config_enableMotionPrediction
      chk works 'cursor: refused 100000'
      chk works 'surface parcel: written, empty valid false rest 42'
      chk works 'drm: false \[\] unsupported false unsupported'
      chk works 'media router: 1 true Phone, router2 1 true 2 Phone'   # the device's route, TYPE_BUILTIN_SPEAKER, AOSP's name
      chk works 'cas: false unsupported'
      chk works 'media parser: android.media.mediaparser.Mp4Parser released'
      chk works 'dng: AssertionError Height and width of image buffer did not'   # AOSP's check of both sizes, read from the metadata
      chk works 'etc1: 4x4 true true'
      chk works 'visibility: [12]'
      chk works 'gl: texture 255,128,0 6408 EGL_BAD_MATCH no sync .* 0x0'
      chk works 'pdf: true true'
      chk works 'final field: written'
      chk works 'libc: mutex 110 rwlock 16 110 sem 0 110 open 38 spawn 0 flags 8 exit 7 names SEGV RTMIN\+2 1 11 long 1 0 0 finite 1 funopen 3 abc winsize 9 quick 1 pwait2 0 res 0'; }
    # arm64: bionic itself under Digitalis; there its sh child (exit 127) and epoll_pwait2 (-1) do not get through the translation
    run works64 works "abi=arm64-v8a" && { works works64
      chk works64 'libc: mutex 110 rwlock 16 110 sem 0 110 open 38 spawn 0 flags 8 exit 127 names SEGV RTMIN\+2 1 11 long 1 0 0 finite 1 funopen 3 abc winsize 9 quick 1 pwait2 -1 res 0'; };;
  vsync) run vsync vsync "" && vsync vsync 60.0;;
  hz) AHL_HZ=144000 run hz vsync "" && vsync hz 143.8;;
  *) echo "part? $N"; exit 2;;
esac; done
! grep -q '^FAIL' $O/summary.txt && grep -q '^ok' $O/summary.txt
