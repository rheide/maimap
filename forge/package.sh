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
case "$target" in forge|neoforge|both) ;; *) echo "Expected forge, neoforge or both" >&2; exit 2;; esac
work="$(mktemp -d)"
trap 'rm -rf -- "$work"' EXIT
cd "$work"
netty="${NETTY_CACHE:-$deps/netty}"
mkdir -p engine/META-INF neo/META-INF "$netty"
netty="$(realpath "$netty")"
while read -r hash jarname;do
    if [[ ! -f "$netty/$jarname" ]];then
        name="${jarname%-4.1.142.Final.jar}"
        curl -fsSL --retry 2 "https://repo.maven.apache.org/maven2/io/netty/$name/4.1.142.Final/$jarname" -o "$work/$jarname"
        echo "$hash  $work/$jarname" | sha256sum -c -
        mv "$work/$jarname" "$netty/$jarname"
    fi
    echo "$hash  $netty/$jarname" | sha256sum -c -
    (cd engine; jar xf "$netty/$jarname" io/netty META-INF/io.netty.versions.properties)
done < "$root/forge/netty.sha256"
cd engine
for dep in gson-2.10.1 slf4j-api-1.7.36 slf4j-nop-1.7.36; do
    jar xf "$deps/$dep.jar" org com META-INF/maven
done
# Keep JNI names intact and the driver off both game classpaths.
mkdir -p META-INF/lib ../jdbc
cd ../jdbc
jar xf "$deps/sqlite-jdbc-3.51.3.0.jar" org/sqlite META-INF/maven META-INF/services/java.sql.Driver
mv org/sqlite/native ../native
for os in Linux Windows; do
    mkdir -p "org/sqlite/native/$os"
    mv "../native/$os/x86_64" "org/sqlite/native/$os/"
done
jar --create --date=2000-01-01T00:00:00Z --file ../engine/META-INF/lib/maimap-sqlite.jar .
cd ../engine
javac --release 8 -proc:none -cp ".:$deps/gson-2.10.1.jar" -d . "$root"/engine/src/local/maimap/engine/*.java "$root"/engine/http2/*.java
cp "$root"/viewer.{html,js} .
cp "$root/engine/NOTICE" "$root/engine/NETTY-LICENSE.txt" META-INF/
cp -R "$root/engine/netty" META-INF/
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
cat > engine.mf <<EOF
Maven-Artifact: local.maimap:maimap-engine:$version
Automatic-Module-Name: local.maimap.engine
FMLModType: GAMELIBRARY
Class-Path: maimap-sqlite.jar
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
