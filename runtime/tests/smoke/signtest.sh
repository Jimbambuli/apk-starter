# Smoke test "sign" (sourced by pkg.sh, and by flatpak/sign.sh): whose APKs are verified when (ahl.Signers). Results in $O/summary.txt.
# SA: the directory of the test APKs (default: the tree's). Every registry change here is a file of $AHL_HOME, as if another program wrote it.
ok=0
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi >> $O/summary.txt; }
rm -f $O/summary.txt; export AHL_STARTER_APK=${AHL_STARTER_APK-/nonexistent}
P=io.github.jimbambuli.ahl.st SA=${SA:-$T/broker} BL=$AHL_HOME/log/broker.log L=$APPSLOG/io.github.jimbambuli.ahl.st.log REG=$AHL_HOME/reg REC=$AHL_HOME/broker/system/signers/io.github.jimbambuli.ahl.st
rc() { "$@" > $O/last.txt 2>&1 < /dev/null; echo $?; }
new() { wc -l < $1 2> /dev/null || echo 0; }
swait() { for i in $(seq $(($4 * 10))); do tail -n +$(($2 + 1)) $1 2> /dev/null | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
again() { $CLI stop > /dev/null 2>&1; $CLI --list > $O/list.txt 2>&1; cp $BL $O/broker-$1.log; }   # a new broker (its log: $BL)
verified() { grep -q "certificates of $1 verified" $BL; }
listed() { grep -q "^$P" $O/list.txt; }
$CLI --install $SA/st.apk > $O/install.txt 2>&1
chk "verified at the installation" 'grep -qx Success $O/install.txt && verified $P && [ -s $REC ]'
again 1; chk "not again while its files stay" 'listed && ! verified $P'
chk "no system package's contents are read" '! grep -q "certificates of .* verified" $BL && grep -q "installed com.android.webview " $BL'
chk "its certificate is the one that signed it" 'grep -q "^signer [0-9A-F]\{64\}$" $REC && grep -q "^cert 30" $REC'
touch $REG/$P/base.apk; again 2; chk "another modification time: verified" 'listed && verified $P'
again 3; chk "... once" 'listed && ! verified $P'
cp -p $REG/$P/base.apk $O/st.keep; cp -p $O/st.keep $REG/$P/base.new; mv $REG/$P/base.new $REG/$P/base.apk; again 4; chk "another inode: verified" 'listed && verified $P'
printf x | dd of=$REC bs=1 seek=40 conv=notrunc 2> /dev/null; again 5; chk "a damaged record: verified" 'listed && verified $P && grep -q "stored certificates of $P: .*damaged" $BL'
truncate -s 100 $REC; again 6; chk "a cut record: verified" 'listed && verified $P'
rm $REC; again 7; chk "no record: verified" 'listed && verified $P && [ -s $REC ]'
# what is not what was installed
python3 -I - $REG/$P/base.apk <<'PY'
import sys
f=sys.argv[1]; b=bytearray(open(f,'rb').read()); i=b.find(b'classes.dex')+60; b[i]^=1; open(f,'wb').write(b)
PY
touch -r $O/st.keep -d '+1 second' $REG/$P/base.apk
again 8; chk "changed contents: refused, the others are there" '! listed && grep -q "$P not loaded: .*" $BL && grep -q "installed com.android.webview " $BL'
chk "... nothing of it starts" '[ $(rc $CLI $P) != 0 ]'
printf x | dd of=$REC bs=1 seek=40 conv=notrunc 2> /dev/null; again 9; chk "... with a damaged record too" '! listed && grep -q "$P not loaded" $BL'
cp -p $O/st.keep $REG/$P/base.apk; again 10; chk "what was installed is back: loaded" 'listed && verified $P'
$CLI $P > /dev/null 2>&1; swait $L 0 'ST create' 20
cp $SA/st_key.apk $REG/$P/base.apk; again 11; chk "another signer's APK: refused" '! listed && grep -q "$P not loaded: .*signed by" $BL'
chk "... its data is for the signer it had" '[ $(rc $CLI --install $SA/st_key.apk) = 1 ] && grep -q INSTALL_FAILED_UPDATE_INCOMPATIBLE $O/last.txt'
n=$(new $L); chk "... who may install it again" '[ $(rc $CLI $SA/st.apk) = 0 ] && swait $L $n "ST create .*marker true" 20'
# what an app can write
W=$(readlink -f $AHL_HOME)
paths=/data/app/$P/base.apk:/data/app/packages.conf:/data/app/com.android.webview/base.apk:/data/system/signers/$P:$W/reg/$P/base.apk:$W/reg/packages.conf:$W/broker/system/signers/$P:$W/run/view/$P/app/$P/base.apk:$W/run/seed
real() { sha256sum $REG/$P/base.apk $REG/packages.conf $REC $AHL_HOME/run/seed; ls $AHL_HOME/run $REG $AHL_HOME/broker/system/signers; }
sum=$(real); n=$(new $L); $CLI $P -- --es cmd write --es paths $paths > /dev/null 2>&1; swait $L $n 'write done' 20
tail -n +$((n + 1)) $L | grep -a 'ST write' > $O/write.txt
# (seed, beside what it has mounted: in a Flatpak sub-sandbox that is a private tmpfs, nothing of it comes out)
chk "an app writes neither the registry nor the records" '[ $(grep -c "ST write .* no no no no$" $O/write.txt) -ge 8 ] && [ "$sum" = "$(real)" ]'
# update, uninstall
n=$(new $BL); $CLI --install $SA/st2.apk > /dev/null 2>&1; chk "an update: verified, its record" 'tail -n +$((n + 1)) $BL | grep -q "certificates of $P verified" && grep -qx "version 2" $REC'
again 12; chk "... and not again" 'listed && ! verified $P'
$CLI --remove $P > /dev/null 2>&1; chk "--remove: no record" '[ ! -e $REC ] && grep -q "^$P .* kept=2:" $REG/packages.conf'
chk "... the data still for its signer" '[ $(rc $CLI --install $SA/st_key.apk) = 1 ]'
$CLI --remove --purge $P > /dev/null 2>&1 || $CLI --remove $P --purge > /dev/null 2>&1; chk "--purge, then another signer's: verified" '[ $(rc $CLI --install $SA/st_key.apk) = 0 ] && [ -s $REC ] && grep -qx "version 1" $REC'
cat $O/summary.txt
[ $ok = 0 ]
