#!/usr/bin/env bash
# Succeeds when every push to develop since the last release passed its checks, the one at $BASE
# included. All of them, because each run checks only what its own push changed. Waits for runs
# still going; any doubt (a failed or cancelled run, no answer from GitHub) is a failure.
set -euo pipefail

# From the released commit's time: the release's own time is its tag's, minutes after the merge.
tag=$(gh api "repos/$GITHUB_REPOSITORY/releases/latest" --jq .tag_name)
since=$(gh api "repos/$GITHUB_REPOSITORY/commits/$tag" --jq .commit.committer.date)
[[ -n "$since" ]]
for ((try = 0; try < ${TRIES:-60}; try++)); do
  if ((try)); then sleep "${WAIT:-20}"; fi
  state=$(gh api -X GET "repos/$GITHUB_REPOSITORY/actions/workflows/checks.yml/runs" \
    -f branch=develop -f event=push -f "created=>=$since" -f per_page=100 | jq -r --arg base "$BASE" '
      if .total_count > 100 or all(.workflow_runs[]; .head_sha != $base) then "unknown"
      elif any(.workflow_runs[]; .status == "completed" and .conclusion != "success") then "failed"
      elif any(.workflow_runs[]; .status != "completed") then "running"
      else "passed" end')
  echo "develop's checks since the last release: $state" >&2
  case "$state" in passed) exit 0 ;; running) ;; *) exit 1 ;; esac
done
exit 1
