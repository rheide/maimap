#!/usr/bin/env bash
# Build a separate diagnostic client mod. Never replace a production JAR.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
out="$(realpath -m "${6:?Expected MAPPED TSRG GSON GUAVA LWJGL NEW_DIRECTORY}")"
mkdir "$out"
mkdir "$out/forge" "$out/agent"
cp -r "$root"/forge/{build.sh,Remap.java,src} "$out/forge"
cp "$root/LICENSE" "$out"
cp "$root"/tools/replay/{SavedReplay,BufferReplay,FacePairs}.java "$out/forge/src/local/maimap/"
src="$out/forge/src/local/maimap"
# Retain usable quads from a draw with a missing atlas sprite.
sed -i '/TextureAtlasSprite tex=/{a\                    if(tex==mc.getTextureMapBlocks().getMissingSprite())continue;
}' "$src/WorldQuads.java"
sed -i '/TextureAtlasSprite sprite=terrain.sprite/a\                if(sprite==mc.getTextureMapBlocks().getMissingSprite())continue;
s|buffer.getVertexCount()/count>4096|buffer.getVertexCount()/count>32768|' "$src/SpecialQuads.java"
export LWJGL="$(realpath "$5")"
sed -i 's|:$root/minecraft_server|:$LWJGL:$root/minecraft_server|' "$out/forge/build.sh"
capture="$out/forge/src/local/maimap/Capture.java"
sed -i '/if (event.phase!=TickEvent.Phase.END /i\        if(event.phase==TickEvent.Phase.END)SavedReplay.tick(Minecraft.getMinecraft());' "$capture"
grep -q 'SavedReplay.tick' "$capture"
bash "$out/forge/build.sh" "$1" "$2" "$3" "$4"
cp "$out/forge/.build/maimap-bridge.jar" "$out/replay-client.jar"
asm="$MC_SERVER/libraries/org/ow2/asm/asm-debug-all/5.2/asm-debug-all-5.2.jar"
javac --release 8 -cp "$asm" -d "$out/agent" "$root/tools/replay/ReplayAgent.java"
echo 'Premain-Class: local.maimap.review.ReplayAgent' >"$out/manifest"
jar cfm "$out/replay-agent.jar" "$out/manifest" -C "$out/agent" .
bash "$root/forge/extract-engine.sh" "$root/forge/maimap.jar" "$out/maimap-engine.jar"
bash "$root/forge/compile-engine-tools.sh" "$out/maimap-engine.jar" "$out" "$root"/tools/replay/{RepairPlan,PublishReplay,SupportProof,AssemblyPlan,AreaPlan,VerifyReplay,ProofTest}.java
java -Xmx96m -cp "$out:$out/maimap-engine.jar" local.maimap.engine.ProofTest
