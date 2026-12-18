#!/usr/bin/env bash
# Extract the Forge dependency for developer tools.
set -euo pipefail
input=$(realpath "$1")
out=$(realpath -m "$2")
work=$(mktemp -d)
trap 'rm -rf -- "$work"' EXIT
cd "$work"
jar xf "$input" META-INF/libraries/maimap-engine.jar
cp META-INF/libraries/maimap-engine.jar "$out"
jar xf META-INF/libraries/maimap-engine.jar META-INF/lib/maimap-sqlite.jar
if [[ -f META-INF/lib/maimap-sqlite.jar ]]; then cp META-INF/lib/maimap-sqlite.jar "$(dirname "$out")/"; fi
