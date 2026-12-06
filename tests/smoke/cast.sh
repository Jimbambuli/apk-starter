#!/bin/bash
# Screen capture smoke test on an assembled tree: io.github.jimbambuli.ahl.casttest asks for a MediaProjection; the consent is the desktop's
# ScreenCast dialog: a real xdg-desktop-portal on the test's session bus with portalimpl.py's ScreenCast (portalimpl.sh), a
# private PipeWire (no device monitors) whose test screen is a GStreamer stream (videotestsrc 1280x720 BGRx, solid green
# 00c000 -> pipewiresink, media.class Video/Source, as a compositor's screen cast). Runs: granted (the picture in a 400x400
# display, fitted with black above; a second display on the token: SecurityException; the end), denied (RESULT_CANCELED).
# usage: cast.sh TREE OUTDIR    exit 0 if the checks pass; OUTDIR/{granted,denied}, summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(dirname $(readlink -f $0))
export AHL_SYSTEM_BUS=${AHL_SYSTEM_BUS:-unix:path=/nonexistent/system_bus}   # never the machine's own
cat > $O/desktop.sh <<IN
#!/bin/bash
# the test's desktop beside the broker (gui.sh AHL_GUI_HELPER): PipeWire with the test screen, then the portal
export PIPEWIRE_RUNTIME_DIR=\$XDG_RUNTIME_DIR DBUS_SYSTEM_BUS_ADDRESS=unix:path=/nonexistent/system_bus
unset PIPEWIRE_REMOTE PULSE_SERVER
mkdir -p \$XDG_CONFIG_HOME/wireplumber/wireplumber.conf.d
echo 'wireplumber.profiles = { main = { monitor.alsa = disabled, monitor.alsa-midi = disabled, monitor.bluez = disabled,
  monitor.bluez-midi = disabled, monitor.v4l2 = disabled, monitor.libcamera = disabled } }' > \$XDG_CONFIG_HOME/wireplumber/wireplumber.conf.d/90-ahl.conf
D=\$1; mkdir -p \$D
pipewire > \$D/pipewire.log 2>&1 & P1=\$!; for i in \$(seq 100); do [ -S \$XDG_RUNTIME_DIR/pipewire-0 ] && break; sleep 0.1; done
wireplumber > \$D/wireplumber.log 2>&1 & P2=\$!
gst-launch-1.0 -q videotestsrc is-live=true pattern=solid-color foreground-color=0xff00c000 ! video/x-raw,format=BGRx,width=1280,height=720,framerate=30/1 \
  ! pipewiresink mode=provide client-name=ahl-testscreen stream-properties=props,media.class=Video/Source,node.name=ahl-testscreen > \$D/gst.log 2>&1 & P3=\$!
for i in \$(seq 50); do pw-cli ls Node 2>/dev/null | grep -q ahl-testscreen && break; sleep 0.1; done
AHL_IMPL_SCREEN=ahl-testscreen bash $B/portalimpl.sh \$D/portal & P4=\$!
trap 'kill \$P4; wait \$P4; kill \$P3 \$P2 \$P1; wait' TERM INT
wait
IN
run() {   # run NAME [deny]
  local D=$O/$1
  AHL_IMPL_SCREEN_DENY=$2 AHL_GUI_HELPER_READY=org.freedesktop.portal.Desktop AHL_GUI_HELPER="bash $O/desktop.sh $D/desktop" bash $B/gui.sh $T $D $B/casttest.apk io.github.jimbambuli.ahl.casttest 10150 "" "waitlog:CAST done" > $D.txt 2>&1
}
run granted; run denied 1
S=$O/summary.txt; : > $S; ok=1
chk() { if grep -qE "$2" $3; then echo "CAST ok   $1: $(grep -ohE "$2" $3 | head -1 | cut -c1-200)" >> $S; else echo "CAST FAIL $1" >> $S; ok=0; fi; }
G=$O/granted/app.log; N=$O/denied/app.log
chk consent "CAST result 7 -1 true" $G
chk display "CAST display [0-9]+ 400x400" $G
chk picture "CAST frame 400x400 center 00c000 top 000000" $G
chk reuse "CAST again SecurityException" $G
chk stop "CAST stopped" $G
chk session "Session.Close" $O/granted/desktop/portal/impl.log
chk denied "CAST result 7 0 false" $N
cat $S; [ $ok = 1 ]
