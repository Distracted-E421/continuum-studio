#!/usr/bin/env bash
# classify-orphans.sh -- split the orphan list into "keep" and "review".
#
# A type can be unreferenced by name yet still be live:
#   * @Serializable DTOs are constructed by kotlinx.serialization from JSON.
#   * @Composable functions are called from a navigation graph or by name in another module.
#   * Enum entries are reached via `values()` / `entries`.
#   * Hilt/Koin-provided types are injected.
# Everything else is a deletion candidate, but still needs a human look.
#
# usage: tools/classify-orphans.sh
set -uo pipefail
ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
cd "$ROOT"

keep=0; review=0
while IFS= read -r name; do
  f="$(grep -rlE "(class|object|interface) $name\b" --include='*.kt' app/src/main 2>/dev/null | head -1)"
  [ -z "$f" ] && continue

  # Look at the few lines above the declaration for an annotation that implies reflection.
  # NOTE: the annotation may be FULLY QUALIFIED (`@kotlinx.serialization.Serializable`), which an
  # earlier version of this script missed -- it matched only the bare `@Serializable` and so
  # reported live DTOs as deletion candidates. Match the trailing name.
  ctx="$(grep -B4 -E "^(data |sealed |enum |abstract |open )*(class|object|interface) $name\b" "$f" 2>/dev/null)"

  case "$ctx" in
    *Serializable*|*SerialName*|*Composable*|*Inject*|*Entity*|*Dao*|*HiltViewModel*|*Parcelize*)
      keep=$((keep + 1))
      printf 'KEEP    %-28s %s\n' "$name" "$f"
      ;;
    *)
      review=$((review + 1))
      printf 'REVIEW  %-28s %s\n' "$name" "$f"
      ;;
  esac
done < <(bash tools/find-orphans.sh 2>/dev/null | grep ORPHAN | awk '{print $2}' | sort)

echo
echo "keep (annotation implies reflection/injection): $keep"
echo "review (deletion candidates): $review"
