#!/usr/bin/env bash
# Run after preparing the pinned dependencies and the Forge bridge.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
deps="$(realpath "$1")"
cd "$root"
: "${JAVA8:?Set JAVA8 to the Java 8 executable}"
tmp="$(mktemp -d)"
trap 'rm -rf -- "$tmp"' EXIT
files=(maimap.jar maimap-neoforge-1.21.1.jar)
bash forge/package.sh "$deps" both
for file in "${files[@]}"; do cp "forge/$file" "$tmp/$file"; done
bash forge/package.sh "$deps" both
for file in "${files[@]}"; do
    cmp "$tmp/$file" "forge/$file"
    jar --validate --file "$tmp/$file"
    jar tf "$tmp/$file" >"$tmp/entries"
    grep -Fxq META-INF/NOTICE "$tmp/entries"
    grep -Fxq META-INF/LICENSE "$tmp/entries"
done
(cd "$tmp"; jar xf maimap.jar maimap-engine.jar; jar --validate --file maimap-engine.jar; jar tf maimap-engine.jar >files)
for notice in NOTICE NETTY-LICENSE.txt netty/NOTICE.txt netty/license/LICENSE.{webbit,slf4j,jbzip2,libdivsufsort,jfastlz,protobuf,hyper-hpack,nghttp2-hpack}.txt maven/org.xerial/sqlite-jdbc/LICENSE{,.zentus}; do
    grep -Fxq "META-INF/$notice" "$tmp/files"
done
grep -Fxq org/sqlite/native/Linux/x86_64/libsqlitejdbc.so "$tmp/files"
grep -Fxq org/sqlite/native/Windows/x86_64/sqlitejdbc.dll "$tmp/files"
# Name the public artifacts from the packaged metadata, not a separate version flag.
(cd "$tmp"; jar xf maimap-neoforge-1.21.1.jar META-INF/neoforge.mods.toml)
version=$(sed -n 's/^version="\([^"]*\)"$/\1/p' "$tmp/META-INF/neoforge.mods.toml")
javap -verbose -classpath "$tmp/maimap.jar" local.maimap.Bridge >"$tmp/bridge.txt"
if [[ ! "$version" =~ ^[0-9]+[.][0-9]+[.][0-9]+$ ]] || ! grep -Fxq "      version=\"$version\"" "$tmp/bridge.txt"; then
    echo "Invalid or mismatched Forge and NeoForge versions" >&2
    exit 1
fi
bash engine/test/transport.sh
bash engine/test/check.sh "$deps/client"
mkdir -p releases
for file in "${files[@]}"; do
    case "$file" in
        maimap.jar) target=forge-1.12.2 ;;
        maimap-neoforge-1.21.1.jar) target=neoforge-1.21.1 ;;
    esac
    output="releases/maimap-$version-$target.jar"
    cp "$tmp/$file" "$output"
    wc -c "$output"
done
