#!/bin/sh
# Health endpoint for the Container Apps probes, served on FUSEKI_HEALTH_PORT by
# fuseki-entrypoint.sh (busybox `nc -lk -e`: stdin/stdout are the connection).
#
# While Fuseki waits for the TDB2 lock or is still loading, this answers 200 so Container Apps
# counts the new revision as ready and stops the old one, which releases the lock. Once Fuseki
# is running, it passes Fuseki's own /$/ping through, so liveness still means something.

cr=$(printf '\r')
# Drain the request headers; the probe only needs a status line back.
while IFS= read -r line; do
  case "$line" in "" | "$cr") break ;; esac
done

state=$(cat /tmp/fuseki-state 2>/dev/null || echo starting)
case "$state" in
  running)
    if curl -fsS -m 4 -o /dev/null 'http://127.0.0.1:3030/$/ping'; then
      status="200 OK"
    else
      status="503 Service Unavailable"
    fi
    ;;
  starting | waiting-lock) status="200 OK" ;;
  *) status="503 Service Unavailable" ;;
esac

body="$state"
printf 'HTTP/1.0 %s\r\nContent-Type: text/plain\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s\n' \
  "$status" $((${#body} + 1)) "$body"
