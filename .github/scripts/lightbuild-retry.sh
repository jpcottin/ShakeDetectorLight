#!/usr/bin/env bash
# Runs `lightbuild "$@"` and retries it when it failed while downloading a
# dependency or plugin: the Gradle plugin portal and Maven repositories time
# out, rate-limit (429) or briefly answer "not found" for an artifact they do
# host, and a later attempt usually goes through. The waits grow (30, 90 and
# 180 s, four attempts in all) because an outage of the plugin portal has been
# seen to last over ten minutes. Any other failure (a compile error, a failing
# test, an unknown target) is returned at once, so a real problem is never
# retried away; a dependency that is truly missing still fails, only later.
set -uo pipefail

# "Could not find group:artifact:version" is the not-found answer for a pinned
# coordinate; resolved.deps pins every one, so it is a repository glitch.
DOWNLOAD_FAILURE='could not resolve plugin artifact|Could not GET|Could not HEAD|Could not download|Could not find [A-Za-z0-9_.-]+:[A-Za-z0-9_.-]+:[0-9]|Received status code 429|Too Many Requests|Read timed out|Connect timed out|connect timed out|Connection reset|Remote host terminated the handshake'
WAITS=(30 90 180)

log="$(mktemp)"
trap 'rm -f "$log"' EXIT

attempt=1
while :; do
  lightbuild "$@" 2>&1 | tee "$log"
  status=${PIPESTATUS[0]}
  [ "$status" -eq 0 ] && exit 0
  if [ "$attempt" -le "${#WAITS[@]}" ] && grep -qE "$DOWNLOAD_FAILURE" "$log"; then
    wait_s=${WAITS[$((attempt - 1))]}
    echo "::warning::lightbuild $* failed downloading a dependency (attempt $attempt of $(( ${#WAITS[@]} + 1 ))); retrying in ${wait_s}s"
    sleep "$wait_s"
    attempt=$((attempt + 1))
    continue
  fi
  exit "$status"
done
