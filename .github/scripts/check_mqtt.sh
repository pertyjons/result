#!/usr/bin/env bash
set -euo pipefail

runtime=${CONTAINER_RUNTIME:-docker}
dir=$(mktemp -d)
trap 'rm -rf "$dir"' EXIT
cp experiments/mqtt/{mosquitto.conf,probe.acl} "$dir"
chmod 755 "$dir"
id=$("$runtime" run --rm -d --network host --user 1883:1883 \
    -v "$dir:/probe:ro,Z" -w /probe --entrypoint mosquitto \
    docker.io/library/eclipse-mosquitto:2.0.22 -c mosquitto.conf)
trap '"$runtime" stop -t 2 "$id" >/dev/null || true; rm -rf "$dir"' EXIT
for attempt in {1..50}; do
    if (echo >/dev/tcp/127.0.0.1/18883) 2>/dev/null; then break; fi
    sleep 0.1
done
"$runtime" exec "$id" true
./gradlew check -PmqttBroker
