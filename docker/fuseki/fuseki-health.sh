#!/bin/sh
cr=$(printf '\r')
while IFS= read -r line; do
  case "$line" in "" | "$cr") break ;; esac
done

state=$(cat /tmp/fuseki-state 2>/dev/null || echo starting)
case "$state" in
  running)
    if curl -fsS -m 4 -o /dev/null "http://127.0.0.1:3030/\$/datasets/${FUSEKI_DATASET:-ismd-tool-dataset}"; then
      status="200 OK"
    else
      status="503 Service Unavailable"
    fi
    ;;
  waiting-lock) status="200 OK" ;;
  *) status="503 Service Unavailable" ;;
esac

body="$state"
printf 'HTTP/1.0 %s\r\nContent-Type: text/plain\r\nContent-Length: %d\r\nConnection: close\r\n\r\n%s\n' \
  "$status" $((${#body} + 1)) "$body"
