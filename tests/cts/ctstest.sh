# ctstest.sh (for pkg.sh, from cts.sh): the CTS packages of data/cts.txt through `am instrument`, every result into O/results.txt
# (RESULT package class#method), RESULT: ok, FAIL, skip (assumption or ignored), crash (the process ended in it)
# A camera and a microphone for them: a private PipeWire (no devices of the machine) with a test picture and a test tone.
PWC=$XDG_CONFIG_HOME/wireplumber/wireplumber.conf.d; mkdir -p $PWC
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > $PWC/90-ahl.conf
export PIPEWIRE_RUNTIME_DIR=$XDG_RUNTIME_DIR DBUS_SYSTEM_BUS_ADDRESS=$AHL_SYSTEM_BUS; unset PIPEWIRE_REMOTE PULSE_SERVER   # never the machine's system bus (Avahi)
pipewire > $O/pipewire.log 2>&1 & DEV=$!
for i in $(seq 100); do [ -S $XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done
 wireplumber > $O/wireplumber.log 2>&1 & DEV="$DEV $!"; pipewire-pulse > $O/pipewire-pulse.log 2>&1 & DEV="$DEV $!"
for i in $(seq 100); do [ -S $XDG_RUNTIME_DIR/pulse/native ] && pactl info > /dev/null 2>&1 && break; sleep 0.1; done
# the test tone (below) into a sink; its monitor as a source of its own: a microphone as the server lists one (a sink's
# monitor is no device of AudioManager.getDevices)
pactl load-module module-null-sink sink_name=ahl-testmic > /dev/null; pactl set-default-sink ahl-testmic
pactl load-module module-remap-source master=ahl-testmic.monitor source_name=ahl-mic > /dev/null; pactl set-default-source ahl-mic
# The third is an external camera (FEATURE_CAMERA_EXTERNAL). As a camera, a test camera gives no old frames: with buffers of
# pipewiresink's pool the live source waits for one while no stream takes frames, and then makes all it missed within
# milliseconds (after a 10 minute pause 14752 frames into a 3 s recording); with its own buffers and the leaky queue it
# never waits, frames nobody takes are dropped.
for c in 1 2 3; do
gst-launch-1.0 -q videotestsrc is-live=true pattern=smpte ! video/x-raw,format=YUY2,width=640,height=480,framerate=30/1 ! \
  queue leaky=downstream max-size-buffers=1 max-size-bytes=0 max-size-time=0 ! pipewiresink mode=provide use-bufferpool=false client-name=ahl-testcam$c \
  stream-properties=props,media.class=Video/Source,media.role=Camera,node.name=ahl-testcam$c,node.description=AHL-Testkamera$c >> $O/gst.log 2>&1 & DEV="$DEV $!"
done
gst-launch-1.0 -q audiotestsrc is-live=true wave=sine freq=660 volume=0.5 ! audio/x-raw,format=S16LE,rate=48000,channels=1 ! pulsesink device=ahl-testmic > $O/gst-mic.log 2>&1 & DEV="$DEV $!"
for i in $(seq 50); do pw-cli ls Node 2>/dev/null | grep -q ahl-testcam3 && break; sleep 0.1; done
export AHL_PIPEWIRE=$XDG_RUNTIME_DIR/pipewire-0 PULSE_SERVER=unix:$XDG_RUNTIME_DIR/pulse/native
# A mouse, as a desktop has one: the headless KWin has a pointer on its seat only while a fake-input client is connected.
# It rests in the middle of the screen (a locked pointer, Pointer Capture, needs it over the window).
$(readlink -f $T/own)/bin/fakein abs $(( ${AHL_W:-1280} / 2 )) $(( ${AHL_H:-800} / 2 )) hold > $O/fakein.log 2>&1 & DEV="$DEV $!"
CTS=${AHL_CTS:?directory with the CTS APKs}; : > $O/results.txt
# tradefed starts only on a booted device, whose user start granted the default roles (RoleService.onUserStarting): the
# starter holds HOME before the first test package can be a home screen of the same priority (HomeRoleBehavior's fallback)
for i in $(seq 60); do [ -n "$(< /dev/null timeout 10 $CLI shell cmd role get-role-holders android.app.role.HOME 2>/dev/null)" ] && break; sleep 1; done
mapfile -t LIST < ${CTSLIST:-$CTSD/../../data/cts.txt}
for line in "${LIST[@]}"; do read -r apk runner tests <<< "$line"
  case $apk in ''|\#*) continue;; esac
  # "netns APK ...": only in the session with test networks (cts.sh), which runs nothing else
  if [ "$apk" = netns ]; then [ -n "$AHL_TEST_TAPS" ] || continue; read -r apk runner tests <<< "$runner $tests"
  elif [ -n "$AHL_TEST_TAPS" ]; then continue; fi
  [ -n "$ONLY" ] && [[ " $ONLY " != *" $apk "* ]] && continue
  # push DIR APK...: helper APKs the module's AndroidTest.xml pushes, for the shell's `pm install DIR/APK.apk` (the
  # shell's commands run in the broker: its /data)
  [ "$apk" = push ] && { d=$O/run/ahl/broker${runner#/data}; mkdir -p $d; for a in $tests; do cp $CTS/$a.apk $d/; done; continue; }
  # installed as tradefed (TestAppInstallSetup) does: with the bypass of the low target SDK block
  # only an APK: what the next one's tests are about
  [ -z "$runner" ] && { $CLI install --allow-old-target $CTS/$apk.apk > $O/$apk-install.txt 2>&1 || echo "FAIL $apk install" >> $O/results.txt; continue; }
  p=${runner%%/*}; $CLI install --allow-old-target $CTS/$apk.apk > $O/$apk-install.txt 2>&1 || { echo "FAIL $p install" >> $O/results.txt; continue; }
  # the window bar "from the system" (A3): a test device's form factor, no app header of ours over the test's window (the
  # CTS read pixels of the window at fixed places, as on a device whose activities have no caption)
  < /dev/null timeout 10 $CLI shell config put $p bar system > /dev/null 2>&1
  # as tradefed installs (pm install -g): every runtime permission the package requests; and the development permission
  < /dev/null timeout 30 $CLI shell grant --all-permissions $p > /dev/null 2>&1
  < /dev/null timeout 10 $CLI shell grant $p android.permission.WRITE_SECURE_SETTINGS > /dev/null 2>&1
  # "all files access" (MANAGE_EXTERNAL_STORAGE) for the modules that declare it (the media modules read their files in
  # /sdcard/test by path): its app op, as the user allows it in the settings (broker: only with the permission declared)
  < /dev/null timeout 10 $CLI shell cmd appops set $p MANAGE_EXTERNAL_STORAGE allow > /dev/null 2>&1
  # the media files of the package, as its AndroidTest.xml pushes them (bau --cts)
  for d in ${AHL_CTS_MEDIA:+$AHL_CTS_MEDIA/$apk-*/}; do [ -d $d ] && mkdir -p $O/run/ahl/storage/test && cp -r --reflink=auto $d $O/run/ahl/storage/test/; done
  n=0
  for t in $tests; do n=$((n + 1)); f=$O/$apk-$n.txt
    # CLASS:SECONDS: a class that takes longer than LIMIT as a whole (data/cts.txt)
    lim=${LIMIT:-600}; [ "${t##*:}" != "$t" ] && { lim=${t##*:}; t=${t%:*}; }
    # a crash ends a run: the rest of the class again, without what has been
    skip=; for again in $(seq 25); do
      < /dev/null timeout $lim $CLI shell instrument -e class "$t" ${skip:+-e notClass "$skip"} $runner > $f.$again 2>&1
      # the command met the broker as it ended (nothing came): again
      [ -s $f.$again ] || < /dev/null timeout $lim $CLI shell instrument -e class "$t" ${skip:+-e notClass "$skip"} $runner > $f.$again 2>&1
      cp $AHL_HOME/log/broker.log $f.$again.broker 2>/dev/null   # the next command may start another broker
      cp $AHL_HOME/log/shell-instrument.log $f.$again.shell 2>/dev/null   # the shell commands of the test (UiAutomation)
      python3 -I $CTSD/ctsresult.py $p $f.$again $O/results.txt > $f.state; grep -q crashed $f.state || break
      skip=$(sed -n 's/^crashed //p' $f.state | head -1); [ -n "$skip" ] || break
      s2=$(awk '{print $3}' $O/results.txt | grep -F "${t%%#*}#" | paste -sd, -); skip=$s2
    done
  done
  $CLI uninstall $p > /dev/null 2>&1
done
$CLI stop > /dev/null 2>&1
kill $DEV
python3 -I $CTSD/ctsresult.py compare $O/results.txt $CTSD/../../data/cts-exceptions.txt
