#!/bin/bash
# wd.sh STALL_S MAX_S LOG -- CMD...: run CMD under a watchdog, so that nothing hangs for ever (bau's smoke parts, remote runs).
# Stall: LOG unchanged, nothing new below WD_WATCH and no CPU used by CMD's processes for STALL_S seconds. On a stall or after
# MAX_S (at most 7200): diagnostics in LOG.hang (process tree, kernel stacks and wait channels; Java and ART VMs get SIGQUIT and
# write their thread dumps to their logs; the logcat of a device world's app_process64; every step at most 10 s), then every
# process of the run ends. Exit 124 and "hang: ..." or "timeout: ..." on stdout and in LOG; otherwise CMD's exit code.
# CMD's processes: its process group, plus with WD_MARK every process whose command line or environment contains WD_MARK
# (a sandbox in a session of its own). Optional: WD_WATCH (paths whose newest file counts as progress), WD_KEEP_OUTPUT=1
# (CMD keeps this script's stdout and stderr instead of appending them to LOG).
# Run register: the outermost wd.sh of a run writes WD_RUNS/ID.run at its start (pid, start, limits, log, round, command) and
# WD_RUNS/ID.rc at its end, whatever the end (rc, end time), for stall-check.sh. CMD gets WD_RUN=ID: a wd.sh
# inside it (bau's smoke parts) watches, but does not register again. WD_RUNS: default ~/claude-arbeit/laeufe. WD_FINAL=1: the
# round's last run (its end is reported at once; other ends only when the round starts no new run for 10 min).
set -u
stall=$1 max=$2 log=$3; shift 3; [ "${1:-}" = "--" ] && shift
[ "$max" -gt 7200 ] && { echo "wd: MAX_S $max capped at 7200" >>"$log"; max=7200; }
watch=${WD_WATCH:-} mark=${WD_MARK:-} keep=${WD_KEEP_OUTPUT:-}; final=${WD_FINAL:-0}; unset WD_WATCH WD_MARK WD_KEEP_OUTPUT WD_FINAL   # not for CMD
start=$(date +%s)
if [ -z "${WD_RUN:-}" ]; then
  runs=${WD_RUNS:-$HOME/claude-arbeit/laeufe}; id=$(date +%Y%m%d-%H%M%S -d @$start)-$$; mkdir -p "$runs"
  abslog=$(readlink -f "$log"); round=$(sed -n 's|.*/c099/\([^/]*\)/.*|\1|p' <<<"$abslog/"); [ -n "$round" ] || round=$(sed -n 's|.*/c099/\([^/]*\).*|\1|p' <<<"$PWD/")
  printf 'pid=%s\nstart=%s\nstall=%s\nmax=%s\nlog=%s\nround=%s\nfinal=%s\ncmd=%s\n' $$ $start "$stall" "$max" "$abslog" "${round:-?}" "$final" "$*" >"$runs/.$id.run" &&
    mv "$runs/.$id.run" "$runs/$id.run"
  trap 'r=$?; printf "rc=%s\nend=%s\n" $r "$(date +%s)" >"$runs/.$id.rc"; mv "$runs/.$id.rc" "$runs/$id.rc"' EXIT
  export WD_RUN=$id
fi
if [ "$keep" = 1 ]; then setsid bash -c 'exec "$@"' wd "$@" & else setsid bash -c 'exec "$@"' wd "$@" >>"$log" 2>&1 & fi
pid=$!
pg=$pid last=$start prevcpu=0 acc=0 lastsize=-1 lastnew=
# the run's processes; their CPU time in ticks (fields after the command name, which may contain spaces: pgrp 3, utime 12, stime 13,
# cutime 14, cstime 15: the CPU of children that ended and were waited for stays counted)
# (this script and its own helpers name WD_MARK too: a process below this script but not below CMD is not the run's)
mine() { local q=$1 f; while [ "$q" -gt 1 ]; do [ "$q" = $pid ] && return 0; [ "$q" = $$ ] && return 1
  f=$(cat /proc/$q/stat 2>/dev/null) || return 1; f=(${f##*) }); q=${f[1]}; done; return 0; }
procs() { local p; pgrep -g $pg; [ -n "$mark" ] || return 0
  for p in $(grep -lsaF -- "$mark" /proc/[0-9]*/cmdline /proc/[0-9]*/environ | cut -d/ -f3 | sort -un); do mine $p && echo $p; done; }
cpu() { local p s=0 f; for p in $(procs | sort -un); do f=$(cat /proc/$p/stat 2>/dev/null) || continue; f=(${f##*) })
  s=$(( s + ${f[11]:-0} + ${f[12]:-0} + ${f[13]:-0} + ${f[14]:-0} )); done; echo $s; }
newest() { [ -n "$watch" ] && find $watch -newermt "@$start" -printf '%T@\n' 2>/dev/null | sort -n | tail -1; }
# ends the run: TERM, KILL, then waits at most 10 s (a process in D state cannot be killed; wait would block for good)
finish() { local i; kill -TERM -$pg $runps 2>/dev/null; sleep 5; kill -KILL -$pg $runps 2>/dev/null
  for i in 1 2 3 4 5 6 7 8 9 10; do kill -0 $pid 2>/dev/null || break; sleep 1; done; kill -0 $pid 2>/dev/null || wait $pid 2>/dev/null; }
diag() {
  local p t; runps=$(procs | sort -un)
  { echo "== $1 at $(date '+%F %T') after $(( $(date +%s) - start )) s"
    timeout 10 ps -o pid,ppid,stat,etime,wchan:24,args -p "$(echo $runps | tr ' ' ,)"
    for p in $runps; do echo "-- $p $(timeout 10 tr '\0' ' ' </proc/$p/cmdline | cut -c1-200)"; timeout 10 head -12 /proc/$p/stack
      for t in /proc/$p/task/*; do echo "$(timeout 10 cat $t/comm) $(timeout 10 cat $t/wchan)"; done | sort | uniq -c; done
  } >"$log.hang" 2>&1
  for p in $runps; do case "$(cat /proc/$p/comm 2>/dev/null)" in java|dalvikvm*|app_process*|ahl.*|*.*) kill -QUIT $p 2>/dev/null;; esac; done; sleep 3
  for p in $runps; do [ "$(cat /proc/$p/comm 2>/dev/null)" = app_process64 ] && [ -x /proc/$p/root/system/bin/logcat ] &&
    timeout 10 nsenter -t $p -U -m --preserve-credentials /system/bin/logcat -d -b all >"$log.hang.logcat-$p" 2>&1; done
  finish
  echo "$1: no progress for ${stall}s or over ${max}s; diagnostics in $log.hang" | tee -a "$log"; exit 124
}
# killed itself (TERM, INT, HUP): the run ends too, and the register gets the end
trap 'runps=$(procs | sort -un); finish; exit 143' TERM INT HUP
while kill -0 $pid 2>/dev/null; do
  sleep 10; now=$(date +%s); size=$(stat -c %s "$log" 2>/dev/null || echo 0); c=$(cpu); n=$(newest)
  # CPU since the previous round; a process that ended takes its time with it (c drops): that is no progress, but no debt either
  [ "$c" -gt "$prevcpu" ] && acc=$(( acc + c - prevcpu )); prevcpu=$c
  if [ "$size" != "$lastsize" ] || [ "$n" != "$lastnew" ] || [ $acc -gt 50 ]; then last=$now lastsize=$size lastnew=$n acc=0; fi
  [ $(( now - start )) -gt $max ] && diag timeout
  [ $(( now - last )) -gt $stall ] && diag hang
done
wait $pid
