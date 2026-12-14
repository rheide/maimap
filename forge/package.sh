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
# The cache worker shares the viewer's renderer, but runs in its own Java 8+
# process. Never load its language providers into Minecraft's class loader.
renderer="${RENDERER_CACHE:-$deps/renderer}"
mkdir -p "$renderer"
renderer="$(realpath "$renderer")"
mkdir -p engine/META-INF/renderer
provider='META-INF/services/com.oracle.truffle.api.TruffleLanguage$Provider'
while read -r hash path; do
    name="${path##*/}"
    if [[ ! -f "$renderer/$name" ]];then
        curl -fsSL --retry 2 "https://repo.maven.apache.org/maven2/$path" -o "$name"
        echo "$hash  $name" | sha256sum -c -
        mv "$name" "$renderer/$name"
    fi
    echo "$hash  $renderer/$name" | sha256sum -c -
    (cd engine; jar xf "$renderer/$name" com org META-INF/services LICENSE)
    if [[ -f engine/$provider ]]; then
        cat "engine/$provider" >>providers; echo >>providers
        rm "engine/$provider"
    fi
done < "$root/forge/renderer.sha256"
# Internationalization is disabled in the renderer. Keep Unicode tables,
# omit unused locale and currency resources from this private runtime.
find engine/com/ibm/icu/impl/data -type f ! -name '*.icu' ! -name '*.nrm' ! -name '*.class' -delete
mv providers "engine/$provider"
mv engine/LICENSE engine/META-INF/renderer/ICU-LICENSE
cp "$root"/engine/licenses/* engine/META-INF/renderer/
bash "$root/engine/geometry-source.sh" > engine/geometry.js
cd engine
for dep in gson-2.10.1 sqlite-jdbc-3.51.3.0 slf4j-api-1.7.36 slf4j-nop-1.7.36; do
    jar xf "$deps/$dep.jar" org com META-INF/maven
done
mv org/sqlite/native ../native
for os in Linux Windows; do
    mkdir -p "org/sqlite/native/$os"
    mv "../native/$os/x86_64" "org/sqlite/native/$os/"
done
javac --release 8 -proc:none -cp ".:$deps/gson-2.10.1.jar" -d . "$root"/engine/src/local/maimap/engine/*.java "$root"/engine/http2/*.java "$root"/engine/GeometryWorker.java
cp "$root"/viewer.{html,js} .
cp "$root/engine/NOTICE" "$root/engine/NETTY-LICENSE.txt" META-INF/
cd ..
jar cfe maimap-engine.jar local.maimap.engine.Engine -C engine .
cp "$root/forge/maimap.properties" .
if [[ "$target" == both || "$target" == forge ]]; then
    cp "$root/forge/.build/maimap-bridge.jar" maimap.jar
    jar ufe maimap.jar local.maimap.MapService maimap-engine.jar maimap.properties
    cp maimap.jar "$root/forge/"
fi
if [[ "$target" == both || "$target" == neoforge ]]; then
    cp "$root/neoforge/neoforge.mods.toml" neo/META-INF/
    cp "$root/LICENSE" neo/META-INF/
    classpath="$deps/mapped.jar:$deps/neo-universal.jar:$deps/mergetool-2.0.0-api.jar:$deps/loader-4.0.39.jar:$deps/bus-8.0.2.jar:$deps/gson-2.10.1.jar:$deps/brigadier-1.3.10.jar:$deps/datafixerupper-8.0.16.jar:$deps/guava-32.1.2-jre.jar"
    javac --release 21 -proc:none -cp "$classpath" -d neo "$root"/forge/src/local/maimap/{MapService,SaveJournal,SunClock,CaptureInbox}.java "$root/neoforge/src/local/maimap/NeoBridge.java"
    jar cfe maimap-neoforge-1.21.1.jar local.maimap.MapService -C neo . maimap-engine.jar maimap.properties
    cp maimap-neoforge-1.21.1.jar "$root/forge/"
fi
