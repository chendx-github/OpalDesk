#!/usr/bin/env bash
# Verify official mode with an ephemeral key. Never publish these test artifacts.
set -euo pipefail
cd "$(dirname "$0")/.."
TMP="$(mktemp -d)"
trap 'rm -rf "$TMP"' EXIT
umask 077
openssl ecparam -name prime256v1 -genkey -noout -out "$TMP/test-key.pem"
export ORG_GRADLE_PROJECT_officialPluginPublicKey
ORG_GRADLE_PROJECT_officialPluginPublicKey="$(openssl pkey -in "$TMP/test-key.pem" -pubout -outform DER | openssl base64 -A)"
TASKS=(:bridge:test :bridge:testGameStreamEnetNative :bridge:dexBridgeJar :bridge:stageMoonlightPluginPayload :bridge:stageIpv6PluginPayload)
HELPER_ARGS=()
case "${1:-}" in
  "") TASKS+=(:helper:testDebugUnitTest :helper:assembleDebug)
      HELPER_ARGS=(--helper helper/build/outputs/apk/debug/helper-debug.apk) ;;
  --bridge-only) echo "Verifying plugin payloads and daemon only (Helper excluded)" ;;
  *) echo "Usage: $0 [--bridge-only]" >&2; exit 2 ;;
esac
bash scripts/verify-android.sh -PofficialPluginMode=official "${TASKS[@]}"
python3 scripts/package-official-plugin.py --id moonlight --version-name 1.0.0 --abi arm64-v8a \
  --dex bridge/build/plugins/moonlight/plugin.dex --native bridge/build/plugins/moonlight/libopal_enet.so \
  --key "$TMP/test-key.pem" --output "$TMP/moonlight.oplugin"
python3 scripts/package-official-plugin.py --id ipv6 --version-name 1.0.0 --abi any \
  --dex bridge/build/plugins/ipv6/plugin.dex --key "$TMP/test-key.pem" --output "$TMP/ipv6.oplugin"
openssl pkey -in "$TMP/test-key.pem" -pubout -out "$TMP/test-public.pem"
python3 scripts/verify-official-plugin-artifacts.py --core bridge/build/libs/opaldesk.jar \
  --moonlight "$TMP/moonlight.oplugin" --ipv6 "$TMP/ipv6.oplugin" --key "$TMP/test-public.pem" "${HELPER_ARGS[@]}"
