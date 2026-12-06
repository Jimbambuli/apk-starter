# Smoke test "microg" (sourced by pkg.sh; MG: a directory with GmsCore and Companion from microg.org): installed with the
# command line, then what io.github.jimbambuli.ahl.gmstest gets from microG (also its network location provider as the system's); its GT lines in $O/gt.txt, results in $O/summary.txt
ok=0; chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi >> $O/summary.txt; }
rm -f $O/summary.txt; BL=$AHL_HOME/log/broker.log
GOOGLE=f0fd6c5b410f25cb25c3b53346c8972fae30f8ee7411df910480ad6b2d60db83   # Google's certificate (Pm.GOOGLE_SIGNER)
$CLI --install $MG/com.android.vending-*.apk > $O/i1.txt 2>&1; $CLI --install $MG/com.google.android.gms-*.apk > $O/i2.txt 2>&1
chk "Companion and GmsCore installed" 'grep -qx Success $O/i1.txt && grep -qx Success $O/i2.txt'
$CLI --install $T/broker/gmstest.apk > $O/i3.txt 2>&1
for m in ACCESS_COARSE_LOCATION ACCESS_FINE_LOCATION; do $CLI shell grant io.github.jimbambuli.ahl.gmstest android.permission.$m > /dev/null 2>&1; done   # the user's yes
$CLI io.github.jimbambuli.ahl.gmstest > /dev/null 2>&1; waitlog $APPSLOG/io.github.jimbambuli.ahl.gmstest.log 'GT done' ${GTWAIT:-240}
grep -a 'GT ' $APPSLOG/io.github.jimbambuli.ahl.gmstest.log > $O/gt.txt; cat $O/gt.txt
chk "GmsCore seen with Google's signature (spoofed for microG)" "grep -q 'package com.google.android.gms version .* signature $GOOGLE' $O/gt.txt"
chk "Companion seen with Google's signature" "grep -q 'package com.android.vending version .* signature $GOOGLE' $O/gt.txt"
chk "account authenticator com.google of GmsCore" 'grep -q "authenticator com.google com.google.android.gms" $O/gt.txt'
chk "addAccount: microG's sign-in screen" 'grep -q "addAccount intent com.google.android.gms/" $O/gt.txt'
chk "push registration reaches GmsCore" 'grep -q "register service com.google.android.gms/" $O/gt.txt'
chk "... and it answers" '! grep -q "register answer none" $O/gt.txt && grep -q "register answer" $O/gt.txt'
chk "licensing service of Companion" 'grep -q "licensing connected com.android.vending/" $O/gt.txt'
chk "network provider: microG's, bound as the system's" 'grep -q "bindService com.google.android.gms/org.microg.gms.location.provider.NetworkLocationProviderService" $BL'
chk "... not the test app's (no INSTALL_LOCATION_PROVIDER)" '! grep -q "bindService io.github.jimbambuli.ahl.gmstest/.NotAProvider" $BL'
chk "... initialized before the app's first question (enabled)" 'grep -q "network enabled true" $O/gt.txt'
chk "network location answered (a fix or null)" 'grep -qE "network location (null|fix)" $O/gt.txt'
chk "manifest properties of GmsCore read (S+ rules by its target SDK)" '! grep -q "properties of com.google.android.gms not read" $BL'
cat $O/summary.txt
[ $ok = 0 ]
