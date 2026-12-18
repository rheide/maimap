#!/usr/bin/env bash
# Smoke-test the JDK HTTPS listener, including TLS negotiation on both JDKs.
set -euo pipefail
root="$(cd "$(dirname "$0")/../.." && pwd)"
tmp="$(mktemp -d)"
trap 'if [[ -n ${pid:-} ]]; then kill "$pid" 2>/dev/null || true; fi; rm -rf -- "$tmp"' EXIT
cd "$tmp"
openssl req -x509 -nodes -newkey rsa:2048 -days 1 -subj /CN=localhost \
    -addext subjectAltName=IP:127.0.0.1 -keyout key.pem -out cert.pem 2>cert.log
mkfifo monitor
exec 3<>monitor
bash "$root/forge/extract-engine.sh" "$root/forge/maimap.jar" maimap-engine.jar
bash "$root/forge/compile-engine-tools.sh" maimap-engine.jar . "$root/engine/test/LiveIndexTest.java" "$root/engine/test/TlsRelayTest.java"
java -cp .:maimap-engine.jar local.maimap.engine.LiveIndexTest overworld
for jvm in "${JAVA8:-java}" java; do
  for stream in false true; do
    printf '%s\n' readOnly=true "dataDir=$tmp" httpEnabled=false httpsEnabled=true \
        webSocketEnabled="$stream" httpsPort=0 httpsCert=cert.pem httpsKey=key.pem processMemoryMiB=256 > test.properties
    "$jvm" -Xmx96m -jar "$root/forge/maimap.jar" test.properties \
        >server.log 2>&1 <&3 &
    pid=$!
    for i in {1..100}; do
        grep -q 'Listening on https' server.log && break
        kill -0 "$pid" 2>/dev/null || break
        sleep .1
    done
    port="$(sed -n 's/.*https:\/\/127.0.0.1:\([0-9]*\).*/\1/p' server.log)"
    [[ -n "$port" ]] || { cat server.log; exit 1; }
    url="https://127.0.0.1:$port/"
    version="$(curl --http1.1 --cacert cert.pem -fsS --max-time 10 -o page -w '%{http_version}' "$url")"
    [[ "$version" == 1.1 ]]
    grep -q 'MaiMap' page
    "$jvm" -Xmx96m -cp .:maimap-engine.jar local.maimap.engine.TlsRelayTest "$port"
    kill "$pid"; wait "$pid" || true
    pid=
    echo "HTTPS HTTP/1.1 passed on $jvm with webSocketEnabled=$stream"
  done
done
