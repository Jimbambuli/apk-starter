#!/bin/bash
# dexruntest.sh DEXRUN OUT N: dexrun that is told to pause at once and is then killed, in a pid namespace whose pid 1 has its session
# (as in a portal sub-sandbox): nothing of its command is left; its commands one after the other;
# spawn --retry (the sandboxes in a Flatpak). Used by dexopt.sh; OUT: "ok"/"FAIL" lines
D=$(readlink -f $1); T=$(mktemp -d); cat > $T/in.sh <<IN
n=0
for i in \$(seq $3); do
  mkfifo $T/p; exec 9<> $T/p; unlink $T/p; printf p >&9
  taskset -c \$(taskset -cp \$\$ | grep -oE '[0-9]+' | tail -1) $D now /bin/sleep 98713 <&9 2> /dev/null & P=\$!
  sleep 0.05; kill -9 \$P; sleep 0.05; exec 9>&-
  # the command ends after its supervisor (PR_SET_PDEATHSIG), not with it: wait for that, then count what stayed
  # pgrep and kill see this bwrap's own pid namespace only (its own /proc): never a process of another run
  for w in \$(seq 100); do pgrep -f 'sleep 98713' > /dev/null || break; sleep 0.1; done
  for q in \$(pgrep -f 'sleep 98713'); do n=\$((n+1)); kill -9 \$q; done
done; echo "left \$n"
IN
bwrap --unshare-pid --bind / / --dev-bind /dev /dev --proc /proc bash $T/in.sh > $T/out 2> /dev/null
c() { sleep 1 | $D now "$@" > $T/c 2>&1; echo "$? $(tr '\n' ' ' < $T/c)"; }
{
grep -qx 'left 0' $T/out && echo "ok   a paused dex2oat ends with its supervisor" || echo "FAIL a paused dex2oat ends with its supervisor ($(cat $T/out))"
[ "$(c /bin/echo 1 --then /bin/echo 2 --try /bin/false)" = "0 1 2 " ] && [ "$(c /bin/false --then /bin/echo 2)" = "1 " ] && echo "ok   commands one after the other" || echo "FAIL commands one after the other"
# spawn --retry: what never began is tried again, what began is not
t() { echo 0 > $T/n; ${D%/*}/spawn - - --retry /bin/bash -c 'n=$(($(cat $1) + 1)); echo $n > $1; '"$1" x $T/n 2> /dev/null; echo "$? $(cat $T/n)"; }
[ "$(t '[ $n -lt 3 ] && exit 1; echo >&200; exit 7')" = "7 3" ] && [ "$(t 'echo >&200; exit 1')" = "1 1" ] && [ "$(t 'exit 2')" = "2 1" ] && echo "ok   a sandbox that did not begin is tried again" || echo "FAIL a sandbox that did not begin is tried again"
} >> $2
unlink $T/in.sh; unlink $T/out; unlink $T/c; unlink $T/n; rmdir $T
