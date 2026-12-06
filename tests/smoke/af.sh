#!/bin/bash
# Smoke test "af": autofill through AOSP's AutofillManagerService (unchanged, in the broker) with the test app
# io.github.jimbambuli.ahl.af: a login form and its own autofill service, chosen as the user's autofill service
# (Settings.Secure autofill_service, as the settings app writes it), in gui.sh.
#   fill  the service is bound, its fill request carries the form's views and hints (the activity's AssistStructure), the
#         dropdown with its dataset (AutoFillUI's FillUi, drawn by the broker, shown over the app's window), a tap fills both fields
#   cred  Credential Manager (AOSP's CredentialManagerService): a component that is no enabled provider, a password request
#         without any provider ends in TYPE_NO_CREDENTIAL
# usage: af.sh TREE OUTDIR [PART...]    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); shift 2; PARTS=${*:-fill save cred}
rm -f $O/summary.txt
export AHL_HWUI_RENDERER=${AHL_HWUI_RENDERER-skiagl}
AF=io.github.jimbambuli.ahl.af
chk() { if grep -qE -- "$2" $3 2>/dev/null; then echo "ok   $1"; else echo "FAIL $1   ($2)"; fi >> $O/summary.txt; }
no() { if grep -qE -- "$2" $3 2>/dev/null; then echo "FAIL $1   ($(grep -E -- "$2" $3 | head -1 | cut -c1-200))"; else echo "ok   $1"; fi >> $O/summary.txt; }
# the user's choice, once the broker serves: the shell's `settings put` (SettingsProvider's command, as the settings app writes it)
setting() {
  cat > $O/$1-setting.sh <<IN
for i in \$(seq 300); do grep -q 'broker: serving /' $O/$1/broker.log 2>/dev/null && break; sleep 0.1; done
env -u WAYLAND_DISPLAY bash $B/box.sh am cmd cmd settings put secure autofill_service $AF/.Fill
env -u WAYLAND_DISPLAY bash $B/box.sh am cmd cmd settings get secure autofill_service
IN
}
for part in $PARTS; do case $part in
fill)
  setting fill
  AHL_GUI_HELPER="bash $O/fill-setting.sh" AHL_AM_URL="enabled,fill" \
    bash $B/gui.sh $T $O/fill $B/af.apk $AF 10192 "" "waitlog:AF enabled" "waitlog:AF service fill request" "waitlog:WIN system window" wait:1 shot:popup \
      "tap:WIN system window [0-9]+ .* center dp ([0-9]+) ([0-9]+)=>AF text af-user af-pass" shot:filled > $O/fill.txt 2>&1
  L=$O/fill/app.log
  chk "the shell sets the autofill service" "$AF/.Fill" $O/fill/helper.log
  chk "AutofillManager: enabled, the app's chosen service" "AF enabled true supported true own true service ComponentInfo\{$AF/$AF.Fill\}" $L
  chk "the service is bound" 'AF service connected' $L
  chk "its fill request: the activity's views with their hints" "AF service fill request $AF/.Login views [0-9]+ hints username password" $L
  chk "the dropdown: the broker's FillUi over the app's window" 'WIN system window [0-9]+ "Autofill UI"' $L
  chk "... a click on the dataset fills both fields" 'AF text af-user af-pass' $L
  no "no failure" 'FAILED' $L
  no "the service runs without unimplemented calls" 'UNIMPLEMENTED' $O/fill/broker.log;;
save)
  setting save
  AHL_GUI_HELPER="bash $O/save-setting.sh" AHL_AM_URL="enabled,fill,filled,save" \
    bash $B/gui.sh $T $O/save $B/af.apk $AF 10192 "" "waitlog:AF service fill request" "waitlog:WIN system window 1 .* center dp" wait:1 \
      "tap:WIN system window 1 .* center dp ([0-9]+) ([0-9]+)=>AF filled af-user af-pass" "waitlog:AF committed" "waitlog:WIN system window 2 frame dp" \
      wait:1 shot:save "tap:WIN system window 2 frame dp [0-9]+ [0-9]+ ([0-9]+) ([0-9]+)@-40,-24=>AF service save request" > $O/save.txt 2>&1
  L=$O/save/app.log
  chk "a commit with a changed password: the save dialog (SaveUi) over the app's window" 'WIN system window 2 "' $L
  chk "... its positive button: the service's save request with the values" 'AF service save request.* af-user af-new' $L
  no "no failure" 'FAILED' $L
  no "the service runs without unimplemented calls" 'UNIMPLEMENTED' $O/save/broker.log;;
cred)
  AHL_SYSAPPS=1 AHL_AM_URL="cred" bash $B/gui.sh $T $O/cred $B/af.apk $AF 10192 "" "waitlog:AF done" > $O/cred.txt 2>&1
  L=$O/cred/app.log
  chk "CredentialManager: the service is there, the app's component is no enabled provider" 'AF cred manager true enabled false' $L
  chk "a password request without providers: TYPE_NO_CREDENTIAL" 'AF cred error android.credentials.GetCredentialException.TYPE_NO_CREDENTIAL' $L
  no "no failure" 'FAILED' $L
  no "the service runs without unimplemented calls" 'UNIMPLEMENTED' $O/cred/broker.log;;
esac; done
cat $O/summary.txt; ! grep -q '^FAIL' $O/summary.txt
