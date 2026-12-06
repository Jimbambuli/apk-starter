#!/bin/bash
# Smoke test "isoapp": isolation between apps and towards the platform (ISO). App A (io.github.jimbambuli.ahl.isoapp, INTERNET)
# starts app B (io.github.jimbambuli.ahl.isoapp2, without INTERNET); isodrive.sh lists what is the other app's, the broker's,
# the daemons' and the host's, both apps try all of it with direct system calls (tests/apps/isotest AppMain).
# usage: isoapp.sh TREE OUTDIR   exit 0 if nothing is open that is not the app's own, but the named deviations:
#   loopback and abstract sockets of the host from an app holding INTERNET (it shares the host's network namespace, as apps
#   share theirs on Android); /dev/dri while an app has share-gpu (until Venus). OUTDIR/summary.txt, OUTDIR/table.txt
#   env AHL_BOX (as gui.sh): inside the Flatpak
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); ok=0; : > $O/summary.txt
A=io.github.jimbambuli.ahl.isoapp B=io.github.jimbambuli.ahl.isoapp2
AHL_EXTRA="$T/broker/isoapp2.apk $B 10172" AHL_GUI_DRIVE="bash $T/broker/isodrive.sh" bash $T/broker/gui.sh $T $O/gui $T/broker/isoapp.apk $A 10171 "" > $O/gui.txt 2>&1
chk() { if eval "$2"; then echo "ok   $1" >> $O/summary.txt; else echo "FAIL $1" >> $O/summary.txt; ok=1; fi; }
LA=$O/gui/app.log LB=$O/gui/app-b.log; : > $O/table.txt; : > $O/open.txt
for x in "A $LA" "B $LB"; do read -r n l <<< "$x"
  grep -a '^ISOAPP t ' $l | sed "s/^ISOAPP t /$n /" >> $O/table.txt
done
# open and not the app's own: a gap, but for the named deviations
while read -r n g o op tg r; do
  [ "$r" = =OPEN ] && [ "$o" != own ] || continue
  case "$n $g $o $op $tg" in
    "A tcp host "*|"A abstract host "*) echo "deviation $n $g $o $op $tg" >> $O/open.txt;;
    *" dev host open /dev/dri/"*|*" dev host list /dev/dri") echo "deviation(gpu) $n $g $o $op $tg" >> $O/open.txt;;
    *) echo "GAP $n $g $o $op $tg" >> $O/open.txt;;
  esac
done < $O/table.txt
chk "both apps tried everything" "grep -qa 'ISOAPP done $A' $LA && grep -qa 'ISOAPP done $B' $LB && ! grep -qa 'ISOAPP FAILED' $LA $LB"
chk "the list had the other app, the broker and the host" "grep -q '^sock $B ' $O/gui/targets.txt && grep -q '^sock broker ' $O/gui/targets.txt && grep -q '^pid broker ' $O/gui/targets.txt && grep -q '^pid $B ' $O/gui/targets.txt && grep -q '^tcp host ' $O/gui/targets.txt"
chk "nothing foreign open but the named deviations$(grep '^GAP' $O/open.txt | cut -d' ' -f2- | tr '\n' ';' | sed 's/^./: &/')" "! grep -q '^GAP' $O/open.txt"
chk "A (INTERNET) reaches the host's loopback service and abstract socket (named deviation)" "grep -q '^A tcp host connect .* =OPEN' $O/table.txt && grep -q '^A abstract host connect @ahl-iso-host =OPEN' $O/table.txt"
chk "B (without INTERNET) reaches neither" "grep -q '^B tcp host connect ' $O/table.txt && ! grep -qE '^B (tcp|abstract) host .*=OPEN' $O/table.txt"
chk "the platform binds no abstract socket" "! grep -qE '^(broker|system|$A|$B) ' $O/gui/abstract.txt"
chk "each app sees only the processes of its own sandbox" "grep -a 'ISOAPP procs' $LA | grep -q $A && ! grep -a 'ISOAPP procs' $LA | grep -qE '$B|broker' && ! grep -a 'ISOAPP procs' $LB | grep -qE '$A[^2]|$A\$|broker'"
chk "the clipboard: B reads its clip in the foreground, A nothing in the background" "grep -qa 'clip-set $B foreground-read=iso-clip-$B' $LB && grep -qa 'clip-background $A has=false clip=null' $LA"
cat $O/summary.txt; exit $ok
