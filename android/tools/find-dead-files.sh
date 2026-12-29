#!/usr/bin/env bash
# find-dead-files.sh -- report Kotlin files where EVERY declared top-level type is unreferenced.
#
# That is the only safe deletion signal at file granularity. A single orphaned type inside a
# live file is usually a private helper or a serialization DTO reached only by reflection, and
# removing it is a judgement call, not a mechanical one.
#
# usage: tools/find-dead-files.sh
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

dead=0
while IFS= read -r f; do
  case "$f" in
    *MainActivity.kt|*Application.kt) continue ;;
  esac

  # Every declared type in this file.
  mapfile -t types < <(grep -oE '^(data |sealed |enum |abstract |open |private |internal )*(class|interface|object) [A-Z][A-Za-z0-9_]*' "$f" 2>/dev/null \
    | sed -E 's/.*(class|interface|object) //' | sort -u)

  # A file with no top-level types (only top-level funs/vals) is skipped: those are detected
  # by name and would need a different check.
  [ "${#types[@]}" -eq 0 ] && continue

  alive=0
  for name in "${types[@]}"; do
    case "$name" in MainActivity|R|BuildConfig) alive=1; continue ;; esac
    if grep -rlw "$name" --include='*.kt' --include='*.xml' app/src 2>/dev/null | grep -qv "^$f$"; then
      alive=1
      break
    fi
  done

  if [ "$alive" -eq 0 ]; then
    echo "DEAD FILE  $(wc -l < "$f") lines  ${f#app/src/main/java/dev/continuumlogic/continuumstudio/}"
    echo "           types: ${types[*]}"
    dead=$((dead + 1))
  fi
done < <(find app/src/main -name '*.kt')

echo
echo "files whose every top-level type is unreferenced: $dead"
echo
echo "NOTE: serialization DTOs and Compose @Composable screens can be reached by reflection or"
echo "      by navigation graphs rather than by name. Verify each before deleting."
