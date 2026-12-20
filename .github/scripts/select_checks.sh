#!/usr/bin/env bash
# Compare the PR merge commit with its base, or the develop push with its previous tip.
set -euo pipefail

app=false release=false relay=false nginx=false turn=false
if [[ ${GITHUB_HEAD_REF:-} == release/* ]]; then
  app=true release=true
fi

# A multi-commit push can put the old tip outside the shallow checkout. Run everything
# then, rather than looking only at the last commit. Treat renames as removal + addition.
paths=$(mktemp)
trap 'rm -f "$paths"' EXIT
if git rev-parse --verify --quiet "$BASE^{commit}" >/dev/null; then
  git diff --no-renames --name-only -z "$BASE" HEAD > "$paths"
  while IFS= read -r -d '' path; do
    case "$path" in
      .github/workflows/checks.yml|.github/scripts/select_checks.sh|.gitattributes)
        app=true release=true relay=true nginx=true turn=true ;;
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
else
  app=true release=true relay=true nginx=true turn=true
fi

echo "app=$app"
echo "release=$release"
echo "relay=$relay"
echo "nginx=$nginx"
echo "turn=$turn"
