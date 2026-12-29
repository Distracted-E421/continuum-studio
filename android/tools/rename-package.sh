#!/usr/bin/env bash
# rename-package.sh -- move the Android app off the reserved `com.example` package.
#
# `com.example` is reserved by Google and cannot be published; it also makes the
# applicationId collide with any sample project. This rewrites the package id, the
# directory layout, and every reference, then leaves the tree for a compile check.
#
# usage: tools/rename-package.sh [NEW_ID]   (default dev.continuumlogic.continuumstudio)
#
# Deliberately does NOT commit: the caller runs the build first.
set -euo pipefail

OLD_ID="com.example.continuumstudio"
NEW_ID="${1:-dev.continuumlogic.continuumstudio}"
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

OLD_PATH="com/example/continuumstudio"
NEW_PATH="${NEW_ID//.//}"

echo "old: $OLD_ID  ->  new: $NEW_ID"
echo "path: app/src/main/java/$OLD_PATH -> app/src/main/java/$NEW_PATH"

# 1. Text rewrite across every source root that can contain the id.
#    Order matters: replace the full id first so the shorter `com.example` prefix is not
#    left half-rewritten in a path string.
mapfile -t FILES < <(grep -rl -e "$OLD_ID" -e "com/example/continuumstudio" \
  --include='*.kt' --include='*.kts' --include='*.xml' --include='*.pro' \
  --include='*.json' --include='*.md' . 2>/dev/null | grep -v '/build/' || true)

if [ "${#FILES[@]}" -eq 0 ]; then
  echo "nothing to rewrite (already done?)"
else
  echo "rewriting ${#FILES[@]} files"
  for f in "${FILES[@]}"; do
    perl -pi -e "s/\Q$OLD_ID\E/$NEW_ID/g; s{com/example/continuumstudio}{$NEW_PATH}g" "$f"
  done
fi

# 2. Move the source trees. `git mv` keeps history; fall back to mv outside a repo.
for base in app/src/main/java app/src/test/java app/src/androidTest/java; do
  [ -d "$base/$OLD_PATH" ] || continue
  mkdir -p "$base/${NEW_PATH%/*}"
  if git rev-parse --git-dir >/dev/null 2>&1; then
    git mv "$base/$OLD_PATH" "$base/$NEW_PATH"
  else
    mv "$base/$OLD_PATH" "$base/$NEW_PATH"
  fi
  echo "moved $base/$OLD_PATH"
done

# 3. Report anything still mentioning the old id, excluding build output and this script.
left="$(grep -rn "com\.example" --include='*.kt' --include='*.kts' --include='*.xml' . 2>/dev/null \
  | grep -v '/build/' | grep -v 'tools/rename-package.sh' || true)"
if [ -n "$left" ]; then
  echo
  echo "STILL PRESENT:"
  printf '%s\n' "$left" | head -20
  echo
  echo "note: 'com.example' inside a comment or a sample string is fine; a package or"
  echo "      applicationId occurrence is not."
fi

echo
echo "done. Now run: ./gradlew :app:compileDebugKotlin"
