#!/usr/bin/env bash
# Tests and replay tools consume the packaged engine's relocated Gson types.
set -euo pipefail
engine=$1
out=$2
shift 2
src=$(mktemp -d)
trap 'rm -rf -- "$src"' EXIT
for file in "$@"; do
    sed 's/com\.google\.gson/local.maimap.shaded.com.google.gson/g' "$file" > "$src/${file##*/}"
done
javac --release 8 -proc:none -cp "$engine" -d "$out" "$src"/*.java
