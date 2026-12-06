#!/usr/bin/env bash
# Tells the relay that the app of version $1 is published, so it tells the phones on older
# apps right away (server/app/services/app_release.py). The call is signed with the release
# workflow's Ed25519 key, CI_RELEASE_KEY (PEM); the relay holds the public half.
# Env: RELAY_URL, CI_RELEASE_KEY; OPENSSL overrides the openssl binary (it needs 3.x);
# NOTIFY_TRIES and NOTIFY_WAIT_S (default 40 tries 15 s apart: 10 minutes).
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
tries="${NOTIFY_TRIES:-40}"
wait_s="${NOTIFY_WAIT_S:-15}"
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
printf '%s\n' "$CI_RELEASE_KEY" > "$dir/key.pem"
for try in $(seq 1 "$tries"); do
  ts=$(python3 -c 'import time; print(int(time.time() * 1000))')
  printf 'sotto-app-release:%s:%s' "$version" "$ts" > "$dir/payload"
  sig=$("${OPENSSL:-openssl}" pkeyutl -sign -inkey "$dir/key.pem" -rawin -in "$dir/payload" | base64 | tr -d '\n')
  status=$(curl -sS -m 20 -o "$dir/answer" -w '%{http_code}' -X POST -H 'Content-Type: application/json' \
    -d "{\"version\":\"$version\",\"ts\":$ts,\"signature\":\"$sig\"}" \
    "${RELAY_URL%/}/v1/app-release" 2>/dev/null) || status=000
  case "$status" in
    2??)
      echo "The relay has it (try $try): $(cat "$dir/answer")"
      exit 0 ;;
    401)
      # Not the key the relay knows: trying again won't change that.
      echo "The relay refused the call: $(cat "$dir/answer")" >&2
      exit 1 ;;
  esac
  # 000 (no answer), 5xx (restarting), 409 (its deploy of this version isn't done yet).
  echo "Try $try of $tries: the relay answered $status; again in $wait_s s."
  [ "$try" -lt "$tries" ] && sleep "$wait_s"
done
echo "The relay never took the call." >&2
exit 1
