#!/usr/bin/env bash
# Tells the relay that the app of version $1 is published, so it tells the phones on older
# apps right away (server/app/services/app_release.py). The call is signed with the release
# workflow's Ed25519 key, CI_RELEASE_KEY (PEM); the relay holds the public half.
# Env: RELAY_URL, CI_RELEASE_KEY; OPENSSL overrides the openssl binary (it needs 3.x);
# NOTIFY_FOR_S (default 600: how long to keep trying) and NOTIFY_WAIT_S (15: between tries).
#
# The merge that goes with a release deploys the relay while the tag builds the APK, and the
# two can finish together: the relay may be restarting (no answer, 502) or still on the older
# version (409) when the APK is out. On 2026-12-06 one 502 left every phone untold. So this
# tries again until the relay answers, signing each try afresh (a call is good for 10 minutes).
set -euo pipefail
version="$1"
if [ -z "${RELAY_URL:-}" ] || [ -z "${CI_RELEASE_KEY:-}" ]; then
  echo "RELAY_URL or CI_RELEASE_KEY not set: the relay will notice the release by itself."
  exit 0
fi
deadline=$(( $(date +%s) + ${NOTIFY_FOR_S:-600} ))
wait_s="${NOTIFY_WAIT_S:-15}"
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
printf '%s\n' "$CI_RELEASE_KEY" > "$dir/key.pem"
try=0
while :; do
  try=$((try + 1))
  ts=$(python3 -c 'import time; print(int(time.time() * 1000))')
  printf 'sotto-app-release:%s:%s' "$version" "$ts" > "$dir/payload"
  sig=$("${OPENSSL:-openssl}" pkeyutl -sign -inkey "$dir/key.pem" -rawin -in "$dir/payload" | base64 | tr -d '\n')
  rm -f "$dir/answer"
  # curl's own messages stay out of the log: they name the relay's host, which RELAY_URL keeps
  # out of public logs. Its exit code says what went wrong (6 no DNS, 7 refused, 28 timeout, 35/60 TLS).
  curl_exit=0
  status=$(curl -s -m 20 -o "$dir/answer" -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
    -d "{\"version\":\"$version\",\"ts\":$ts,\"signature\":\"$sig\"}" \
    "${RELAY_URL%/}/v1/app-release") || curl_exit=$?
  # Only the relay's own JSON "detail" goes in the log: a proxy's error page or a redirect
  # could name the host.
  detail=$(python3 -c 'import json, sys; d = json.load(open(sys.argv[1])); print(d.get("detail", "") if isinstance(d, dict) else "")' "$dir/answer" 2>/dev/null || true)
  case "$status" in
    2??)
      echo "The relay has it (try $try)."
      exit 0 ;;
    409)
      # "This relay runs X": waiting helps only while X is older (its deploy is on the way).
      runs=${detail##* }
      if [ -n "$runs" ] && [ "$(printf '%s\n%s\n' "$runs" "$version" | sort -V | tail -1)" = "$runs" ]; then
        echo "The relay runs $runs, not older than $version: it has its own release to tell."
        exit 0
      fi ;;
    000|5??|429) ;;
    *)
      # A refused signature (401), a wrong address (404), a rejected call: trying again won't help.
      echo "The relay refused the call ($status)${detail:+: $detail}" >&2
      exit 1 ;;
  esac
  if [ "$status" = 000 ]; then what="no answer (curl exit $curl_exit)"; else what="$status"; fi
  if [ $(( $(date +%s) + wait_s )) -ge "$deadline" ]; then
    echo "The relay never took the call (last: $what after $try tries)." >&2
    exit 1
  fi
  echo "Try $try: $what; again in $wait_s s."
  sleep "$wait_s"
done
