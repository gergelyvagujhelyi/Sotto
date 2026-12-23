#!/usr/bin/env bash
# Succeeds when the release tag $TAG describes the checked-out commit: it is v<versionName>, it
# doesn't already name another commit, and the changelog has a section for it.
set -euo pipefail
fail() { echo "::error::$1"; exit 1; }

version=$(sed -nE 's/^ *versionName = "([^"]+)"$/\1/p' app/build.gradle.kts)
[[ -n "$version" ]] || fail "No versionName found in app/build.gradle.kts"
[[ "$TAG" == "v$version" ]] || fail "The tag '$TAG' isn't this commit's version: expected 'v$version'"

# An annotated tag has its commit on a second line, ending in ^{}.
commit=$(git ls-remote origin "refs/tags/$TAG" "refs/tags/$TAG^{}" | tail -1 | cut -f1)
head=$(git rev-parse HEAD)
[[ -z "$commit" || "$commit" == "$head" ]] ||
  fail "$TAG already names $commit, but this run would build $head (by hand: start it from the tag)"

[[ -n "$(python3 .github/scripts/changelog_section.py "$version" CHANGELOG.md)" ]] ||
  fail "CHANGELOG.md has no section for $version"
echo "Releasing $TAG at $head"
