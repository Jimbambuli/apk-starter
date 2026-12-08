# slotq.sh (sourced by bau and bin/slot.sh): one first-come-first-served queue for the run slots lauf.lock.N of a machine.
# Who wants slots joins with a ticket (a file in SQ_DIR, name: nanoseconds since 1970 and the pid; content: pid, label, slots
# wanted, enq). Only the oldest live ticket tries to take its slots (all or nothing, the caller's own try, e.g. bau's try_slots);
# the others wait and hold nothing, so no one waits while holding part of the slots (no deadlock) and no later run overtakes an
# earlier one. With its slots the ticket becomes a hold record (hold-TICKET, run = when it got them) until the slots are given
# back; its duration per label goes to SQ_DIR/durations, from which the expected wait of a new ticket is estimated.
# A ticket or hold record whose pid is gone is removed by whoever looks next.
# Needs SQ_BASE (the directory of lauf.lock.N), SQ_SLOTS (their number).
SQ_DIR=${SQ_BASE:?}/slotq; SQ_TICKET=
_sq() { sed -n "s/^$2=//p" $SQ_DIR/$1 2> /dev/null | head -1 || true; }   # _sq FILE FIELD
sq_live() {   # sq_live [hold-]: the live tickets (or hold records), oldest first
  local t; for t in $(ls $SQ_DIR 2> /dev/null | grep -E "^${1:-}[0-9]{19}-[0-9]+\$" | sort); do
    if kill -0 "$(_sq $t pid)" 2> /dev/null; then echo $t; else rm -f $SQ_DIR/$t; fi
  done
}
sq_expect() {   # sq_expect LABEL: typical duration in s (median of the last 5 recorded), empty if none
  tail -n 400 $SQ_DIR/durations 2> /dev/null | awk -v l="$1" '$1 == l {print $2}' | tail -5 | sort -n | awk '{a[NR]=$1} END {if (NR) print a[int((NR + 1) / 2)]}'
}
# sq_status: position of my ticket and the expected wait: the slot-seconds still to come of the holders and of the tickets ahead
# (each its label's typical duration times its slots), spread over all slots
sq_status() {
  local t n=0 w=0 e r unk= now=$(date +%s)
  for t in $(sq_live hold-); do
    e=$(sq_expect "$(_sq $t label)"); [ -n "$e" ] || { unk=" (and more: no earlier duration known)"; continue; }
    r=$(_sq $t run); e=$(( e - (now - ${r:-$now}) )); [ $e -gt 0 ] || e=0; w=$(( w + e * $(_sq $t n) ))
  done
  for t in $(sq_live); do
    [ $t = "$SQ_TICKET" ] && break; n=$((n + 1))
    e=$(sq_expect "$(_sq $t label)"); [ -n "$e" ] || { unk=" (and more: no earlier duration known)"; continue; }
    w=$(( w + e * $(_sq $t n) ))
  done
  echo "position $((n + 1)), $n ahead, $(sq_live hold- | wc -l) holding, expected wait about $(( w / SQ_SLOTS / 60 )) min$unk"
}
sq_join() {   # sq_join LABEL N [PID]: a ticket for N slots (PID: whose; default this shell)
  mkdir -p $SQ_DIR
  SQ_TICKET=$(printf '%019d-%d' $(date +%s%N) ${3:-$$})
  printf 'pid=%d\nlabel=%s\nn=%d\nenq=%d\n' ${3:-$$} "$1" $2 $(date +%s) > $SQ_DIR/.new-$SQ_TICKET && mv $SQ_DIR/.new-$SQ_TICKET $SQ_DIR/$SQ_TICKET
}
sq_front() { [ "$(sq_live | head -1)" = "$SQ_TICKET" ]; }   # my ticket is the oldest live one
# sq_turn MAXWAIT: waits until my ticket is the front (status lines on stderr when they change); 1 after MAXWAIT s
sq_turn() {
  local t0=$(date +%s) st last=
  until sq_front; do
    st=$(sq_status); [ "$st" = "$last" ] || { echo "slots: ${SQ_LABEL:-queue} $st" >&2; last=$st; }
    [ $(( $(date +%s) - t0 )) -ge $1 ] && return 1
    sleep 2
  done
}
sq_got() {   # the slots are taken: the ticket becomes a hold record
  [ -n "$SQ_TICKET" ] || return 0
  printf 'run=%d\n' $(date +%s) >> $SQ_DIR/$SQ_TICKET; mv $SQ_DIR/$SQ_TICKET $SQ_DIR/hold-$SQ_TICKET
}
sq_leave() {   # the slots given back (or no turn): the record away, the duration of a hold recorded
  [ -n "$SQ_TICKET" ] || return 0
  local h=$SQ_DIR/hold-$SQ_TICKET r
  if [ -e $h ]; then r=$(_sq hold-$SQ_TICKET run); [ -n "$r" ] && echo "$(_sq hold-$SQ_TICKET label) $(( $(date +%s) - r ))" >> $SQ_DIR/durations; rm -f $h; fi
  rm -f $SQ_DIR/$SQ_TICKET; SQ_TICKET=
}
