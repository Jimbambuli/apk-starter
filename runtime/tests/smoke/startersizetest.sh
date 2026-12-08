# Smoke test "startersize" (sourced by pkg.sh): the size of an app's windows the command line sets (--size WxH, kept by
# AppConfig "size") reaches the app as its configuration. Results in $O/summary.txt.
ok=0
chk() { if eval "$2"; then echo "ok   $1"; else echo "FAIL $1   ($2)"; ok=1; fi >> $O/summary.txt; }
rm -f $O/summary.txt
P=io.github.jimbambuli.ahl.st B=$T/broker L=$APPSLOG/io.github.jimbambuli.ahl.st.log
rc() { "$@" > $O/last.txt 2>&1 < /dev/null; echo $?; }
new() { wc -l < $1 2> /dev/null || echo 0; }
since() { tail -n +$(($2 + 1)) $1 2> /dev/null; }
swait() { for i in $(seq $(($4 * 10))); do since $1 $2 | grep -qaE "$3" && return 0; sleep 0.1; done; echo "timeout: $3"; return 1; }
$CLI $B/st.apk > $O/install.txt 2>&1; swait $L 0 "ST create" 20
chk "--size: remembered" '[ $(rc $CLI --size 700x500 $P -- --es cmd kill) = 0 ]; sleep 2; n=$(new $L); $CLI $P > /dev/null; swait $L $n "ST create .*config 700x500" 20'
cat $O/summary.txt
[ $ok = 0 ]
