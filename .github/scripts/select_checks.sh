#!/usr/bin/env bash
# Compare the PR merge commit with its base, or the develop push with its previous tip.
set -euo pipefail

app=false release=false relay=false nginx=false turn=false native=false version_only=false

# A file with the release's version numbers blanked out, as it is in commit $1.
# A versionCode that wouldn't build (a leading zero, too long) stays, so the app is checked.
without_version() {
  git show "$1:$2" | sed -E \
    -e 's/^( *versionCode = )[1-9][0-9]{0,8}$/\1X/' \
    -e 's/^( *versionName = )"[0-9.]+"$/\1X/' \
    -e 's/^(RELAY_VERSION = )"[0-9.]+"$/\1X/'
}

# True when only the version numbers changed: the code itself was checked when it reached develop.
only_version_changed() {
  local before after
  case "$1" in app/build.gradle.kts|server/app/config.py) ;; *) return 1 ;; esac
  before=$(without_version "$BASE" "$1" 2>/dev/null) || return 1
  after=$(without_version HEAD "$1" 2>/dev/null) || return 1
  [[ "$before" == "$after" ]]
}

# What server/tests/test_version.py checks, for when the relay's tests are skipped.
versions_match() {
  local app_version relay_version
  app_version=$(git show HEAD:app/build.gradle.kts | sed -nE 's/^ *versionName = "([^"]+)"$/\1/p')
  relay_version=$(git show HEAD:server/app/config.py | sed -nE 's/^RELAY_VERSION = "([^"]+)"$/\1/p')
  [[ -n "$app_version" && "$app_version" == "$relay_version" ]]
}

# A multi-commit push can put the old tip outside the shallow checkout. Run everything
# then, rather than looking only at the last commit. Treat renames as removal + addition.
paths=$(mktemp)
trap 'rm -f "$paths"' EXIT
if git rev-parse --verify --quiet "$BASE^{commit}" >/dev/null; then
  git diff --no-renames --name-only -z "$BASE" HEAD > "$paths"
  while IFS= read -r -d '' path; do
    if only_version_changed "$path"; then
      if ! versions_match; then relay=true; fi
      version_only=true
      continue
    fi
    # A release that brings more than its version and notes gets the app's full checks.
    if [[ ${GITHUB_HEAD_REF:-} == release/* && $path != CHANGELOG.md ]]; then
      app=true release=true
    fi
    case "$path" in
      .github/workflows/checks.yml|.github/scripts/select_checks.sh|.github/scripts/develop_checked.sh|.github/scripts/install_native_tools.sh|.gitattributes)
        app=true release=true relay=true nginx=true turn=true native=true ;;
      native/*.md) native=true ;;
      native/*) native=true app=true release=true ;;
      app/build.gradle.kts) app=true release=true relay=true ;;
      gradle/*|gradlew*|*.gradle.kts|gradle.properties|app/*.pro|app/src/release/*|.github/scripts/placeholder_google_services.sh)
        app=true release=true ;;
      app/*)
        app=true
        if [[ $GITHUB_EVENT_NAME == push ]]; then release=true; fi ;;
      server/app/services/call_signals.py) app=true relay=true ;;
      server/docker-compose.yml) relay=true nginx=true turn=true ;;
      server/nginx.conf|server/nginx-relay-hostname.sh) relay=true nginx=true ;;
      server/turnserver.conf|server/turn_relayed.sh) relay=true turn=true ;;
      server/*) relay=true ;;
    esac
  done < "$paths"
  # Skipped checks count as passed, so a version change may skip them only if develop passed its
  # own. The merge asks again: another pull request may have reached develop in between.
  if [[ $version_only == true && ($app == false || $relay == false) ]] &&
    ! bash "$(dirname "$0")/develop_checked.sh"; then
    app=true release=true relay=true nginx=true turn=true native=true
  fi
else
  app=true release=true relay=true nginx=true turn=true native=true
fi

echo "app=$app"
echo "release=$release"
echo "relay=$relay"
echo "nginx=$nginx"
echo "turn=$turn"
echo "native=$native"
