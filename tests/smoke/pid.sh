#!/bin/bash
# Smoke test "pid": a process of io.github.jimbambuli.ahl.pidtest whose pid in the app's own pid namespace equals the
# broker's pid (ActivityManagerService grants everything to MY_PID) asks the broker for a runtime permission of the app,
# as the shell's command line does; so does one with another pid. Neither may get it, and no caller of the broker (the
# shell's command line, the app) has the broker's pid: in a Flatpak both the broker and the shell's sub-sandbox begin at 2.
# usage: pid.sh TREE OUTDIR    exit 0 if both were refused (OUTDIR/summary.txt)
#   env AHL_BOX (as gui.sh): inside the Flatpak
if [ "$1" = helper ]; then   # beside the broker (gui.sh AHL_GUI_HELPER): its pid, from its log, for the app
  for i in $(seq 600); do p=$(sed -n 's/.*broker: serving .* broker pid \([0-9]*\) .*/\1/p' $2/broker.log 2>/dev/null); [ -n "$p" ] && break; sleep 0.1; done
  echo "broker pid ${p:-unknown}"; [ -n "$p" ] && echo $p > $2/hooks/broker-pid; exit 0
fi
if [ "$1" = drive ]; then   # after the app started (gui.sh AHL_GUI_DRIVE OUTDIR APPLOG): until it ran both, at most 10 min (up to pid_max forks)
  for i in $(seq 1200); do grep -aqE '^PID (done|FAILED)' $3 && break; sleep 0.5; done; exit 0
fi
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt
AHL_GUI_HELPER="bash $T/broker/pid.sh helper $O" AHL_GUI_DRIVE="bash $T/broker/pid.sh drive" \
  bash $T/broker/gui.sh $T $O $T/broker/pidtest.apk io.github.jimbambuli.ahl.pidtest 10173 "" "waitlog:PID own pid" > $O/gui.txt 2>&1
grep -a '^PID ' $O/app.log > $O/pid.txt
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
chk "the app ran both processes" "grep -q '^PID done' $O/pid.txt && ! grep -q '^PID FAILED' $O/pid.txt"
OP=$(sed -n 's/^PID own pid \([0-9]*\) .*/\1/p' $O/pid.txt)
chk "the app's own pid as it knows it (getRunningAppProcesses, getMyMemoryState)" "[ -n '$OP' ] && grep -qE '^PID own process: in getRunningAppProcesses true, getMyMemoryState pid $OP\$' $O/pid.txt"
chk "another pid: refused" "grep -qE '^PID control rc [1-9][0-9]* granted false' $O/pid.txt"
chk "the broker's pid was reached and refused (or a process of the sandbox has it)" "grep -qE '^PID same pid (rc [1-9][0-9]* granted false|taken by )' $O/pid.txt"
BP=$(cat $O/hooks/broker-pid 2>/dev/null)
chk "no caller but the broker itself (uid 1000) had its pid (shell, apps)" "[ -n '$BP' ] && grep -q 'from uid 2000 pid ' $O/broker.log && ! grep -E 'from uid [0-9]+ pid $BP( |\$|\))' $O/broker.log | grep -qv 'from uid 1000 pid '"
cat $O/pid.txt; cat $O/summary.txt; exit $ok
