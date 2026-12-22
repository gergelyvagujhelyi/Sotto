#!/usr/bin/env bash
# Succeeds when every push to develop from the last release to $BASE passed its checks. All of
# them, because each run checks only what its own push changed. Waits for runs still going; any
# doubt (a failed, cancelled or missing run, no answer from GitHub) is a failure.
set -euo pipefail
repo=repos/$GITHUB_REPOSITORY

# develop's own commits, one per merged pull request: from $BASE back along the first parents
# to the released commit, that one included. Empty if they don't lead there.
tag=$(gh api "$repo/releases/latest" --jq .tag_name)
commits=$(gh api "$repo/compare/$tag...$BASE" | jq -c --arg base "$BASE" '
  .base_commit.sha as $released
  | (.commits | map({(.sha): .parents[0].sha}) | add // {}) as $parent
  | [$base | recurse($parent[.] // empty)]
  | if last == $released then . else [] end')

for ((try = 0; try < ${TRIES:-60}; try++)); do
  if ((try)); then sleep "${WAIT:-20}"; fi
  state=$(gh api -X GET "$repo/actions/workflows/checks.yml/runs" \
    -f branch=develop -f event=push -f per_page=100 | jq -r --argjson commits "$commits" '
      [.workflow_runs[] | select(.head_sha | IN($commits[]))] as $runs
      | if $commits == [] or ($commits - ($runs | map(.head_sha))) != [] then "unknown"
        elif any($runs[]; .status == "completed" and .conclusion != "success") then "failed"
        elif any($runs[]; .status != "completed") then "running"
        else "passed" end')
  echo "develop's checks since the last release: $state" >&2
  case "$state" in passed) exit 0 ;; running) ;; *) exit 1 ;; esac
done
exit 1
