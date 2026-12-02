#!/bin/sh
# Runs fuseki-server under a supervisor that hands the TDB2 lock over between revisions.
# Started by fuseki-entrypoint.sh via exec, after it has written shiro.ini and dropped
# FUSEKI_PASSWORD, so the password is in neither this process's environment nor Fuseki's.
#
# TDB2 (and the Lucene index) take an on-disk lock. During a rollout the old revision holds it, and
# Container Apps keeps the old revision until the new one is ready. Without help that deadlocks:
# the new Fuseki exits on the lock and never becomes ready.
#
# So this script stays as PID 1 and:
#   - serves the probes on FUSEKI_HEALTH_PORT (fuseki-health.sh): 200 while waiting or loading,
#     then Fuseki's own /$/ping. Container Apps sees "ready", stops the old revision, lock frees.
#   - retries Fuseki while the lock is held, up to FUSEKI_LOCK_WAIT_SECONDS, then exits 1. Any exit
#     before Fuseki answers /$/ping is retried within that same budget: a held Lucene lock makes
#     Fuseki exit 1 with only "openIndexWriter" in the log, not a recognisable lock message.
#   - kills and retries a Fuseki that logs a Lucene lock failure but keeps running (seen when the
#     index is opened twice in one JVM): text search would otherwise be silently broken.
#   - exits 1 if Fuseki hasn't answered /$/ping within FUSEKI_START_WAIT_SECONDS.
#   - forwards SIGTERM to Fuseki and waits, so the lock is released on shutdown.
# It never removes or overrides a lock: two processes opening the dataset would corrupt it.
# Every state change logs "fuseki-entrypoint: state=<state>" for alerting.

set -eu

state_file=/tmp/fuseki-state
marker_dir=/tmp/fuseki-markers
fifo=/tmp/fuseki-output
lock_wait="${FUSEKI_LOCK_WAIT_SECONDS:-600}"
start_wait="${FUSEKI_START_WAIT_SECONDS:-1800}"
retry_delay="${FUSEKI_LOCK_RETRY_SECONDS:-10}"
health_port="${FUSEKI_HEALTH_PORT:-3031}"

set_state() {
  echo "$1" > "$state_file"
  echo "fuseki-entrypoint: state=$1${2:+ ($2)}" >&2
}

fuseki_up() {
  curl -fsS -m 4 -o /dev/null 'http://127.0.0.1:3030/$/ping' 2>/dev/null
}

supervise() {
  set_state starting
  nc -lk -p "$health_port" -e /opt/fuseki/fuseki-health.sh &

  stopping=0
  fuseki_pid=""
  trap 'stopping=1; echo "fuseki-entrypoint: stop requested" >&2; [ -n "$fuseki_pid" ] && kill -TERM "$fuseki_pid" 2>/dev/null; :' TERM INT

  first_lock_fail=""
  while [ "$stopping" -eq 0 ]; do
    rm -rf "$marker_dir" "$fifo"
    mkdir -p "$marker_dir"
    mkfifo "$fifo"

    # Pass Fuseki's output through unchanged, noting the lock failures we act on.
    (
      trap '' TERM INT
      while IFS= read -r line || [ -n "$line" ]; do
        printf '%s\n' "$line"
        case "$line" in
          *"Failed to get a lock"*) : > "$marker_dir/tdb" ;;
          *LockObtainFailedException* | *openIndexWriter*) : > "$marker_dir/lucene" ;;
        esac
      done < "$fifo"
    ) &
    reader_pid=$!

    /opt/fuseki/fuseki-server "$@" > "$fifo" 2>&1 &
    fuseki_pid=$!
    attempt_start=$(date +%s)
    outcome=""

    while kill -0 "$fuseki_pid" 2>/dev/null; do
      state=$(cat "$state_file")
      if [ -e "$marker_dir/lucene" ] && [ "$state" != running ]; then
        outcome=lucene
        kill -TERM "$fuseki_pid" 2>/dev/null || :
        break
      fi
      if [ "$state" != running ] && fuseki_up; then
        set_state running
        first_lock_fail=""
      elif [ "$state" != running ] && [ $(( $(date +%s) - attempt_start )) -ge "$start_wait" ]; then
        outcome=start-timeout
        kill -TERM "$fuseki_pid" 2>/dev/null || :
        break
      fi
      sleep 2
    done

    rc=0
    while :; do
      wait "$fuseki_pid" && rc=0 || rc=$?
      kill -0 "$fuseki_pid" 2>/dev/null || break
    done
    fuseki_pid=""
    wait "$reader_pid" 2>/dev/null || :

    if [ "$stopping" -eq 1 ]; then
      set_state stopped "fuseki exit $rc"
      exit 0
    fi
    if [ "$(cat "$state_file")" = running ]; then
      set_state failed "fuseki exited with $rc after running"
      exit 1
    fi
    if [ "$outcome" = start-timeout ]; then
      set_state failed "no /\$/ping answer within ${start_wait}s"
      exit 1
    fi
    if [ -e "$marker_dir/tdb" ]; then
      reason="tdb lock held"
    elif [ -e "$marker_dir/lucene" ]; then
      reason="lucene lock held"
    else
      reason="fuseki exited with $rc before ready"
    fi
    now=$(date +%s)
    first_lock_fail="${first_lock_fail:-$now}"
    if [ $(( now - first_lock_fail )) -ge "$lock_wait" ]; then
      set_state failed "not ready within ${lock_wait}s, last: $reason"
      exit 1
    fi
    set_state waiting-lock "$reason, retrying in ${retry_delay}s"
    sleep "$retry_delay"
  done
  set_state stopped
  exit 0
}

supervise "$@"
