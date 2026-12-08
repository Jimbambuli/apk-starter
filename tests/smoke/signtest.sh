# Smoke test "sign" (sourced by pkg.sh): whose APKs are verified when, on the device-ART path. The unchanged PackageManager
# verifies an APK's signature at its installation and again at the scan of /data/app when the APK's file changed (its
# modification time, ScanPackageUtils.collectCertificatesLI: "PATH changed; collecting certs"); an APK that fails its scan
# (contents that do not match the signature, another signer than the installed one) is deleted ("Deleting invalid package
# at", InstallPackageHelper), as on a device. Its signers and version: `dumpsys package`. What it logs: AHL_LOG/system.log
# (ahl.AppLogs). Every change of a file here is a file of $AHL_HOME, as if another program wrote it. Results in $O/summary.txt.
ok=0
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi >> $O/summary.txt; }
rm -f $O/summary.txt; export AHL_STARTER_APK=${AHL_STARTER_APK-/nonexistent}
P=io.github.jimbambuli.ahl.st SA=${SA:-$T/broker} SYS=$AHL_HOME/log/system.log L=$APPSLOG/io.github.jimbambuli.ahl.st.log REG=$AHL_HOME/reg
rc() { "$@" > $O/last.txt 2>&1 < /dev/null; echo $?; }
new() { wc -l < $1 2> /dev/null || echo 0; }
since() { tail -n +$(($2 + 1)) $1 2> /dev/null; }
swait() { for i in $(seq $(($4 * 10))); do since $1 $2 | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
apk() { ls $REG/*/$P-*/base.apk 2> /dev/null | head -1; }   # where PackageManager installed it (/data/app/~~X/PACKAGE-Y)
# a new broker (PackageManager scans /data/app); S: system.log's lines before it
again() { $CLI stop > /dev/null 2>&1; S=$(new $SYS); $CLI --list > $O/list.txt 2>&1; cp $SYS $O/system-$1.log; }
listed() { grep -q "^$P" $O/list.txt; }
collected() { since $SYS $S | grep -q "/$P-[^ ]* changed; collecting certs"; }
# InstallPackageHelper names the directory it scanned and deletes: the one /data/app/~~X that holds PACKAGE-Y
deleted() { local d=${A%/*/base.apk}; since $SYS $S | grep -qF "Deleting invalid package at /data/app/${d##*/}"; }
dump() { $CLI shell dumpsys package $P > $O/dump.txt 2>&1; }
$CLI --install $SA/st.apk > $O/install.txt 2>&1; A=$(apk)
chk "installed, its signer recorded" 'grep -qx Success $O/install.txt && [ -n "$A" ] && dump && grep -q "signatures:\[[0-9a-f]\{8\}" $O/dump.txt && grep -q "versionCode=1 " $O/dump.txt'
again 1; chk "not again while its file stays" 'listed && ! collected'
# (APEXes are left out: PackageManager keeps no setting of an APEX in packages.xml, Settings.writeLPr, so it collects their
# certificates at every start, as on a device)
chk "no system app is verified again" '! since $SYS $S | grep -v "\.apex changed" | grep -q "^.* /\(system\|product\|vendor\)/.* changed; collecting certs"'
touch $A; again 2; chk "another modification time: verified" 'listed && collected'
again 3; chk "... once" 'listed && ! collected'
# what is not what was installed
cp -p $A $O/st.keep
python3 -I - $A <<'PY'
import sys
f=sys.argv[1]; b=bytearray(open(f,'rb').read()); i=b.find(b'classes.dex')+60; b[i]^=1; open(f,'wb').write(b)
PY
touch -r $O/st.keep -d '+1 second' $A
again 4; chk "changed contents: refused and deleted, the others are there" '! listed && deleted && [ ! -e $A ] && $CLI shell cmd package list packages > $O/packages.txt 2>&1 && grep -qx "package:com.android.webview" $O/packages.txt && grep -qx "package:io.github.jimbambuli.apkstarter" $O/packages.txt'
chk "... nothing of it starts" '[ $(rc $CLI $P) != 0 ]'
n=$(new $L); chk "... who may install it again: its data stays" '[ $(rc $CLI $SA/st.apk) = 0 ] && swait $L $n "ST create" 20'
A=$(apk); cp $SA/st_key.apk $A; again 5; chk "another signer's APK: refused and deleted" '! listed && deleted'
# what an app can write
$CLI --install $SA/st.apk > /dev/null 2>&1; A=$(apk); W=$(readlink -f $AHL_HOME)
paths=/data/app/${A#$REG/}:/data/system/packages.xml:$W/reg/${A#$REG/}:$W/broker/system/packages.xml:$W/run/seed
real() { sha256sum $A $AHL_HOME/broker/system/packages.xml 2> /dev/null; ls $REG $AHL_HOME/broker/system; }
sum=$(real); n=$(new $L); $CLI $P -- --es cmd write --es paths $paths > /dev/null 2>&1; swait $L $n 'write done' 20
since $L $n | grep -a 'ST write' > $O/write.txt
chk "an app writes neither the installed APK nor the package records" '[ $(grep -c "ST write .* no no no no$" $O/write.txt) -ge 5 ] && [ "$sum" = "$(real)" ]'
# update, uninstall
$CLI --install $SA/st2.apk > $O/update.txt 2>&1; chk "an update: installed, its version recorded" 'grep -qx Success $O/update.txt && dump && grep -q "versionCode=2 " $O/dump.txt'
again 6; chk "... and not verified again" 'listed && ! collected'
# (of the same version: PackageManager refuses an older version first, INSTALL_FAILED_VERSION_DOWNGRADE)
chk "an update by another signer: refused" '[ $(rc $CLI --install $SA/st2_key.apk) = 1 ] && grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE $O/last.txt'
$CLI --remove $P > /dev/null 2>&1; chk "--remove: the data still for its signer" '! $CLI --list | grep -q "^$P" && [ $(rc $CLI --install $SA/st2_key.apk) = 1 ] && grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE $O/last.txt'
$CLI --remove $P --purge > /dev/null 2>&1; chk "--purge, then another signer's: installed" '[ $(rc $CLI --install $SA/st_key.apk) = 0 ]'
cat $O/summary.txt
[ $ok = 0 ]
