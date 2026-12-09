#!/bin/bash
# Smoke test "deskentry": the desktop entries of apps through the DynamicLauncher portal and the app id of their windows (AHL
# draft 7.3 §8 "App-ID der Fenster", ahl.DesktopEntries, ahl.DesktopTasks), on the device world (world.sh) as in the Flatpak
# (AHL_DESKTOP_DATA=portal) with tests/smoke/portalfake.py on a session bus of the test's own, never the desktop's.
# Checked: an app's installation asks the portal (PrepareInstall, Install of PREFIX + package with StartupWMClass the same);
# its window's app id is that entry's id; the starter app's window has the Flatpak's own id; an entry that did not come (the
# dialog ended another way) is offered again at the next start; the user's no (dialog cancelled) is kept as the switch
# "menu" off and not asked again, and that app's window keeps its own id (no entry: no icon of its own, named limit).
# usage: deskentry.sh TREE OUTDIR    exit 0 if all checks hold (OUTDIR/summary.txt)
. $(dirname $0)/world.sh; world_init "$1" "$2"
PRODUCT=io.github.Jimbambuli.ApkStarter ST=io.github.jimbambuli.ahl.st HE=io.github.jimbambuli.ahl.hello
dbus-daemon --session --nofork --print-address=1 --address=unix:path=$O/ses > $O/bus.txt & BD=$!
for i in $(seq 50); do [ -s $O/bus.txt ] && break; sleep 0.1; done
export DBUS_SESSION_BUS_ADDRESS=$(head -1 $O/bus.txt)
fake() { python3 -I $B/portalfake.py $O/pf >> $O/portal.log 2>&1 & PF=$!; for i in $(seq 50); do dbus-send --session --print-reply --dest=org.freedesktop.DBus /org/freedesktop/DBus org.freedesktop.DBus.NameHasOwner string:org.freedesktop.portal.Desktop 2>/dev/null | grep -q true && break; sleep 0.1; done; }
fake
n() { grep -c "^$1" $O/portal.log; }
told() { grep -q "told app [0-9]* $1 " $O/broker.log; }
world_start --setenv AHL_DESKTOP_DATA portal
install_apks $B/st.apk
for i in $(seq 100); do [ $(n Install) = 1 ] && break; sleep 0.1; done
start st $ST/.Main; sleep 1
chk "installed: the portal asked and wrote PREFIX + package, StartupWMClass the same" "[ \$(n 'PrepareInstall Start test') = 1 ] && grep '^Install ' $O/portal.log | grep -qF \"'$PRODUCT.$ST.desktop'\" && grep '^Install ' $O/portal.log | grep -qF 'StartupWMClass=$PRODUCT.$ST'"
chk "its window's app id is the entry's id" "told $PRODUCT.$ST"
sh activity start-activity -W -f 0x18000000 -n io.github.jimbambuli.apkstarter/io.github.jimbambuli.ahl.st.Starter > $O/start-starter.txt 2>&1; sleep 1
chk "the starter app's window has the Flatpak's own id" "told $PRODUCT"
# the portal forgets its entries (a new one), the next start offers the missing entry again; the dialog ends another way (2)
touch $O/pf.menu-fail; kill $PF; wait $PF 2>/dev/null; fake
cp $O/broker.log $O/broker-1.log; WKEEP=1 world_stop; WH=$H world_start --setenv AHL_DESKTOP_DATA portal
for i in $(seq 100); do [ $(n 'PrepareInstall Start test') = 2 ] && break; sleep 0.1; done
chk "an entry that is not there is offered again at the next start" "[ \$(n 'PrepareInstall Start test') = 2 ] && grep -q '$ST has no desktop entry: offered again' $O/broker.log"
rm $O/pf.menu-fail; touch $O/pf.menu-no
install_apks $B/hello.apk
for i in $(seq 100); do [ $(n 'PrepareInstall Hello') = 1 ] && break; sleep 0.1; done; sleep 1
timeout 120 bash $B/box.sh am cmd config get $HE > $O/config-hello.txt 2>&1
chk "the dialog cancelled: the user's no is kept (menu off)" "[ \$(n 'PrepareInstall Hello') = 1 ] && grep -q 'menu=off' $O/config-hello.txt"
start hello $HE/.Main; sleep 1
chk "... its window keeps its own id (PREFIX + package), not the starter's" "told '$PRODUCT.$HE Hello'"
rm $O/pf.menu-no; cp $O/broker.log $O/broker-2.log; WKEEP=1 world_stop; WH=$H world_start --setenv AHL_DESKTOP_DATA portal; sleep 5
chk "... and is not asked again at the next start (the other entry is: it ended another way)" "[ \$(n 'PrepareInstall Hello') = 1 ] && [ \$(n 'PrepareInstall Start test') = 3 ]"
world_stop
kill $PF $BD 2>/dev/null; wait $PF $BD 2>/dev/null
world_end
