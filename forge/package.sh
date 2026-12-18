#!/usr/bin/env bash
# Build on Linux with JDK 21 on PATH. No game classes in the engine classpath.
set -euo pipefail
root="$(cd "$(dirname "$0")/.." && pwd)"
deps="$(realpath "$1")"
target="${2:-both}"
if [[ "$target" == both || "$target" == forge ]]; then
    bridge="$root/forge/.build/maimap-bridge.jar"
    if [[ ! -f "$bridge" || ! -f "$bridge.sha256" ]] ||
       ! (cd "$root/forge" && sha256sum --check --status .build/maimap-bridge.jar.sha256); then
        echo "Rebuild the Forge bridge with forge/build.sh before packaging." >&2
        exit 1
    fi
fi
case "$target" in forge|neoforge|both|mvreader) ;; *) echo "Expected forge, neoforge, mvreader or both" >&2; exit 2;; esac
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
cd "$work"
mkdir -p engine/META-INF neo/META-INF
libraries=(gson-2.10.1)
sources=("$root"/engine/src/local/maimap/engine/*.java)
cd engine
for dep in "${libraries[@]}"; do
    jar xf "$deps/$dep.jar" org com META-INF/maven
done
mv="$deps/h2-mvstore-2.2.224.jar"
if [[ ! -f "$mv" ]]; then
    mv="$work/mv.jar"
    curl -fsSL https://repo.maven.apache.org/maven2/com/h2database/h2-mvstore/2.2.224/h2-mvstore-2.2.224.jar -o "$mv"
fi
echo "10c78293cb07bbeeb37b0cc2c919a7909e95c9e4eef0467f21bf961b2492214c  $mv" | sha256sum -c -
jar xf "$mv" org/h2
cp "$root/engine/MVSTORE-EPL.html" "$root/engine/APACHE-2.0.txt" META-INF/
cp "$root/engine/NOTICE" META-INF/
javac --release 8 -proc:none -cp ".:$deps/gson-2.10.1.jar" -d . "${sources[@]}"
cp "$root"/viewer.{html,js} .
cd ..
# Use conventional per-entry JDK compression and retain every dependency class.
# Normalize timestamps including those from the earlier Forge remapping step.
package(){
    local output="$1" main="$2"
    shift 2
    jar --create --date=2000-01-01T00:00:00Z --file "$output" --main-class "$main" "$@"
}
version=$(sed -n 's/^version="\([^"]*\)"$/\1/p' "$root/neoforge/neoforge.mods.toml")
[[ "$version" =~ ^[0-9]+[.][0-9]+[.][0-9]+$ ]] || { echo "Invalid MaiMap version" >&2; exit 1; }
asm="$deps/asm-9.7.jar:$deps/asm-commons-9.7.jar:$deps/asm-tree-9.7.jar"
javac -proc:none -cp "$asm" -d tool "$root/forge/Relocate.java"
java -cp "tool:$asm" Relocate engine shaded
if [[ "$target" == mvreader ]]; then
    cp "$root/LICENSE" shaded/META-INF/
    package "$root/forge/maimap-mv-reader.jar" local.maimap.engine.MvReader -C shaded .
    exit 0
fi
cat > engine.mf <<EOF
Maven-Artifact: local.maimap:maimap-engine:$version
Automatic-Module-Name: local.maimap.engine
FMLModType: GAMELIBRARY
EOF
package maimap-engine.jar local.maimap.engine.Engine --manifest engine.mf -C shaded .
cp "$root/forge/maimap.properties" .
if [[ "$target" == both || "$target" == forge ]]; then
    mkdir -p loader/META-INF/libraries
    cp maimap-engine.jar loader/META-INF/libraries/
    echo 'ContainedDeps: maimap-engine.jar' > forge.mf
    sed 's/${version}/'"$version"'/g' "$root/forge/mcmod.info" > loader/mcmod.info
    cp "$root/engine/NOTICE" loader/META-INF/
    (cd loader; jar xf "$root/forge/.build/maimap-bridge.jar"; rm -f META-INF/MANIFEST.MF)
    package maimap.jar local.maimap.MapService --manifest forge.mf -C loader . maimap.properties
    cp maimap.jar "$root/forge/"
fi
if [[ "$target" == both || "$target" == neoforge ]]; then
    mkdir -p neo/META-INF/jarjar
    cp maimap-engine.jar neo/META-INF/jarjar/
    cat > neo/META-INF/jarjar/metadata.json <<EOF
{
  "jars": [{
    "identifier": {"group": "local.maimap", "artifact": "maimap-engine"},
    "version": {"range": "[$version]", "artifactVersion": "$version"},
    "path": "META-INF/jarjar/maimap-engine.jar",
    "isObfuscated": false
  }]
}
EOF
    cp "$root/neoforge/neoforge.mods.toml" neo/META-INF/
    cp "$root/LICENSE" neo/META-INF/
    cp "$root/engine/NOTICE" neo/META-INF/
    classpath="$deps/mapped.jar:$deps/neo-universal.jar:$deps/mergetool-2.0.0-api.jar:$deps/loader-4.0.39.jar:$deps/bus-8.0.2.jar:$deps/gson-2.10.1.jar:$deps/brigadier-1.3.10.jar:$deps/datafixerupper-8.0.16.jar:$deps/guava-32.1.2-jre.jar"
    javac --release 21 -proc:none -cp "$classpath" -d neo "$root"/forge/src/local/maimap/{MapService,SaveJournal,SunClock,CaptureInbox}.java "$root/neoforge/src/local/maimap/NeoBridge.java"
    package maimap-neoforge-1.21.1.jar local.maimap.MapService -C neo . maimap.properties
    cp maimap-neoforge-1.21.1.jar "$root/forge/"
fi
