#!/bin/sh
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
  curl -fsS -m 4 -o /dev/null "http://127.0.0.1:3030/\$/datasets/${FUSEKI_DATASET:-ismd-tool-dataset}" 2>/dev/null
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
      if [ "$state" != running ] && { [ -e "$marker_dir/tdb" ] || [ -e "$marker_dir/lucene" ]; }; then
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
      set_state failed "dataset not ready within ${start_wait}s"
      exit 1
    fi
    if [ -e "$marker_dir/tdb" ]; then
      reason="tdb lock held"
    elif [ -e "$marker_dir/lucene" ]; then
      reason="lucene lock held"
    else
      set_state failed "fuseki exited with $rc before ready"
      exit 1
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
