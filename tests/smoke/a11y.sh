#!/bin/bash
# Smoke test "a11y": an app's accessibility service (io.github.jimbambuli.ahl.a11y, tests/apps/a11ytest) in gui.sh. The app
# lists its services (only the one protected by BIND_ACCESSIBILITY_SERVICE); the test enables it as a user does
# (Settings.Secure enabled_accessibility_services through the shell's `settings`); the broker binds it, accessibility goes
# on, and the service reads Main's window (text, button), clicks the button (ACTION_CLICK), taps it with a gesture
# (dispatchGesture: MotionEventInjector), lists the windows and system actions, sets the soft keyboard's show mode, goes
# back (GLOBAL_ACTION_BACK: SystemActionPerformer) and disables itself (out of the setting, unbound). The app's text is
# marked as sensitive content: its window reaches the sensitive content protection.
# usage: a11y.sh TREE OUTDIR    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker)
rm -f $O/summary.txt
export AHL_HWUI_RENDERER=${AHL_HWUI_RENDERER-skiagl}
PKG=io.github.jimbambuli.ahl.a11y
chk() { if grep -qE -- "$2" $3 2>/dev/null; then echo "ok   $1"; else echo "FAIL $1   ($2)"; fi >> $O/summary.txt; }
no() { if grep -qE -- "$2" $3 2>/dev/null; then echo "FAIL $1   ($(grep -E -- "$2" $3 | head -1 | cut -c1-200))"; else echo "ok   $1"; fi >> $O/summary.txt; }
# the user's step, after the app's first frame: enable the service; then until it has disabled itself
cat > $O/drive.sh <<IN
#!/bin/bash
\${AHL_BOX:-bash $B/box.sh} am cmd cmd settings put secure enabled_accessibility_services $PKG/.Svc > \$1/settings.txt 2>&1
for i in \$(seq 300); do grep -q 'A11Y unbound' \$2 && break; sleep 0.1; done
\${AHL_BOX:-bash $B/box.sh} am cmd cmd settings get secure enabled_accessibility_services > \$1/enabled.txt 2> /dev/null
\${AHL_BOX:-bash $B/box.sh} am cmd cmd settings get secure accessibility_enabled > \$1/on.txt 2> /dev/null
IN
AHL_GUI_DRIVE="bash $O/drive.sh" bash $B/gui.sh $T $O/svc $B/a11y.apk $PKG 10192 "" > $O/svc.txt 2>&1
L=$O/svc/app.log
chk "installed services: the protected one with its capabilities (window content 1, gestures 32)" "A11Y installed $PKG/.Svc capabilities 33" $L
no "... not the one without BIND_ACCESSIBILITY_SERVICE" "A11Y installed $PKG/.Unprotected" $L
chk "accessibility off before" 'A11Y enabled false services 0' $L
chk "enabled in the setting: bound and initialised" 'A11Y connected Svc capabilities 33' $L
chk "accessibility on, the service listed as enabled" 'A11Y state true services 1' $L
chk "its events: the app's window" 'A11Y event TYPE_' $L
chk "window content: the button and the text by their text" 'A11Y found (Press me|PRESS ME) clickable true text 1' $L
chk "ACTION_CLICK on the button" 'A11Y action click true' $L; chk "... the app's click" 'A11Y clicked 1' $L
chk "windows: the app's, active" 'A11Y windows [1-9][0-9]* active true' $L
chk "system actions, back among them" 'A11Y system actions [1-9][0-9]* back true' $L
chk "a gesture: dispatched, completed" 'A11Y gesture completed' $L; chk "... a tap on the button" 'A11Y clicked 2' $L
chk "soft keyboard show mode: hidden, told to the listener" 'A11Y show mode hidden true now 1' $L; chk "... changed" 'A11Y show mode changed 1' $L
chk "... auto again" 'A11Y show mode auto true now 0' $L
chk "GLOBAL_ACTION_BACK: the app's back" 'A11Y global back true' $L; chk "... the activity's back" 'A11Y back' $L
chk "disableSelf: unbound" 'A11Y unbound' $L
no "... out of the setting" 'a11y' $O/svc/enabled.txt
chk "... ACCESSIBILITY_ENABLED 0" '^0$' $O/svc/on.txt
chk "sensitive content: the window marked (SensitiveContentProtectionManagerService)" 'broker: sensitive content in window ' $O/svc/broker.log
no "... the service is there" "SensitiveContentProtectionService shouldn't be null" $L
no "no unimplemented calls" 'UNIMPLEMENTED' $O/svc/broker.log
cat $O/summary.txt; ! grep -q '^FAIL' $O/summary.txt
