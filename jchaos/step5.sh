#!/usr/bin/env bash
# step5.sh - WP8.1 step 5: kill -9 jchaosd while a triage container runs, then verify recovery.
# Run in the jchaos shell. Keep the shell open (tmux/screen) and do not suspend the host.
# Needs a new upstream commit: it calls "jchaosctl scan-now" every 5 minutes until a triage container appears.
umask 077
set -u

# a script does not see the shell alias (runbook 1), so jchaosctl is a function here
: "${JCHAOS_HOME:?JCHAOS_HOME is not set, run this script from the jchaos shell}"
jchaosctl() { java -Duser.timezone=UTC -jar "$JCHAOS_HOME/app/quarkus-run.jar" "$@"; }

MAX_WAIT=10800                         # give up after 3 h, nothing is killed
LOG=/tmp/jc-step5.$(date -u +%Y%m%dT%H%M%SZ).log
exec > >(tee -a "$LOG") 2>&1
echo "log: $LOG"

OLD_PID=$(systemctl --user show jchaosd -p MainPID --value)
echo "before: pid=$OLD_PID $(date -u +%FT%TZ)"
systemctl --user show jchaosd -p ActiveState -p NRestarts

ts() { date -u +%FT%TZ; }

# daemon-side view of the scan-now requests: pending/rejected command files and the matching journal lines
scan_status() {
  echo "  commands/ pending:  $(find "$JCHAOS_HOME"/commands -maxdepth 1 -name '*.json' 2>/dev/null | wc -l)"
  echo "  commands/ rejected: $(find "$JCHAOS_HOME"/commands/rejected -maxdepth 1 -name '*.json' 2>/dev/null | wc -l)"
  echo "  daemon: $(systemctl --user show jchaosd -p ActiveState --value)/$(systemctl --user show jchaosd -p SubState --value) pid=$(systemctl --user show jchaosd -p MainPID --value)"
  journalctl --user -u jchaosd --since "$1" --no-pager 2>&1 \
    | grep -E 'commands:|upstream|Upstream|scan|Scan|rejected|ERROR|WARN' | cut -c1-300 | sed 's/^/  journal: /'
}

# scan loop: asks for a scan every 5 minutes (about 12 upstream commits per day), and logs what happened
(
  n=0
  while true; do
    n=$((n + 1))
    since=$(date '+%F %T')
    echo "[$(ts)] scan-now #$n: running jchaosctl scan-now"
    jchaosctl scan-now 2>&1 | sed 's/^/  jchaosctl: /'
    echo "[$(ts)] scan-now #$n: exit=${PIPESTATUS[0]}"
    sleep 20   # a dispatcher tick applies the command file
    scan_status "$since"
    sleep 280
  done
) &
SCAN_LOOP=$!
trap 'kill "$SCAN_LOOP" 2>/dev/null' EXIT

# wait for a triage container (container name is jchaos-<job ULID>, a ULID starts with 0), report every minute
DEADLINE=$((SECONDS + MAX_WAIT))
LAST_REPORT=$SECONDS
until podman ps --format '{{.Names}}' | grep -q '^jchaos-0'; do
  if [ "$SECONDS" -ge "$DEADLINE" ]; then
    echo "[$(ts)] no triage container within $((MAX_WAIT / 3600)) h, nothing killed"
    exit 1
  fi
  if [ $((SECONDS - LAST_REPORT)) -ge 60 ]; then
    LAST_REPORT=$SECONDS
    echo "[$(ts)] waiting for a triage container ($((SECONDS))s elapsed, containers: $(podman ps --format '{{.Names}}' | tr '\n' ' '))"
  fi
  sleep 1
done
echo "[$(ts)] triage container found"

RUNNING=$(podman ps --format '{{.Names}}' | grep '^jchaos-0' | tr '\n' ' ')
kill -9 "$OLD_PID"
KILLED_AT=$(date -u +%FT%TZ)
kill "$SCAN_LOOP" 2>/dev/null
echo "killed pid=$OLD_PID at $KILLED_AT, running containers at kill time: $RUNNING"
podman ps --format '{{.Names}} {{.Status}}'

# wait for systemd to restart the daemon (Restart=on-failure, RestartUSec=10s)
for i in $(seq 1 60); do
  NEW_PID=$(systemctl --user show jchaosd -p MainPID --value)
  STATE=$(systemctl --user show jchaosd -p ActiveState --value)
  [ "$STATE" = active ] && [ "$NEW_PID" != "0" ] && [ "$NEW_PID" != "$OLD_PID" ] && break
  sleep 2
done
echo "after: old_pid=$OLD_PID new_pid=$NEW_PID state=$STATE $(date -u +%FT%TZ)"
systemctl --user show jchaosd -p ActiveState -p SubState -p NRestarts -p MainPID -p ExecMainStatus -p Result

echo "--- journal (systemd lines)"
journalctl --user -u jchaosd --since "$KILLED_AT" --no-pager \
  | grep -E 'Main process exited|Failed with result|Scheduled restart|Started jchaosd|Stopped jchaosd' | cut -c1-200

# give the recovery pass and the dispatcher time to pick the job up again, and let the job finish
sleep 180

echo "--- containers"
podman ps -a --format '{{.Names}} {{.Status}}'

echo "--- state.db (copy)"
S=$(mktemp -d /tmp/jc-snap.XXXXXX)
cp "$JCHAOS_HOME"/state.db "$JCHAOS_HOME"/state.db-wal "$JCHAOS_HOME"/state.db-shm "$S"/ 2>/dev/null
sqlite3 -header -separator '|' "$S/state.db" \
  "select id,ts,type,bug_id,job_id,substr(detail_json,1,170) detail from events
   where type not in ('intent','intent_done','label_reverted') and id > (select max(id)-45 from events) order by id;"
sqlite3 -header -separator '|' "$S/state.db" \
  "select job_id,bug_id,kind,state,attempt from jobs where upper(state)<>'SUCCEEDED' or attempt>1;
   select bug_id,kind,count(*) n from jobs group by bug_id,kind having n>1;"

echo "--- lock and status"
ls -l "$JCHAOS_HOME"/jchaosd.lock 2>&1
jchaosctl status 2>&1 | grep -vE '^\{'
echo "snapshot: $S (delete it afterwards)"
echo "done $(date -u +%FT%TZ)"