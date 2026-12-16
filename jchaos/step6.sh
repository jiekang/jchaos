#!/usr/bin/env bash
# step6.sh - WP8.1 step 5 evidence (part A, read only) and step 6 pause/resume test (part B).
# Run in the jchaos shell. Part B pauses dispatching for about 2 minutes, then resumes.
umask 077
set -u

# a script does not see the shell alias (runbook 1), so jchaosctl is a function here
: "${JCHAOS_HOME:?JCHAOS_HOME is not set, run this script from the jchaos shell}"
jchaosctl() { java -Duser.timezone=UTC -jar "$JCHAOS_HOME/app/quarkus-run.jar" "$@"; }

LOG=/tmp/jc-step6.$(date -u +%Y%m%dT%H%M%SZ).log
exec > >(tee -a "$LOG") 2>&1
echo "log: $LOG"

J=01M9X925VEM8ENZJ1B9P0HFX70   # the job whose container was running at the kill
snap() { local d; d=$(mktemp -d /tmp/jc-snap.XXXXXX); cp "$JCHAOS_HOME"/state.db "$JCHAOS_HOME"/state.db-wal "$JCHAOS_HOME"/state.db-shm "$d"/ 2>/dev/null; echo "$d"; }
q() { sqlite3 -header -separator '|' "$1/state.db" "$2"; }
jlog() { journalctl --user -u jchaosd -o cat --since "$1" | grep '^{' | sed -E 's/.*"timestamp":"([^"]*)".*"level":"([A-Z]+)","message":"([^"]{0,170}).*/\1 \2 \3/'; }

echo "=== A. step 5 evidence"
S=$(snap)
q "$S" "select id,ts,type,bug_id,job_id,substr(detail_json,1,300) detail from events where ts>='2026-12-15T16:37:40Z' and (type in ('daemon_started','daemon_stopped','recovery_pass','job_failed','job_lost','job_requeued','alert_raised','scan_completed') or job_id='$J') order by id;"
q "$S" "select job_id,bug_id,kind,state,attempt from jobs where job_id='$J'; select bug_id,kind,count(*) n from jobs group by bug_id,kind having n>1;"
echo "-- journal since the kill (recovery, reattach, lock):"
jlog "2026-12-15 11:37:50" | grep -iE 'recover|reattach|harvest|requeue|lock|orphan|lease' | head -15
echo "-- containers:"; podman ps -a --format '{{.Names}} {{.Status}}'
echo "-- job states now:"; q "$S" "select state,count(*) n from jobs group by state;"

echo; echo "=== B. step 6 pause / resume"
report() {
  local d; d=$(snap); echo "-- $1 at $(date -u +%T)Z"
  q "$d" "select state,count(*) n from jobs group by state;"
  q "$d" "select count(*) job_started_after_pause_event from events where type='job_started' and id>(select coalesce(max(id),0) from events where type='paused');"
  q "$d" "select key,value from sync_state where key in ('dispatch_paused','control_label_paused');"
  jchaosctl status 2>&1 | grep -E 'dispatch'
}
GH="date -u +%T; gh issue view 1 -R jiekang/jchaos --json labels --jq '[.labels[].name]'"

report "before pause"
T0=$(date -u +%FT%TZ); echo "T0=$T0"
jchaosctl pause 2>&1 | grep -vE '^\{'
sleep 5;  report "pause + 5 s"
sleep 55; report "pause + 60 s"
echo ">>> NOW, in the jkang shell:  $GH   (expect jchaos-paused)"
sleep 55; report "pause + 115 s (no new job may have started since the pause)"
echo ">>> NOW, in the jkang shell:  $GH   (expect jchaos-paused)"
jchaosctl resume 2>&1 | grep -vE '^\{'
sleep 10; report "resume + 10 s"
sleep 70; report "resume + 80 s"
echo ">>> NOW, in the jkang shell:  $GH   (expect no jchaos-paused)"

echo "-- events since T0:"
S=$(snap)
q "$S" "select id,ts,type,job_id,substr(detail_json,1,120) detail from events where ts>='$T0' and type in ('paused','resumed','command_applied','job_started','job_succeeded','alert_raised') order by id;"
echo "-- journal:"; jlog "-5min" | grep -iE 'pause|resum|command|control' | tail -10
echo "done $(date -u +%FT%TZ)"
