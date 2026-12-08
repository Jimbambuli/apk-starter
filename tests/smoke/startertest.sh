# Smoke test "starter" (sourced by pkg.sh, AHL_STARTER_APK: the starter's stand-in): what the starter app and the command line of
# 0.9.5 need from the broker. Results in $O/summary.txt. AHL_PORTAL=1: desktop entries through the (fake) portal.
ok=0
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi >> $O/summary.txt; }
rm -f $O/summary.txt
P=io.github.jimbambuli.ahl.st S=io.github.jimbambuli.apkstarter B=$T/broker BL=$AHL_HOME/log/broker.log L=$APPSLOG/io.github.jimbambuli.ahl.st.log SL=$APPSLOG/io.github.jimbambuli.apkstarter.log
E=$DATA/applications/io.github.Jimbambuli.ApkStarter.$P.desktop
python3 -I $B/portalfake.py $O/no > $O/portal.log 2>&1 & PP=$!
rc() { "$@" > $O/last.txt 2>&1 < /dev/null; echo $?; }
new() { wc -l < $1 2> /dev/null || echo 0; }          # the lines from now on: since FILE N
since() { tail -n +$(($2 + 1)) $1 2> /dev/null; }
swait() { for i in $(seq $(($4 * 10))); do since $1 $2 | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
starter() { SN=$(new $SL); $CLI $S -- "$@" >> $O/starter.txt 2>&1; }

# --- 4: the command line, exit codes
chk "--version" '$CLI --version | grep -q "^apk-starter 0.9.9 ("'
chk "unknown option: 2" '[ $(rc $CLI --nonsense) = 2 ]'
chk "--purge alone: 2" '[ $(rc $CLI --purge) = 2 ]'
chk "--sdk without a number: 2" '[ $(rc $CLI --sdk x $P) = 2 ]'
chk "--list with another argument: 2" '[ $(rc $CLI --list x) = 2 ]'
chk "not installed: 2" '[ $(rc $CLI org.example.none) = 2 ] && grep -q "not installed: org.example.none" $O/last.txt'
chk "no such file: 3" '[ $(rc $CLI $O/none.apk) = 3 ]'
echo text > $O/bad.apk
chk "not an APK: 3" '[ $(rc $CLI $O/bad.apk) = 3 ] && [ $(rc $CLI --install $O/bad.apk) = 3 ]'
chk "native code for other processors only: 7" '[ $(rc $CLI --install $B/st_arm.apk) = 7 ] && ! $CLI list | grep -q io.github.jimbambuli.ahl.starm'
# built for an old Android version (target SDK 22): only when the user says so, asked at a terminal (a pty: python3 pty);
# PackageManager refuses it (InstallPackageHelper, its line in system.log: ahl.AppLogs)
ask() { echo $1 | python3 -I -c "import pty, sys; pty.spawn(sys.argv[1:])" bash $CLI $2 $B/st_old.apk > $O/ask-$1.txt 2>&1; }
chk "old target SDK, no terminal: 8, the broker refused it" '[ $(rc $CLI --install $B/st_old.apk) = 8 ] && grep -q "old Android version (target SDK 22)" $O/last.txt && grep -q "App io.github.jimbambuli.ahl.stold targets deprecated sdk version" $AHL_HOME/log/system.log && ! $CLI list | grep -q io.github.jimbambuli.ahl.stold'
chk "... asked at a terminal, no: not installed" 'ask n --install; grep -q "(target SDK 22).*Install it anyway? \[y/N\]" $O/ask-n.txt && ! $CLI list | grep -q io.github.jimbambuli.ahl.stold'
# (an app built for Android 5 shows PermissionController's review of its permissions before its own activity, ActivityStarter)
chk "... yes: installed and started, its permissions reviewed first" 'ask y; grep -q "installed io.github.jimbambuli.ahl.stold uid .* by com.android.shell" $BL && grep -q "^Warning: com.android.permissioncontroller/.permission.ui.ReviewPermissionsActivity is shown first" $O/ask-y.txt'
$CLI uninstall io.github.jimbambuli.ahl.stold > /dev/null 2>&1
chk "... --allow-old-target: installed without a question" '[ $(rc $CLI --allow-old-target --install $B/st_old.apk) = 0 ] && $CLI list | grep -q io.github.jimbambuli.ahl.stold'
$CLI uninstall io.github.jimbambuli.ahl.stold > /dev/null 2>&1
chk "a file is installed and started" '[ $(rc $CLI $B/st.apk) = 0 ] && grep -q "installed $P uid .* by com.android.shell" $BL && swait $L 0 "ST create sdk 36 release 16 marker false" 20'
U1=$(grep -oE "installed $P uid [0-9]+" $BL | tail -1)
swait $L 0 'TIME first_frame' 20
chk "--list: package, label, version" '$CLI --list | grep -qP "^io.github.jimbambuli.ahl.st\tStart test\t1.0$"'
chk "desktop entry with its links and file types" 'grep -qx "MimeType=x-scheme-handler/ahlst;image/png;text/plain;" $E && grep -q "^Exec=.* --uri %u $P$" $E'
LONG=$O/$(printf 'x%.0s' $(seq 80))
chk "a data path too long for sockets: said" '[ $(AHL_HOME=$LONG rc $CLI --list) = 1 ] && grep -q "path of the data directory is too long" $O/last.txt'
weg $LONG > /dev/null
# --- 5: links, onNewIntent, a start of what runs
n=$(new $L); chk "--uri: the running activity gets it" '[ $(rc $CLI --uri ahlst://x/1 $P) = 0 ] && swait $L $n "ST intent android.intent.action.VIEW data ahlst://x/1" 10 && since $L $n | grep -q "ST newIntent"'
chk "no link of the app: 1" '[ $(rc $CLI --uri nolink:x $P) = 1 ]'
# (as am start -W: the result of the start, START_TASK_TO_FRONT or START_DELIVERED_TO_TOP, is the command line's warning)
n=$(new $L); chk "a menu entry without a link starts it" '[ $(rc $CLI --uri $P) = 0 ] && grep -q "Warning: Activity not started" $O/last.txt'
w=$(since $L 0 | grep -c 'ST create'); chk "one window" '[ $w = 1 ]'
n=$(new $L); desktop_link() { eval "$(sed -n 's/^Exec=//p' $E | sed "s|%u|'ahlst://entry'|")"; }
chk "the desktop entry's link" 'desktop_link > /dev/null 2>&1; swait $L $n "data ahlst://entry" 10'
# a file of the desktop outside its shared folders (the desktop's %u: file://), through the desktop entry: content:// read only
mkdir -p "$O/else where"; echo "hallo datei" > "$O/else where/notiz.txt"; echo "PNGDATA" > "$O/else where/bild.png"
desktop_file() { eval "$(sed -n 's/^Exec=//p' $E | sed "s|%u|'file://${O// /%20}/else%20where/$1'|")"; }
n=$(new $L); chk "a text file of the desktop: VIEW, content://, read" 'desktop_file notiz.txt > $O/file1.txt 2>&1; swait $L $n "ST file android.intent.action.VIEW text/plain content://io.github.jimbambuli.apkstarter.desktop.documents/document/f%3A[0-9]+ read hallo datei" 15'
chk "... read only, no other file of the provider" 'swait $L $n "ST file write denied" 10 && swait $L $n "ST file other denied" 10'
n=$(new $L); chk "a PNG: SEND (the app shares that type)" 'desktop_file bild.png > $O/file2.txt 2>&1; swait $L $n "ST file android.intent.action.SEND image/png content://.* read PNGDATA" 15'
chk "a file it takes no type of: 1" 'echo x > $O/x.bin; [ $(rc $CLI --uri file://$O/x.bin $P) = 1 ] && grep -q "takes no file of type" $O/last.txt'
chk "no such file: 3" '[ $(rc $CLI --uri file://$O/none.txt $P) = 3 ]'
n=$(new $L); chk "-- ARGS: an intent as am start" '[ $(rc $CLI $P -- --es cmd nothing) = 0 ] && swait $L $n "cmd nothing" 10'
n=$(new $L); chk "an alias of the activity there is: the same one" '[ $(rc $CLI $P -- -n io.github.jimbambuli.ahl.st/.Alias --es cmd nothing) = 0 ] && swait $L $n "ST newIntent" 10 && ! since $L $n | grep -q "ST create"'
n=$(new $L); chk "the same file again: not installed again" '[ $(rc $CLI $B/st.apk) = 0 ] && ! since $L $n | grep -q "ST create" && [ $(grep -c "installed $P uid .* by" $BL) = 1 ]'
# the pid in the broker's log is the one in the device world's pid namespace: signalled is only the process of this run's
# broker (it holds the broker lock, fd 7) whose pid in its own namespace that is (NSpid), never a number of this namespace
outer_pid() { local f p; for f in $(find /proc/[0-9]*/fd/7 -lname "$(readlink -f $AHL_HOME)/broker.lock" 2> /dev/null); do p=${f#/proc/}; p=${p%%/*}
  [ "$(awk '/^NSpid:/{print $NF}' /proc/$p/status 2> /dev/null)" = "$1" ] && { echo $p; return; }; done; }
VM=$(outer_pid $(grep -oE "broker pid [0-9]+" $BL | tail -1 | cut -d" " -f3)); echo "broker outer pid ${VM:-none}" >> $O/summary.txt
[ -z "$VM" ] || kill -STOP $VM
$CLI start $P > $O/gone.txt 2>&1 < /dev/null & c=$!; sleep 1.5; [ -z "$VM" ] || kill -KILL $VM; wait $c; c=$?
chk "the broker dies meanwhile: said, with its log" '[ $c = 1 ] && grep -q "the Android services ended unexpectedly, see $BL" $O/gone.txt'
# --- 3: settings of an app
$CLI stop > /dev/null; n=$(new $L)
chk "--sdk 34: this start" '[ $(rc $CLI --sdk 34 $P) = 0 ] && swait $L $n "ST create sdk 34 release 14" 20'
chk "--sdk of a level there is none: 2" '[ $(rc $CLI --sdk 99 $P) = 2 ]'
# (--size: the part startersize)
n=$(new $L); $CLI shell config put $P mouse 1; $CLI shell config put $P sdk 35 > /dev/null; $CLI $P -- --es cmd kill > /dev/null; sleep 2; n=$(new $L)
chk "sdk setting" '$CLI $P > /dev/null; swait $L $n "ST create sdk 35 release 15" 20'
swait $L $n 'TIME first_frame' 20; sleep 1
$CLI shell cmd window dump-visible-window-views > /dev/null 2>&1
drive $P tapxy:200,200 > /dev/null 2>&1
chk "mouse as touch: finger down and up, no hover" 'swait $L $n "ST touch ACTION_UP tool 1 source 0x1002" 10 && since $L $n | grep -q "ST touch ACTION_DOWN tool 1 source 0x1002" && ! since $L $n | grep -q "ST generic ACTION_HOVER"'
# --- 1: data, keeping it, usage, its end
$CLI $S > /dev/null 2>&1; swait $SL 0 'ST starter up' 20
starter --es cmd usage
chk "usage and storage stats for the starter" 'swait $SL $SN "ST usage last true foreground true" 10 && swait $SL $SN "ST storage 1[0-9]{5}" 10'
n=$(new $L); $CLI $P -- --es cmd denied > /dev/null
chk "not for an app: config, others' usage, storage, data" 'swait $L $n "ST clear denied" 10 && since $L $n | grep -q "ST config denied" && since $L $n | grep -q "ST usage 0" && since $L $n | grep -q "ST storage denied" && since $L $n | grep -q "ST own storage 1"'
starter --es cmd config --es kv sdk=-,mouse=-,debug=debug
chk "config for the starter" 'swait $SL $SN "ST config sdk null mouse null debug debug entry true" 10'
starter --es cmd menu --es on 0; chk "menu entry removed" 'swait $SL $SN "ST menu false" 10 && [ ! -e $E ]'
starter --es cmd menu --es on 1; chk "menu entry made" 'swait $SL $SN "ST menu true" 10 && grep -q "^Exec=" $E'
$CLI $P -- --es cmd kill > /dev/null; sleep 2; $CLI $P > /dev/null; sleep 3
SN=$(new $SL); $CLI $P -- --es cmd exit > /dev/null
chk "APP_ENDED: exit code" 'swait $SL $SN "ST ended io.github.jimbambuli.ahl.st code 3 signal -1 logs true" 15'
starter --es cmd logs; chk "open_logs: its folder on the desktop" 'for i in $(seq 50); do grep -q "OpenDirectory .*/log/io.github.jimbambuli.ahl.st.log same=True" $O/portal.log && break; sleep 0.1; done; grep -q "OpenDirectory .*/log/io.github.jimbambuli.ahl.st.log same=True" $O/portal.log'
$CLI $P > /dev/null; SN=$(new $SL); $CLI $P -- --es cmd kill > /dev/null
chk "APP_ENDED: signal" 'swait $SL $SN "ST ended io.github.jimbambuli.ahl.st code 137 signal 9" 15'
$CLI $P > /dev/null; SN=$(new $SL); $CLI $P -- --es cmd crash > /dev/null
chk "APP_ENDED: exception" 'swait $SL $SN "ST ended io.github.jimbambuli.ahl.st code 10 signal -1" 15'
$CLI shell config put $P debug > /dev/null
$CLI shell grant $P android.permission.CAMERA; n=$(new $L); $CLI $P > /dev/null; swait $L $n 'camera true' 15; SN=$(new $SL)
# an app with permission definitions of its own comes and goes (PermissionManagerServiceImpl: onPackageInstalled and
# onPackageRemoved restore every package's permission state): the decisions of the other apps stay
$CLI --install $B/work.apk > $O/work.txt 2>&1; $CLI --remove io.github.jimbambuli.ahl.work --purge >> $O/work.txt 2>&1; n=$(new $SL); $CLI $P -- --es cmd exit > /dev/null; swait $SL $n "ST ended $P" 15
n=$(new $L); $CLI $P > /dev/null
chk "a granted permission stays while an app with own permissions is installed and removed" 'swait $L $n "ST create .*camera true" 15'
SN=$(new $SL)
n=$(new $BL); $CLI shell revoke $P android.permission.CAMERA
chk "a revoked permission ends the process" 'swait $BL $n "process $P pid .* ended" 10; sleep 1; n=$(new $L); $CLI $P > /dev/null; swait $L $n "ST create .*camera false" 15; ! since $SL $SN | grep -q "ST ended"'
# an app's pid is one of its own pid namespace: with the number the system's process has in its own, the app is not the system
# (ActivityManagerService grants its own pid every permission and every URI; the app's process gets that number sooner or later);
# the same asked through a service that asks with its own identity (media session: is that pid trusted)
SP=$(grep -a ' I ActivityManager: ' $AHL_HOME/log/system.log | tail -1 | awk '{print $3}'); n=$(new $L); $CLI $P -- --es cmd perm --ei pid $SP > /dev/null
chk "the system's pid named by an app is not the system" 'swait $L $n "ST perm pid $SP camera false uri false trusted false" 10'
$CLI shell grant $P android.permission.CAMERA
n=$(new $BL); $CLI clear $P > $O/clear.txt
chk "clear: data, permission decisions; the process ended" 'grep -qx Success $O/clear.txt && n2=$(new $L) && $CLI $P > /dev/null && swait $L $n2 "ST create .*marker false .*camera false" 15'
n=$(new $L); $CLI $P -- --es cmd clear > /dev/null; sleep 2; n=$(new $L); $CLI $P > /dev/null
chk "an app clears its own data" 'swait $L $n "ST create .*marker false" 15'
$CLI shell grant $P android.permission.CAMERA; n=$(new $BL); $CLI --remove $P > $O/remove.txt
chk "--remove: data kept" 'grep -qx Success $O/remove.txt && ! $CLI --list | grep -q "^$P" && [ -e $APPS/$P/ce/files/marker ] && [ ! -e $E ]'
chk "... the removed app's zygote ends with it" 'swait $BL $n "system zygote: AOSP.s zygote of uid ${U1##* } ended: its package was removed" 10'
# (a stop right after the change: AOSP writes permission and app op state 1 to 2 s later, AccessPersistence, and at the shutdown
# what is still pending, frameworks-base-0019)
$CLI stop > /dev/null   # the kept data is known to the next broker, too
chk "kept data is not another signer's" '[ $(rc $CLI --install $B/st_key.apk) = 1 ] && grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE $O/last.txt'
n=$(new $L); chk "a reinstall finds it: uid, data, permissions" '[ $(rc $CLI $B/st2.apk) = 0 ] && swait $L $n "ST create .*marker true uid ${U1##* } camera true" 20'
# --- 6: an installer without INSTALL_PACKAGES
# install unknown apps (PMS.canRequestPackageInstalls): the app op REQUEST_INSTALL_PACKAGES the user sets, kept by the broker
n=$(new $L); $CLI $P -- --es cmd unknown > /dev/null
chk "install unknown apps: not before the user allows it" 'swait $L $n "ST unknown false" 10'
$CLI shell cmd appops set $P REQUEST_INSTALL_PACKAGES allow > $O/appops.txt 2>&1; n=$(new $L); $CLI $P -- --es cmd unknown > /dev/null
chk "... allowed: true" 'swait $L $n "ST unknown true" 10'
$CLI stop > /dev/null; n=$(new $L); $CLI $P -- --es cmd unknown > /dev/null
chk "... still after the broker started again" 'swait $L $n "ST unknown true" 20'
$CLI shell cmd appops set $P REQUEST_INSTALL_PACKAGES deny >> $O/appops.txt 2>&1; n=$(new $L); $CLI $P -- --es cmd unknown > /dev/null
chk "... switched off: false" 'swait $L $n "ST unknown false" 10'
# an installer's session (the APK in its own files directory, as an app store downloads it): AOSP's PackageInstaller asks, its
# dialog a window of the desktop; the user's answer is a tap on its button (android:id/button1 install, button2 cancel), found in
# WindowManager's view dump
answer() { local b=button1 i v=; [ $1 = yes ] || b=button2
  for i in $(seq 60); do $CLI shell cmd window dump-visible-window-views > $O/views.zip 2> /dev/null
    v=$(python3 -I $B/viewdump.py $O/views.zip com.android.packageinstaller 2> /dev/null | python3 -I $B/viewdump.py --pick id/$b) && break; sleep 0.3; done
  [ -n "$v" ] && $CLI shell input tap $v > /dev/null 2>&1; }
$CLI shell cmd appops set $P REQUEST_INSTALL_PACKAGES allow >> $O/appops.txt 2>&1
D=$APPS/$P/ce/files; mkdir -p $D && cp $B/mod.apk $D/
BN=$(new $BL); n=$(new $L); $CLI $P -- --es cmd install > /dev/null
chk "another app installs: AOSP's PackageInstaller asks, its dialog a window of the desktop" 'swait $L $n "ST session -1 " 20 && swait $BL $BN "desktop tasks: told app [0-9]+ com.android.packageinstaller " 20 && K=$(since $BL $BN | sed -n "s/.*desktop tasks: told app \([0-9]*\) com.android.packageinstaller .*/\1/p" | head -1) && swait $BL $BN "desktop tasks: shown $K\$" 20'
chk "... yes: installed" 'answer yes && swait $L $n "ST session 0 io.github.jimbambuli.ahl.mod" 30 && $CLI --list | grep -q "^io.github.jimbambuli.ahl.mod"'
n=$(new $L); $CLI $P -- --es cmd install > /dev/null
chk "... no" 'swait $L $n "ST session -1 " 20 && answer no && swait $L $n "ST session 3 " 20'
# an update of an app it installed, asked without user action (USER_ACTION_NOT_REQUIRED, UPDATE_PACKAGES_WITHOUT_USER_ACTION)
n=$(new $L); $CLI $P -- --es cmd install --ez silent true > /dev/null
chk "its own installed app updated without asking the user" 'swait $L $n "ST session 0 io.github.jimbambuli.ahl.mod" 20 && ! since $L $n | grep -q "ST session -1 "'
n=$(new $L); $CLI $P -- --es cmd install --ez silent true > /dev/null
chk "... again within 30 s: the user is asked (here: no)" 'swait $L $n "ST session -1 " 20 && answer no && swait $L $n "ST session 3 " 20'
# (debug recordings, the bypass of the low target SDK block, a web link and pinned shortcuts: the part starterplus)
ES=$DATA/applications/io.github.Jimbambuli.ApkStarter.$P.shortcut.pinned.desktop
chk "--remove of what is not installed: 2" '[ $(rc $CLI --remove org.example.none) = 2 ]'
chk "--remove-all --purge" '[ $(rc $CLI --remove-all --purge) = 0 ] && [ -z "$($CLI --list)" ] && [ ! -e $APPS/$P/ce ] && [ ! -e $E ] && [ ! -e $ES ]'
SN=$(new $SL); chk "--setup-aurora: the starter" '[ $(rc $CLI --setup-aurora) = 0 ] && swait $SL $SN "ST setup aurora" 15'
cp $B/mod.apk "$O/else where/mod.apk"; SN=$(new $SL)
chk "an APK opened with the starter (double click): content://, not installed" '[ $(rc $CLI --uri "file://${O// /%20}/else%20where/mod.apk" $S) = 0 ] && swait $SL $SN "ST view application/vnd.android.package-archive content bytes $(stat -c %s $B/mod.apk)" 15 && ! $CLI --list | grep -q "^io.github.jimbambuli.ahl.mod"'
# --- the home screen: the starter takes the HOME role (default holder granted by the PermissionController, as RoleService has it) and `am start -a MAIN -c HOME` opens it
SN=$(new $SL)
chk "cmd activity start -a MAIN -c HOME: the starter, holder of the HOME role" '$CLI shell cmd activity start -W -a android.intent.action.MAIN -c android.intent.category.HOME > $O/home.txt 2>&1 && swait $SL $SN "ST home" 20 && $CLI shell cmd role get-role-holders android.app.role.HOME > $O/role.txt 2>&1 && grep -qx "$S" $O/role.txt'
# the system's packages share a sandbox: the broker socket of a uid serves only the processes forked for it. A program the
# starter's stand-in runs (keystore_cli_v2: a client of the service manager) at its own uid's socket, then at the installer's
SYS=$AHL_HOME/log/system.log; IU=$($CLI shell cmd package list packages -U com.android.packageinstaller | sed -n 's/.* uid:\([0-9]*\)$/\1/p')
starter --es cmd socket; chk "a program of a system package has its service manager at the socket of its package's uid" 'swait $SL $SN "ST socket uid own exit" 30 && ! grep -q "rpc: pid [0-9]* refused" $SYS'
starter --es cmd socket --es uid "$IU"; chk "... and none at the socket of another system package's uid (the installer's): refused" '[ -n "$IU" ] && swait $SL $SN "ST socket uid $IU exit none" 30 && grep -q "rpc: pid [0-9]* refused at the socket of uid $IU: forked for uid " $SYS'
since $SL 0 | grep -a "ST socket" | cut -c1-300 >> $O/socket.txt
kill $PP
cat $O/summary.txt
[ $ok = 0 ]
