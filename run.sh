#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
: "${ZEBRA_SDK_LIB:?Set ZEBRA_SDK_LIB to the SDK lib directory}"
exec java --add-modules jdk.httpserver -cp "build/zebra-bridge.jar:$ZEBRA_SDK_LIB/*:lib/*" com.nova.zebra.Main "${1:-bridge.properties}"
