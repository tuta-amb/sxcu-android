#!/usr/bin/env bash
set -euo pipefail
# Never publish captures from an older run over a newer app revision.
head=$(git ls-remote origin refs/heads/main | cut -f1)
if [[ "$head" != "$GITHUB_SHA" ]]; then
  echo 'Main moved after these screenshots were captured. Newer CI owns the docs update.'
  exit 0
fi
mkdir -p docs/screenshots
for capture in 01-empty-home 02-empty-profiles 03-profiles 04-shared-input 05-qr 06-result; do
  source="generated-screens/$capture.png"
  test -s "$source"
  test "$(od -An -tx1 -N8 "$source" | tr -d ' \n')" = '89504e470d0a1a0a'
  cp "$source" "docs/screenshots/$capture.png"
done
git add docs/screenshots
if git diff --cached --quiet; then exit 0; fi
git -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
  commit -m 'Refresh emulator screenshots [skip ci]'
git -c credential.helper= -c 'credential.helper=!gh auth git-credential' push origin HEAD:main
