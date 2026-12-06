#!/bin/bash
# Smoke test "pim": contacts, call log and calendar through the providers of the system image (AOSP's ContactsProvider and
# CalendarProvider, unchanged) with io.github.jimbambuli.ahl.pim (READ/WRITE_CONTACTS, READ_CALL_LOG, READ/WRITE_CALENDAR
# granted) and io.github.jimbambuli.ahl.pim2 (the same permissions requested, not granted), in gui.sh with the system apps.
#   api   a local contact added, read, changed, deleted; the call log; a local calendar, an event with a reminder (the
#         provider's alarm: EVENT_REMINDER, its CalendarAlerts row), deleted; without the permissions: SecurityException
#   pick  ACTION_PICK of a contact in the Contacts app, the result read through its Uri
# usage: pim.sh TREE OUTDIR [PART...]    exit 0 if every check passed (OUTDIR/summary.txt)
T=$(readlink -f $1); O=$(mkdir -p $2 && readlink -f $2); B=$(readlink -f $T/broker); shift 2; PARTS=${*:-api pick}
rm -f $O/summary.txt
export AHL_SYSAPPS=1 AHL_HWUI_RENDERER=${AHL_HWUI_RENDERER-skiagl}
P=android.permission PIM=io.github.jimbambuli.ahl.pim
GRANTS="$P.READ_CONTACTS=granted $P.WRITE_CONTACTS=granted $P.READ_CALL_LOG=granted $P.READ_CALENDAR=granted $P.WRITE_CALENDAR=granted"
chk() { if grep -qE -- "$2" $3 2>/dev/null; then echo "ok   $1"; else echo "FAIL $1   ($2)"; fi >> $O/summary.txt; }
no() { if grep -qE -- "$2" $3 2>/dev/null; then echo "FAIL $1   ($(grep -E -- "$2" $3 | head -1 | cut -c1-200))"; else echo "ok   $1"; fi >> $O/summary.txt; }
for part in $PARTS; do case $part in
api)
  AHL_EXTRA="$B/pim2.apk ${PIM}2 10191" AHL_AM_URL="cadd,cread,cupd,cdel,calllog,calcal,calev,calread,calwait,caldel,next:${PIM}2,deny" \
    bash $B/gui.sh $T $O/api $B/pim.apk $PIM 10190 "$GRANTS" "waitlog:PIM done ${PIM}2" > $O/api.txt 2>&1
  L=$O/api/app.log L2=$O/api/run/log/${PIM}2.log
  chk "contacts: a local contact in one batch (raw contact, name, phone)" 'PIM cadd raw [0-9]+ results 3' $L
  chk "... read: name, number, its lookup Uri, a phone lookup" 'PIM cread Anna Muster \+41790000001 lookup 1 phonelookup 1' $L
  chk "... changed" 'PIM cupd rows 1' $L; chk "... read again" 'PIM cupd read Anna Beispiel \+41790000001' $L
  chk "... deleted" 'PIM cdel rows 1' $L; chk "... gone" 'PIM cdel read rows 0' $L
  chk "call log (ContactsProvider's CallLogProvider): empty" 'PIM calllog rows = 0' $L
  chk "calendar: a local calendar (its sync adapter)" 'PIM calcal [0-9]+ calendars 1' $L
  chk "... an event with a reminder" 'PIM calev event [0-9]+ reminder [0-9]+' $L
  chk "... its instance" 'PIM calread instances 1 AHL Termin#mine' $L
  chk "... the reminder: EVENT_REMINDER of the provider's alarm" 'PIM reminder content://com.android.calendar/[0-9]+ alarmTime [0-9]+' $L
  chk "... and its CalendarAlerts row" 'PIM calwait alerts 1 AHL Termin minutes 1' $L
  chk "... deleted" 'PIM caldel rows = 1' $L; chk "... gone" 'PIM calread instances 0$' $L
  for x in "contacts read" "contacts write" "calllog read" "calendar read" "calendar write"; do
    chk "without the permission: $x refused" "PIM deny $x = SecurityException" $L2
  done
  no "no failure" 'FAILED' $L; no "... in the other app" 'FAILED' $L2
  no "the providers run without unimplemented calls" 'UNIMPLEMENTED' $O/api/broker.log;;
pick)
  AHL_AM_URL="cadd,pick" bash $B/gui.sh $T $O/pick $B/pim.apk $PIM 10190 "$GRANTS" "waitlog:PIM done cadd" wait:6 app:com.android.contacts shot:list \
    "click:Anna Muster" app:$PIM "waitlog:PIM picked" > $O/pick.txt 2>&1
  chk "ACTION_PICK: the Contacts app lists the contact, the pick comes back" 'PIM result 1 -1 content://com.android.contacts/contacts/lookup/' $O/pick/app.log
  chk "... read through the returned Uri (its grant)" 'PIM picked content://com.android.contacts/[^ ]+ name Anna Muster' $O/pick/app.log;;
esac; done
cat $O/summary.txt; ! grep -q '^FAIL' $O/summary.txt
