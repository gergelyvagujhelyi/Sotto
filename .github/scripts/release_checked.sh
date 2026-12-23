#!/usr/bin/env bash
# Succeeds when the code of develop's commit $BASE passed its checks. A run checks only what its
# own push changed, so either $BASE's run checked both the app and the relay, or every push since
# the last release has to have passed (develop_checked.sh). Waits for a run still going.
# With --started it only looks that the run is there and hasn't failed, without waiting for it.
set -euo pipefail
repo=repos/$GITHUB_REPOSITORY

# A request GitHub fails to answer is made again, also those of develop_checked.sh.
gh() {
  local answer n
  for n in 1 2 3 4 5; do
    if answer=$(command gh "$@"); then printf '%s\n' "$answer"; return 0; fi
    sleep "${WAIT:-20}"
  done
  return 1
}
export -f gh

for ((try = 0; try < ${TRIES:-60}; try++)); do
  if ((try)); then sleep "${WAIT:-20}"; fi
  run=$(gh api -X GET "$repo/actions/workflows/checks.yml/runs" \
    -f branch=develop -f event=push -f head_sha="$BASE" |
    jq -r '.workflow_runs[0] | if . == null then "" else "\(.id) \(.status) \(.conclusion)" end')
  read -r id status conclusion <<< "$run" || true
  if [[ -z "$id" ]]; then
    # A tag pushed right after the merge can be here before the merge's run.
    if ((try < 3)); then continue; fi
    echo "::error::develop has no checks for $BASE: release a commit that was merged there"; exit 1
  fi
  if [[ ${1:-} == --started && ( "$status" != completed || "$conclusion" == success ) ]]; then exit 0; fi
  if [[ "$status" != completed ]]; then echo "Checks of $BASE: $status"; continue; fi
  if [[ "$conclusion" != success ]]; then
    echo "::error::The checks of $BASE ended with: $conclusion"; exit 1
  fi
  passed=$(gh api "$repo/actions/runs/$id/jobs" |
    jq '[.jobs[] | select((.name == "app" or .name == "relay") and .conclusion == "success")] | length')
  if [[ "$passed" == 2 ]]; then echo "$BASE passed the full checks"; exit 0; fi
  if bash "$(dirname "$0")/develop_checked.sh"; then exit 0; fi
  echo "::error::Not every push to develop since the last release passed its checks"; exit 1
done
echo "::error::The checks of $BASE are still running"; exit 1
