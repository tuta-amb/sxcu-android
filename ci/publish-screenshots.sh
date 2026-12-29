#!/usr/bin/env bash
set -euo pipefail
# Older re-runs must not replace the screenshots from a newer published release.
latest=$(gh release view --repo "$GITHUB_REPOSITORY" --json tagName --jq .tagName)
if [[ "$latest" != "$GITHUB_REF_NAME" ]]; then
  echo 'This is not the latest published release. Leaving its screenshots unchanged.'
  exit 0
fi
git merge-base --is-ancestor "$GITHUB_SHA" HEAD
mkdir -p docs/screenshots
for capture in 01-empty-home 02-empty-profiles 03-profiles 04-shared-input 05-qr 06-result 07-progress 08-batch-results 09-appearance; do
  source="generated-screens/$capture.png"
  test -s "$source"
  test "$(od -An -tx1 -N8 "$source" | tr -d ' \n')" = '89504e470d0a1a0a'
  cp "$source" "docs/screenshots/$capture.png"
done
git add docs/screenshots
if git diff --cached --quiet; then exit 0; fi
git -c user.name='github-actions[bot]' -c user.email='41898282+github-actions[bot]@users.noreply.github.com' \
  commit -m "Refresh emulator screenshots for $GITHUB_REF_NAME [skip ci]"
git -c credential.helper= -c 'credential.helper=!gh auth git-credential' push origin HEAD:main
