#!/usr/bin/env bash
set -euo pipefail
cd -- "$(dirname -- "$0")"
mkdir -p lib
file=lib/org.eclipse.paho.client.mqttv3-1.2.5.jar
curl --fail --location --connect-timeout 15 --max-time 120 'https://repo.maven.apache.org/maven2/org/eclipse/paho/org.eclipse.paho.client.mqttv3/1.2.5/org.eclipse.paho.client.mqttv3-1.2.5.jar' -o "$file.tmp"
echo '59914287adac506a28d5e8172eed262a22605f3df4d426b9d92f41dae2448185  lib/org.eclipse.paho.client.mqttv3-1.2.5.jar.tmp' | sha256sum --check
mv "$file.tmp" "$file"
