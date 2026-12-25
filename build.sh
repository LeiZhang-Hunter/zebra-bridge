#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
: "${ZEBRA_SDK_LIB:?Set ZEBRA_SDK_LIB to the SDK lib directory}"
for dependency in ZSDK_API.jar jackson-annotations-2.17.0.jar jackson-core-2.17.0.jar jackson-databind-2.17.0.jar; do
    test -f "$ZEBRA_SDK_LIB/$dependency" || { echo "Missing dependency: $dependency" >&2; exit 1; }
done
test -f lib/org.eclipse.paho.client.mqttv3-1.2.5.jar || { echo 'Run ./fetch-dependencies.sh first' >&2; exit 1; }
mkdir -p build/classes
javac --release 17 --add-modules jdk.httpserver -cp "$ZEBRA_SDK_LIB/*:lib/*" -d build/classes src/main/java/com/nova/zebra/*.java
cp -R src/main/resources/. build/classes/
jar --create --file build/zebra-bridge.jar --main-class com.nova.zebra.Main -C build/classes .
echo 'Built build/zebra-bridge.jar'
