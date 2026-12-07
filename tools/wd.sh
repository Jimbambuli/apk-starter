#!/bin/bash
# wd.sh STALL_S MAX_S LOG -- CMD...: run CMD under a watchdog, so that nothing hangs for ever (bau's smoke parts, remote runs).
# Stall: LOG unchanged, nothing new below WD_WATCH and no CPU used by CMD's processes for STALL_S seconds. On a stall or after
# MAX_S: diagnostics in LOG.hang (process tree, kernel stacks and wait channels; Java and ART VMs get SIGQUIT and write their
# thread dumps to their logs; the logcat of a device world's app_process64), then every process of the run ends. Exit 124 and
# "hang: ..." or "timeout: ..." on stdout and in LOG; otherwise CMD's exit code.
# CMD's processes: its process group, plus with WD_MARK every process whose command line or environment contains WD_MARK
# (a sandbox in a session of its own). Optional: WD_WATCH (paths whose newest file counts as progress), WD_KEEP_OUTPUT=1
# (CMD keeps this script's stdout and stderr instead of appending them to LOG).
set -u
stall=$1 max=$2 log=$3; shift 3; [ "${1:-}" = "--" ] && shift
watch=${WD_WATCH:-} mark=${WD_MARK:-} keep=${WD_KEEP_OUTPUT:-}; unset WD_WATCH WD_MARK WD_KEEP_OUTPUT   # not for CMD
if [ "$keep" = 1 ]; then setsid bash -c 'exec "$@"' wd "$@" & else setsid bash -c 'exec "$@"' wd "$@" >>"$log" 2>&1 & fi
pid=$!
pg=$pid start=$(date +%s) last=$start lastcpu=0 lastsize=-1 lastnew=
# the run's processes; their CPU time in ticks (fields after the command name, which may contain spaces: pgrp 3, utime 12, stime 13)
# (this script and its own helpers name WD_MARK too: a process below this script but not below CMD is not the run's)
mine() { local q=$1 f; while [ "$q" -gt 1 ]; do [ "$q" = $pid ] && return 0; [ "$q" = $$ ] && return 1
  f=$(cat /proc/$q/stat 2>/dev/null) || return 1; f=(${f##*) }); q=${f[1]}; done; return 0; }
procs() { local p; pgrep -g $pg; [ -n "$mark" ] || return 0
  for p in $(grep -lsaF -- "$mark" /proc/[0-9]*/cmdline /proc/[0-9]*/environ | cut -d/ -f3 | sort -un); do mine $p && echo $p; done; }
cpu() { local p s=0 f; for p in $(procs | sort -un); do f=$(cat /proc/$p/stat 2>/dev/null) || continue; f=(${f##*) })
  s=$(( s + ${f[11]:-0} + ${f[12]:-0} )); done; echo $s; }
newest() { [ -n "$watch" ] && find $watch -newermt "@$start" -printf '%T@\n' 2>/dev/null | sort -n | tail -1; }
diag() {
  local ps=$(procs | sort -un) p
  { echo "== $1 at $(date '+%F %T') after $(( $(date +%s) - start )) s"; ps -o pid,ppid,stat,etime,wchan:24,args -p "$(echo $ps | tr ' ' ,)" 2>/dev/null
    for p in $ps; do echo "-- $p $(tr '\0' ' ' </proc/$p/cmdline 2>/dev/null | cut -c1-200)"; cat /proc/$p/stack 2>/dev/null | head -12
      for t in /proc/$p/task/*; do echo "$(cat $t/comm 2>/dev/null) $(cat $t/wchan 2>/dev/null)"; done | sort | uniq -c; done
  } >"$log.hang" 2>&1
  for p in $ps; do case "$(cat /proc/$p/comm 2>/dev/null)" in java|dalvikvm*|app_process*|ahl.*|*.*) kill -QUIT $p 2>/dev/null;; esac; done; sleep 3
  for p in $ps; do [ "$(cat /proc/$p/comm 2>/dev/null)" = app_process64 ] && [ -x /proc/$p/root/system/bin/logcat ] &&
    nsenter -t $p -U -m --preserve-credentials /system/bin/logcat -d -b all >"$log.hang.logcat-$p" 2>&1; done
  kill -TERM -$pg $ps 2>/dev/null; sleep 5; kill -KILL -$pg $ps 2>/dev/null; wait $pid 2>/dev/null
  echo "$1: no progress for ${stall}s or over ${max}s; diagnostics in $log.hang" | tee -a "$log"; exit 124
}
while kill -0 $pid 2>/dev/null; do
  sleep 10; now=$(date +%s); size=$(stat -c %s "$log" 2>/dev/null || echo 0); c=$(cpu); n=$(newest)
  if [ "$size" != "$lastsize" ] || [ "$n" != "$lastnew" ] || [ "$c" -gt $(( lastcpu + 50 )) ]; then last=$now lastsize=$size lastnew=$n lastcpu=$c; fi
  [ $(( now - start )) -gt $max ] && diag timeout
  [ $(( now - last )) -gt $stall ] && diag hang
done
wait $pid
