#!/bin/sh
set -e
export PATH=/bin:/usr/lib/jvm/java-8-openjdk/jre/bin
export HOME=/game
cd /game
busy=/bin/busybox.static
$busy cp /exchange/settings server.properties
echo eula=true >eula.txt
if [ -f /exchange/pack/forge.jar ]; then
    $busy mkdir -p /exchange/cache
    $busy ln -s /exchange/cache cache
    $busy ln -s /exchange/pack/mods mods
    $busy ln -s /exchange/pack/libraries libraries
    $busy cp -r /exchange/pack/config config
    $busy ln -s /minecraft_server.1.12.2.jar minecraft_server.1.12.2.jar
    $busy cp /exchange/pack/forge.jar forge.jar
    jar=forge.jar
    surface=
    heap=1520m
else
    jar=/minecraft_server.1.12.2.jar
    surface=-Datlas.vanillaSurface=true
    if [ -f /exchange/official-server.jar ]; then jar=/exchange/official-server.jar; surface="$surface -Datlas.publicAssets=true"; fi
    heap=256m
fi
seed=$($busy cat /exchange/seed)
exec java $surface -Datlas.seed="$seed" -Xms48m -Xmx$heap -XX:ReservedCodeCacheSize=64m -XX:+UseSerialGC -XX:ActiveProcessorCount=1 -Djava.security.egd=file:/dev/urandom -Djava.awt.headless=true -javaagent:/seed-agent.jar -jar "$jar" nogui
