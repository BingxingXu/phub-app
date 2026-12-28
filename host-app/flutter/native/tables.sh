#!/bin/bash
# Embed only approved native table bundles. Source archives stay in the build directory.
set -euo pipefail
cd "$(dirname "$0")/.."
[[ ${PHUB_TABLES:-${PHUB_SEVEN:-0}} == 1 ]] || { echo "Set PHUB_TABLES=1 to enable tables" >&2; exit 64; }
review=native/distribution/review.py
python3 "$review" generate
records=$(python3 "$review" tables)
[[ -n $records ]] || { echo 'No reviewed table packages' >&2; exit 65; }
verify() {
  [[ -s "$1" && ! -L "$1" && $(stat -f %z "$1") -le 16777216 ]] &&
    [[ $(shasum -a 256 "$1" | cut -d' ' -f1) == "$digest" ]] || {
      echo "Missing or unreviewed table bundle for $id" >&2
      exit 65
    }
}
if [[ ${1:-} == build ]]; then
  temp=$(mktemp -d "${TMPDIR:-/tmp}/phub-tables.XXXXXXXX")
  trap 'rm -rf "$temp"' EXIT
fi
while read -r id digest; do
  out="${MINIAPP_OUTPUT:-$PWD/build/miniapps}/$id/dist"
  file=main.lynx.bundle
  case "${1:-}" in
    build)
      (cd "${PHUB_MINIAPPS_DIR:-../../../miniapps}" && MINIAPP_OUTPUT="$temp" bun tools/check-miniapps.ts "$id") </dev/null
      verify "$temp/$id/dist/$file"
      mkdir -p "$out"
      cp "$temp/$id/dist/$file" "$out/"
      verify "$out/$file"
      echo "$digest  $out/$file"
      ;;
    verify)
      verify "$out/$file"
      echo "$digest"
      ;;
    embed)
      target="${2:?expected Lynx resources directory}/$id"
      verify "$out/$file"
      mkdir -p "$target"
      cp "$out/$file" "$target/"
      verify "$target/$file"
      printf '{}\n' > "$target/app.json"
      ;;
    *) echo 'Usage: PHUB_TABLES=1 bash native/tables.sh build|verify|embed [resources]' >&2; exit 64 ;;
  esac
done <<< "$records"
