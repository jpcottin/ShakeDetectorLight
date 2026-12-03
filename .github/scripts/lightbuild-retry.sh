#!/usr/bin/env bash
# Runs `lightbuild "$@"` and retries it, up to three attempts in all, when it
# failed while downloading a dependency or plugin: the Gradle plugin portal and
# Maven repositories time out now and then on hosted runners, and a fresh
# attempt usually goes through. Any other failure (a compile error, a failing
# test, an unknown target) is returned at once, so a real problem is never
# retried away.
set -uo pipefail

DOWNLOAD_FAILURE='could not resolve plugin artifact|Could not GET|Could not HEAD|Read timed out|Connect timed out|connect timed out|Connection reset|Remote host terminated the handshake'
ATTEMPTS=3

log="$(mktemp)"
trap 'rm -f "$log"' EXIT

for attempt in $(seq 1 "$ATTEMPTS"); do
  lightbuild "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  [ "$status" -eq 0 ] && exit 0
  if [ "$attempt" -lt "$ATTEMPTS" ] && grep -qE "$DOWNLOAD_FAILURE" "$log"; then
    echo "::warning::lightbuild $* failed downloading a dependency (attempt $attempt of $ATTEMPTS); retrying in 30s"
    sleep 30
    continue
  fi
  exit "$status"
done
