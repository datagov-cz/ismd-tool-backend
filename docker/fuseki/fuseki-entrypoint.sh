#!/bin/sh
# Writes run/shiro.ini from env, then execs fuseki-supervise.sh, which starts Fuseki (no --conf)
# and hands the TDB2 lock over between revisions.
#
#   FUSEKI_USERNAME + FUSEKI_PASSWORD set            -> login enforced on everything but /$/ping
#   neither set, FUSEKI_AUTH_REQUIRED not "true"     -> Fuseki's own default shiro.ini (open; local compose)
#   anything else                                    -> refuse to start
#
# Deployed environments set FUSEKI_AUTH_REQUIRED=true, so a missing Key Vault value fails closed
# instead of starting an open Fuseki. Never add `set -x` here: it would print the password.
set -eu

username="${FUSEKI_USERNAME:-}"
password="${FUSEKI_PASSWORD:-}"
required="${FUSEKI_AUTH_REQUIRED:-false}"
shiro_file="${FUSEKI_BASE:-/opt/fuseki/run}/shiro.ini"

if [ -z "$username" ] && [ -z "$password" ]; then
  if [ "$required" = "true" ]; then
    echo "fuseki-entrypoint: FUSEKI_AUTH_REQUIRED=true but no credentials are set; refusing to start" >&2
    exit 1
  fi
  echo "fuseki-entrypoint: no credentials set; Fuseki stays open" >&2
  exec /opt/fuseki/fuseki-supervise.sh "$@"
fi

if [ -z "$username" ] || [ -z "$password" ]; then
  echo "fuseki-entrypoint: FUSEKI_USERNAME and FUSEKI_PASSWORD must be set together; refusing to start" >&2
  exit 1
fi

# shiro.ini has no quoting; anything beyond these characters could change what the file means.
case "$username$password" in
  *[!A-Za-z0-9_-]*)
    echo "fuseki-entrypoint: credentials may only contain A-Z a-z 0-9 _ -; refusing to start" >&2
    exit 1
    ;;
esac

# /$/ping stays anonymous for the Container Apps probes. The rest of /$/ (stats, datasets admin)
# is localhost-only, as in Fuseki's default: from other containers it answers 403 even with
# credentials (checked from the dev backend 2026-11-12).
umask 077
cat > "$shiro_file" <<EOF
[main]
ssl.enabled = false
plainMatcher=org.apache.shiro.authc.credential.SimpleCredentialsMatcher
iniRealm.credentialsMatcher = \$plainMatcher
localhostFilter=org.apache.jena.fuseki.authz.LocalhostFilter

[users]
$username=$password

[roles]

[urls]
/\$/ping = anon
/\$/** = localhostFilter
/**=authcBasic,user[$username]
EOF

unset FUSEKI_PASSWORD
password=
echo "fuseki-entrypoint: login enforced for user $username" >&2
exec /opt/fuseki/fuseki-supervise.sh "$@"
