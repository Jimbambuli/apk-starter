#!/bin/bash
# Smoke test "id": identity of an app's processes (io.github.jimbambuli.ahl.idtest, Fassung 7 §5): the uid as each way of
# asking answers it in an app process and in an isolated one; two processes of one app (getCallingUid/getCallingPid,
# callback, descriptor, death notification); a session handed to another process (SCM_RIGHTS) ends with its connector;
# a child forked without exec cannot use its parent's session (as AOSP's libbinder after fork), the parent's goes on; the
# WebView renderer crashes and a new one starts. Recorded, not checked: the zygote's control connection taken by the app (ZF1).
# usage: id.sh TREE OUTDIR    exit 0 if all hold (OUTDIR/summary.txt; OUTDIR/id.txt: the app's lines)
#   env AHL_BOX (as gui.sh): inside the Flatpak
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt
U=10175
AHL_WEBVIEW=1 bash $T/broker/gui.sh $T $O $T/broker/idtest.apk io.github.jimbambuli.ahl.idtest $U "" "waitlog:ID inherit main afterwards" wait:3 > $O/gui.txt 2>&1
cat $O/*.log | grep -a '^ID ' > $O/id.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
v() { sed -n "$1" $O/id.txt | head -1; }
MAIN=$(v 's/^ID uid app pid \([0-9]*\) .*/\1/p'); TWO=$(v 's/^ID b2 main pid .*, two: caller .*, own pid \([0-9]*\) .*/\1/p')
chk "ran to the end" "grep -q '^ID done' $O/id.txt && ! grep -q 'FAILED' $O/id.txt"
# §5: the Android uid through Process.myUid, Os.getuid and libc; system call, file owner and /proc are the user's (named deviation)
chk "uid in the app process: Android uid for Process.myUid, Os.getuid, getuid, geteuid" "grep -qE '^ID uid app pid [0-9]+ Process.myUid=$U Os.getuid=$U getuid=$U geteuid=$U ' $O/id.txt"
chk "uid in the isolated process: its own isolated uid likewise" "grep -qE '^ID iso: caller uid $U pid $MAIN, own pid [0-9]+ Process.myUid=(99[0-9]{3}) Os.getuid=\\1 getuid=\\1 geteuid=\\1 ' $O/id.txt"
chk "B2: the second process sees the app's uid and the caller's pid" "[ -n '$MAIN' ] && [ -n '$TWO' ] && [ $MAIN != $TWO ] && grep -qE '^ID b2 main pid $MAIN, two: caller uid $U pid $MAIN, own pid $TWO Process.myUid=$U ' $O/id.txt"
chk "B2: callback from the second process with its pid" "grep -q '^ID b2 callback from uid $U pid $TWO\$' $O/id.txt && grep -q '^ID b2 two: callback answered by pid $MAIN\$' $O/id.txt"
chk "B2: a descriptor to the second process" "grep -q '^ID b2 fd two: read id-fd-$MAIN\$' $O/id.txt"
chk "B2: its end: death notification, then DeadObjectException" "grep -q '^ID b2 death notification after' $O/id.txt && grep -q '^ID b2 call after its end: DeadObjectException' $O/id.txt"
chk "a session handed on (SCM_RIGHTS) ends with its connector: the holder sees the end on all" "grep -qE '^ID scm got [1-9][0-9]* descriptors from pid $TWO ' $O/id.txt && grep -qE '^ID scm after the connector.s end:.* [0-9]+=eof' $O/id.txt && ! grep -qE '^ID scm after the connector.s end:.*=open' $O/id.txt"
# AOSP: ProcessState::childPostFork closes the driver descriptor, a call fails with EBADF (Java: "Bad file descriptor")
chk "a forked child cannot use its parent's session (EBADF as AOSP after fork), the parent's goes on" "grep -qE '^ID inherit child pid [0-9]+ java.lang.RuntimeException: Bad file descriptor' $O/id.txt && grep -qE '^ID scm child pid [0-9]+ java.lang.RuntimeException: Bad file descriptor' $O/id.txt && grep -q '^ID inherit main afterwards memstate pid $MAIN\$' $O/id.txt && grep -qa 'RpcSession can not be used after fork' $O/*.log && ! grep -qa 'Terminating!' $O/*.log"
chk "WebView: the renderer crashed, a new WebView got a new one" "grep -q '^ID web renderer of page 1 gone, crashed true' $O/id.txt && grep -q '^ID web page 2 finished' $O/id.txt && [ \$(grep -cE 'forked as pid [0-9]+ uid 99[0-9]{3}' $O/broker.log) -ge 3 ]"
cat $O/id.txt; cat $O/summary.txt; exit $ok
