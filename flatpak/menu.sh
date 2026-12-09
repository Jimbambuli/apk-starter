#!/bin/bash
# menu.sh TREE OUTDIR : desktop entries of apps through the DynamicLauncher portal (tests/smoke/portalfake.py stands in for it and
#   writes nothing), and what the entries and a double click run: the command line in the Flatpak. OUTDIR/summary.txt
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); F=$(cd $(dirname $0) && pwd -P); B=$T/broker
RUN=$O/run; [ -d $RUN ] && weg $RUN > /dev/null
mkdir -p $RUN/xdg $RUN/home/.config $RUN/apk $O/hooks; chmod 700 $RUN/xdg; cp $B/st.apk $B/st2.apk $RUN/apk/
export HOME=$RUN/home XDG_RUNTIME_DIR=$RUN/xdg XDG_DATA_HOME=$RUN/home/.local/share XDG_CONFIG_HOME=$RUN/home/.config
. $F/../tests/smoke/docguard.sh; doc_guard || exit 2   # the document portal below: never the session's
export XDG_CACHE_HOME=$RUN/home/.cache LANG=C.UTF-8 AHL_HOME=$RUN/ahl AHL_OUT=$O/hooks FP_FILESYSTEMS=$RUN/apk
mkdir -p $AHL_HOME/run
mkdir -p $O/else; echo "hallo datei" > $O/else/notiz.txt   # outside every directory the Flatpak gets
cat > $RUN/inner.sh <<IN
KWIN_SCREENSHOT_NO_PERMISSION_CHECKS=1 kwin_wayland --virtual --no-lockscreen --socket ahl --width 1280 --height 800 > $O/kwin.log 2>&1 &
KP=\$!; for i in \$(seq 50); do [ -S $XDG_RUNTIME_DIR/ahl ] && break; sleep 0.2; done
export WAYLAND_DISPLAY=ahl
python3 -I $F/../tests/smoke/portalfake.py $O/no > $O/portal.log 2>&1 & PP=\$!
CLI="env FP_COMMAND=apk-starter FP_PORTAL=1 bash $F/fprun.sh"
has() { for i in \$(seq 200); do grep -qE -- "\$1" $O/portal.log && return 0; sleep 0.1; done; echo "timeout: \$1"; return 1; }
\$CLI --version > $O/version.txt 2>&1
\$CLI $RUN/apk/st.apk > $O/open.txt 2>&1; echo "rc \$?" >> $O/open.txt
has '^Install '
\$CLI shell config menu io.github.jimbambuli.ahl.st off > $O/off.txt 2>&1
\$CLI shell config menu io.github.jimbambuli.ahl.st on > $O/on.txt 2>&1; for i in \$(seq 100); do [ \$(grep -c '^Install ' $O/portal.log) = 2 ] && break; sleep 0.1; done
\$CLI --uri ahlst://menu io.github.jimbambuli.ahl.st > $O/uri.txt 2>&1
sleep 2; cp $AHL_HOME/log/broker.log $O/broker-1.log
/usr/libexec/xdg-permission-store > $O/permission-store.log 2>&1 & DP1=\$!; /usr/libexec/xdg-document-portal > $O/document-portal.log 2>&1 & DP2=\$!
for i in \$(seq 50); do findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && break; sleep 0.1; done
FP_FORWARD=1 \$CLI --uri @@u file://$O/else/notiz.txt @@ io.github.jimbambuli.ahl.st > $O/file.txt 2>&1; sleep 3
\$CLI --install $RUN/apk/st2.apk > $O/update.txt 2>&1; echo "rc \$?" >> $O/update.txt
\$CLI --remove io.github.jimbambuli.ahl.st > $O/remove.txt 2>&1
has '^Uninstall .*st.desktop'
# an entry that did not come at the installation (the portal's dialog ended another way) is offered at the next start; the
# user's no (dialog cancelled) is kept as the switch "menu" off; the windows' app id names the entry there is
touch $O/no.menu-fail; \$CLI $RUN/apk/st.apk > $O/open2.txt 2>&1; rm $O/no.menu-fail; \$CLI stop > $O/stop1.txt 2>&1
touch $O/no.menu-no; \$CLI --uri ahlst://again io.github.jimbambuli.ahl.st > $O/uri2.txt 2>&1
for i in \$(seq 100); do [ \$(grep -c '^PrepareInstall Start' $O/portal.log) = 4 ] && break; sleep 0.1; done; sleep 2
\$CLI shell config get io.github.jimbambuli.ahl.st > $O/get2.txt 2>&1; rm $O/no.menu-no; \$CLI stop > $O/stop2.txt 2>&1
\$CLI --uri ahlst://third io.github.jimbambuli.ahl.st > $O/uri3.txt 2>&1; sleep 3
\$CLI --remove io.github.jimbambuli.ahl.st > $O/remove2.txt 2>&1
\$CLI --list > $O/list.txt 2>&1
\$CLI stop > $O/stop.txt 2>&1; kill \$KP \$PP \$DP1 \$DP2; wait
findmnt -rn $XDG_RUNTIME_DIR/doc > /dev/null && fusermount3 -u $XDG_RUNTIME_DIR/doc
IN
nice -n 10 dbus-run-session --config-file=$T/data/bus.conf -- bash $RUN/inner.sh > $O/inner.txt 2>&1
R=$O/summary.txt; : > $R; ok=0
chk() { if eval "$2"; then echo "ok   $1" >> $R; else echo "FAIL $1" >> $R; ok=1; fi; }
L=$AHL_HOME/log/io.github.jimbambuli.ahl.st.log ID=io.github.Jimbambuli.ApkStarter.io.github.jimbambuli.ahl.st.desktop
chk "--version" "grep -q '^apk-starter 0.9.9' $O/version.txt"
chk "a file: installed and started" "grep -qx 'rc 0' $O/open.txt && grep -q 'ST create' $L"
chk "the portal asked: name, icon" "grep -q \"^PrepareInstall Start test bytes b'.x89PNG'\" $O/portal.log"
chk "entry: Exec with the link, MimeType, no Icon" "grep '^Install .*$ID' $O/portal.log | grep -qF 'Exec=apk-starter --uri %u io.github.jimbambuli.ahl.st\\nMimeType=x-scheme-handler/ahlst;image/png;text/plain;'"
chk "removed and made again" "grep -q 'menu_entry=false' $O/off.txt && [ \$(grep -c '^Install ' $O/portal.log) = 2 ]"
chk "a link" "grep -q 'data ahlst://menu' $L"
chk "a file outside its directories (--file-forwarding): content://, read" "grep -q 'ST file android.intent.action.VIEW text/plain content://io.github.jimbambuli.apkstarter.desktop.documents/document/f%3A[0-9]* read hallo datei' $L && grep -q 'ST file write denied' $L"
chk "an update asks nothing" "grep -qx 'rc 0' $O/update.txt && [ \$(grep -c '^PrepareInstall Start' $O/portal.log) = 2 ]"
chk "--remove: entry gone" "[ \$(grep -c '^Uninstall .*$ID' $O/portal.log) = 2 ] && [ ! -s $O/list.txt ]"
BL=$AHL_HOME/log/broker.log
chk "the window's app id is the entry's id (PREFIX + package, as StartupWMClass)" "grep -q 'told app [0-9]* ${ID%.desktop} ' $O/broker-1.log && grep '^Install .*$ID' $O/portal.log | grep -qF 'StartupWMClass=${ID%.desktop}'"
chk "the dialog ended another way: no entry, offered again at the next start" "[ \$(grep -c '^PrepareInstall Start' $O/portal.log) = 4 ] && grep -q 'io.github.jimbambuli.ahl.st has no desktop entry: offered again' $BL"
chk "the user's no is kept (menu off), not asked again; the window has the Flatpak's id" "grep -q 'menu=off' $O/get2.txt && [ \$(grep -c '^PrepareInstall Start' $O/portal.log) = 4 ] && grep -q 'data ahlst://third' $L && grep -q 'told app [0-9]* io.github.Jimbambuli.ApkStarter Start test' $BL"
cat $R; [ $ok = 0 ]
