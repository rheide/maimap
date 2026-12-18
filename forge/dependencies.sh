#!/usr/bin/env bash
# Build dependencies only. Never copy the development classpath into a release.
set -euo pipefail
mkdir -p "$1"
cd "$1"
fetch(){
    local name="$1" url="$2" hash="$3"
    if [[ ! -f "$name" ]]; then
        curl -fsSL --retry 2 "$url" -o "$name.part"
        echo "$hash  $name.part" | sha256sum -c -
        mv "$name.part" "$name"
    fi
    echo "$hash  $name" | sha256sum -c -
}
fetch gson-2.10.1.jar https://libraries.minecraft.net/com/google/code/gson/gson/2.10.1/gson-2.10.1.jar 4241c14a7727c34feea6507ec801318a3d4a90f070e4525681079fb94ee4c593
fetch h2-mvstore-2.2.224.jar https://repo.maven.apache.org/maven2/com/h2database/h2-mvstore/2.2.224/h2-mvstore-2.2.224.jar 10c78293cb07bbeeb37b0cc2c919a7909e95c9e4eef0467f21bf961b2492214c
fetch asm-9.7.jar https://maven.minecraftforge.net/org/ow2/asm/asm/9.7/asm-9.7.jar adf46d5e34940bdf148ecdd26a9ee8eea94496a72034ff7141066b3eea5c4e9d
fetch asm-commons-9.7.jar https://maven.minecraftforge.net/org/ow2/asm/asm-commons/9.7/asm-commons-9.7.jar 389bc247958e049fc9a0408d398c92c6d370c18035120395d4cba1d9d9304b7a
fetch asm-tree-9.7.jar https://maven.minecraftforge.net/org/ow2/asm/asm-tree/9.7/asm-tree-9.7.jar 62f4b3bc436045c1acb5c3ba2d8ec556ec3369093d7f5d06c747eb04b56d52b1
[[ ${2:-both} == forge ]] && exit 0
fetch neo-universal.jar https://maven.neoforged.net/releases/net/neoforged/neoforge/21.1.172/neoforge-21.1.172-universal.jar 02d2bc5bc56a9a60405adbbdeb3b996ecdae82d38f0ff1cec5c9715117c0af47
fetch mergetool-2.0.0-api.jar https://maven.neoforged.net/releases/net/neoforged/mergetool/2.0.0/mergetool-2.0.0-api.jar 0260881294d8b218afe3d673f084d3745a55c28b35205d07d5e62d7f22202a00
fetch loader-4.0.39.jar https://maven.neoforged.net/releases/net/neoforged/fancymodloader/loader/4.0.39/loader-4.0.39.jar 2c5b1386bba0e77c769e95d53eb2edb00773ef3bded5196a44277ade8f112534
fetch bus-8.0.2.jar https://maven.neoforged.net/releases/net/neoforged/bus/8.0.2/bus-8.0.2.jar 7ae71dcb9225f3593dca618a668add22b3a1b3f010fdcd746fcb31c3f6d57969
fetch brigadier-1.3.10.jar https://libraries.minecraft.net/com/mojang/brigadier/1.3.10/brigadier-1.3.10.jar c8ee4136e474ac7723ca2b432ec8d1a2bc88ef7d1ec57c314ba9e33cdc83dd75
fetch datafixerupper-8.0.16.jar https://libraries.minecraft.net/com/mojang/datafixerupper/8.0.16/datafixerupper-8.0.16.jar ffc138bc2596c291781b0d5e211ccac51f0f2345f27fc2742f335cedf7e2870d
fetch guava-32.1.2-jre.jar https://libraries.minecraft.net/com/google/guava/guava/32.1.2-jre/guava-32.1.2-jre.jar bc65dea7cfd9e4dacf8419d8af0e741655857d27885bb35d943d7187fc3a8fce
fetch ForgeAutoRenamingTool-1.0.6.jar https://maven.minecraftforge.net/net/minecraftforge/ForgeAutoRenamingTool/1.0.6/ForgeAutoRenamingTool-1.0.6.jar 072368476225ff6d29468d07c49cd04aa5eae11b8ab99ab3dd05802b07bc22c4
fetch srgutils-0.5.10.jar https://maven.minecraftforge.net/net/minecraftforge/srgutils/0.5.10/srgutils-0.5.10.jar 46e73138a2718dc2a378c2a0ac71756ce627819729c462b81dd54a60fb97387a
fetch jopt-simple-6.0-alpha-3.jar https://maven.minecraftforge.net/net/sf/jopt-simple/jopt-simple/6.0-alpha-3/jopt-simple-6.0-alpha-3.jar d440ceb839d6adb5cfa81aa321813d60255e68a3e9ca564c91126599310abde5
fetch client https://piston-data.mojang.com/v1/objects/30c73b1c5da787909b2f73340419fdf13b9def88/client.jar 499f6897d1837516680f3114072d8106e11c9adcd933fe5cf051b551089b0c99
fetch client_mappings https://piston-data.mojang.com/v1/objects/2244b6f072256667bcd9a73df124d6c58de77992/client.txt 140c47931cccc8fc9e4c22d7603e2d714d1a953a146f51ea7397d95c955536ec
tools=ForgeAutoRenamingTool-1.0.6.jar:srgutils-0.5.10.jar:jopt-simple-6.0-alpha-3.jar:asm-9.7.jar:asm-commons-9.7.jar:asm-tree-9.7.jar
java -Xmx768m -XX:ActiveProcessorCount=2 -cp "$tools" net.minecraftforge.fart.Main \
    --input client --output mapped-build.jar --names client_mappings --reverse --threads 2 >remap.log
mv mapped-build.jar mapped.jar
