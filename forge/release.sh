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
(
    cd "$tmp"
    jar xf maimap.jar META-INF/MANIFEST.MF META-INF/libraries/maimap-engine.jar mcmod.info
    grep -q '^ContainedDeps: maimap-engine.jar[[:space:]]*$' META-INF/MANIFEST.MF
    engine=META-INF/libraries/maimap-engine.jar
    jar --validate --file "$engine"
    jar tf "$engine" >files
    if grep -Eq '^(org/h2|com/google/gson|org/slf4j|org/sqlite|io/netty)/.*[.]class$' files; then
        echo "Engine dependencies visible to the Forge classloader" >&2
        exit 1
    fi
    mkdir inner
    (cd inner; jar xf "../$engine" META-INF/MANIFEST.MF)
    if grep -Eq "(io/netty/|org/sqlite/|org/slf4j/|maimap-sqlite.jar|[.](so|dll|dylib)$)" files; then exit 1; fi
    grep -Fxq local/maimap/shaded/org/h2/mvstore/MVStore.class files
)
for notice in NOTICE APACHE-2.0.txt MVSTORE-EPL.html; do
    grep -Fxq "META-INF/$notice" "$tmp/files"
done
# Name the public artifacts from the packaged metadata, not a separate version flag.
(cd "$tmp"; jar xf maimap-neoforge-1.21.1.jar META-INF/neoforge.mods.toml META-INF/jarjar/metadata.json)
version=$(sed -n 's/^version="\([^"]*\)"$/\1/p' "$tmp/META-INF/neoforge.mods.toml")
javap -verbose -classpath "$tmp/maimap.jar" local.maimap.Bridge >"$tmp/bridge.txt"
if [[ ! "$version" =~ ^[0-9]+[.][0-9]+[.][0-9]+$ ]] || ! grep -Fxq "      version=\"$version\"" "$tmp/bridge.txt"; then
    echo "Invalid or mismatched Forge and NeoForge versions" >&2
    exit 1
fi
grep -Fq "Maven-Artifact: local.maimap:maimap-engine:$version" "$tmp/inner/META-INF/MANIFEST.MF"
grep -Fq '"modid": "surfaceatlas_bridge"' "$tmp/mcmod.info"
grep -Fq "\"version\": \"$version\"" "$tmp/mcmod.info"
grep -Fq "Automatic-Module-Name: local.maimap.engine" "$tmp/inner/META-INF/MANIFEST.MF"
grep -Fq "FMLModType: GAMELIBRARY" "$tmp/inner/META-INF/MANIFEST.MF"
grep -Fq "\"artifactVersion\": \"$version\"" "$tmp/META-INF/jarjar/metadata.json"
grep -Fq 'META-INF/jarjar/maimap-engine.jar' "$tmp/META-INF/jarjar/metadata.json"
# Test the forwarding lifecycle with lightweight stand-ins, without a game or GL context.
mkdir "$tmp/observer"
sed -e '/^package /d' -e '/^import net/d' -e 's/net.minecraft.tileentity.TileEntitySign/TileEntitySign/g' \
    forge/src/local/maimap/PassiveTiles.java >"$tmp/observer/PassiveTiles.java"
javac --release 8 -d "$tmp/observer" forge/PassiveTilesTest.java "$tmp/observer/PassiveTiles.java"
"$JAVA8" -ea -cp "$tmp/observer" PassiveTilesTest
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

# Only retire previous releases after both verified JARs have been copied.
for old in releases/maimap-*.jar; do
    [[ "$old" =~ ^releases/maimap-([0-9]+[.][0-9]+[.][0-9]+)-(forge-1[.]12[.]2|neoforge-1[.]21[.]1)[.]jar$ ]] || continue
    if [[ "${BASH_REMATCH[1]}" != "$version" ]]; then
        rm -- "$old"
    fi
done
