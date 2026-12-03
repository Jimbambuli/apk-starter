#!/bin/bash
# Run the demo app from an assembled tree (bau): AOSP 16 host ART + unchanged framework.jar + host libandroid_runtime,
# own Wayland window (libwlwin) in a private headless KWin (own HOME/XDG dirs, private D-Bus, bwrap).
# The demo app (two activities, dialog, popup menu, text fields) is driven by data/drive.py through the compositor.
# usage: run.sh OUTDIR [W H SCALE]   -> OUTDIR/art.log, drive.txt, shot-*.png; exit 0 if the smoke checks pass
T=$(cd "$(dirname "$0")" && pwd -P); O=$1; W=${2:-1280}; H=${3:-800}; SC=${4:-1}
A=$(readlink -f $T/art); S=$(readlink -f $T/system); RUN=$O/run
mkdir -p $O $RUN/data $RUN/xdg $RUN/home/.config; chmod 700 $RUN/xdg
rm -f $O/ready $O/quit $O/dump $O/views.txt $O/drive.txt $O/shot*.png $O/kwin-script-*.js
rm -f $RUN/home/.config/kwinoutputconfig.json   # the scale step of the previous run (kscreen-doctor) persists there
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config
export XDG_CACHE_HOME=$RUN/home/.cache LANG=C.UTF-8 QT_QPA_PLATFORM=wayland
CORE=android.view.DisplayEventReceiver,android.hardware.SyncFence,android.hardware.display.DisplayManagerGlobal,android.content.res.ApkAssets,android.content.res.AssetManager,android.content.res.StringBlock,android.content.res.XmlBlock,android.media.ImageReader,android.media.PublicFormatUtils,android.os.MessageQueue,android.os.SystemClock,android.os.SystemProperties,android.text.AndroidCharacter,android.text.Hyphenator,android.util.EventLog,android.util.Log,android.view.KeyCharacterMap,android.view.KeyEvent,android.view.InputDevice,android.view.MotionEvent,android.view.Surface,android.view.VelocityTracker,com.android.internal.util.VirtualRefBasePtr,android.animation.PropertyValuesHolder,android.os.Parcel,android.os.Binder,android.hardware.HardwareBuffer,android.graphics.GraphicBuffer,android.hardware.OverlayProperties,android.util.Size,android.view.CompositionSamplingListener,android.view.SurfaceControl,android.graphics.BLASTBufferQueue,android.view.InputApplicationHandle,android.view.InputWindowHandle,android.view.SurfaceControlActivePictureListener,android.view.SurfaceControlHdrLayerInfoListener,android.view.SurfaceSession,android.view.TunnelModeEnabledListener,android.window.ScreenCapture,android.window.WindowInfosListener,android.view.InputChannel,android.view.InputEventReceiver,android.view.InputEventSender,android.view.WindowManagerGlobal
GFX=$(cat $T/data/graphics_classes.txt)
XCP=$(sed "s|^|:/system/framework/bootjars/|; s|$|.jar|" $S/framework/bootjars.txt | tr -d '\n')
BCP=$(ls $A/framework/{core-oj,core-libart,core-icu4j,okhttp,bouncycastle,apache-xml,conscrypt}-hostdex.jar | tr '\n' ':')
L=$(readlink -f $T/own)/lib
# step 2: GPU pipeline (WEGC_HWUI_RENDERER=skiagl) needs the render node and sysfs for Mesa
GPU=""; [ "$WEGC_HWUI_RENDERER" = skiagl ] && GPU="--dev-bind /dev/dri /dev/dri --ro-bind /sys /sys"
BINDS=""; for d in $(readlink -f $T/art $T/own $T/java $T/data) $O; do BINDS="$BINDS --bind $d $d"; done
cat > $RUN/inner.sh <<IN
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 QT_LOGGING_RULES=kwin_scripting.debug=true kwin_wayland --virtual --no-lockscreen --socket wegc --width $W --height $H --scale $SC > $O/kwin.log 2>&1 &
KP=\$!; for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/wegc ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=wegc
bwrap --die-with-parent --ro-bind /usr /usr --symlink usr/lib64 /lib64 --symlink usr/lib /lib --symlink usr/bin /bin \
  --ro-bind /etc /etc --proc /proc --dev /dev $GPU --tmpfs /tmp $BINDS --ro-bind $S /system \
  --setenv ANDROID_DATA $RUN/data --setenv LD_LIBRARY_PATH $L:$A/lib64 \
  --setenv ANDROID_I18N_ROOT $A/com.android.i18n --setenv ANDROID_TZDATA_ROOT $A/com.android.tzdata --setenv ANDROID_ART_ROOT $A \
  $A/bin/dalvikvm64 -Xmx512m -Xbootclasspath:${BCP}/system/framework/framework.jar:/system/framework/ext.jar$XCP:$(readlink -f $T/java)/wegc.dex \
  -Djava.library.path=$L:$A/lib64 -Dcore_native_classes=$CORE -Dgraphics_native_classes=$GFX \
  -Duse_base_native_hostruntime=false -Dicu.data.path=/system/icu/icudt.dat -Dicu.locale.default=en-US \
  probe.A3 $O $(readlink -f $T/java)/demo.apk org.example.wegc.demo org.example.wegc.demo.MainActivity > $O/art.log 2>&1 &
VP=\$!
for i in \$(seq 300); do [ -f $O/ready ] && break; kill -0 \$VP 2>/dev/null || break; sleep 0.2; done
sleep 1; spectacle -b -n -f -o $O/shot-start.png > /dev/null 2>&1
[ -f $O/ready ] && kill -0 \$VP 2>/dev/null && python3 -I $T/data/drive.py $O $(readlink -f $T/own)/bin/fakein > $O/drive.log 2>&1
touch $O/quit
for i in \$(seq 50); do kill -0 \$VP 2>/dev/null || break; sleep 0.2; done; kill \$VP 2>/dev/null; kill \$KP; wait
IN
nice -n 19 ionice -c3 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh
grep -E 'TIME first|FRAMES window1|FRAMEGAP|END windows|FATAL|SIGSEGV' $O/art.log | cut -c1-200; cat $O/drive.log 2>/dev/null
grep -q 'TIME first_frame_ms' $O/art.log && grep -q 'END windows' $O/art.log && [ -s $O/drive.txt ] && ! grep -q FAIL $O/drive.txt && [ -s $O/shot-start.png ]
