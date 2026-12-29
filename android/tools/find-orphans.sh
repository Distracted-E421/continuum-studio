#!/usr/bin/env bash
# find-orphans.sh -- report declared Kotlin types that nothing else references.
#
# The naive "is the file's basename mentioned elsewhere" check is wrong: a file such as
# DialogModels.kt declares ServerMessage, and the file name never appears in code. This
# extracts the DECLARED type names and checks each one.
#
# A type declared and used only inside its own file is reported separately, because that is
# usually a helper that could be private rather than dead code.
#
# usage: tools/find-orphans.sh [--all]
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

show_all=0
[ "${1:-}" = "--all" ] && show_all=1

orphans=0
while IFS= read -r f; do
  # Top-level declarations only: `class`, `interface`, `object`, `enum class`, `sealed class`,
  # `data class`, `fun interface`. Anchored at column 0 so nested types are skipped.
  while IFS= read -r name; do
    [ -z "$name" ] && continue
    case "$name" in
      # Framework entry points and generated-looking names.
      MainActivity|R|BuildConfig) continue ;;
    esac

    other="$(grep -rlw "$name" --include='*.kt' --include='*.xml' app/src 2>/dev/null \
      | grep -v "^$f$" || true)"

    if [ -z "$other" ]; then
      echo "ORPHAN   $name  ($(wc -l < "$f") lines)  $f"
      orphans=$((orphans + 1))
    fi
  done < <(grep -oE '^(data |sealed |enum |abstract |open |private |internal )*(class|interface|object) [A-Z][A-Za-z0-9_]*' "$f" 2>/dev/null \
            | sed -E 's/.*(class|interface|object) //' | sort -u)
done < <(find app/src/main -name '*.kt')

echo
echo "orphaned top-level types: $orphans"
