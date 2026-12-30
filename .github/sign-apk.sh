#!/usr/bin/env bash
set -euo pipefail
umask 077
module=$1
output="$RUNNER_TEMP/$2"
keystore="$RUNNER_TEMP/icongen-release.keystore"
trap 'rm -f "$keystore"' EXIT
printf '%s' "${ICONGEN_KEYSTORE_BASE64:?}" | base64 --decode > "$keystore"
signer="$ANDROID_HOME/build-tools/36.0.0/apksigner"
"$signer" sign \
  --ks "$keystore" \
  --ks-key-alias "${ICONGEN_KEY_ALIAS:?}" \
  --ks-pass env:ICONGEN_KEYSTORE_PASSWORD \
  --key-pass env:ICONGEN_KEY_PASSWORD \
  --out "$output" \
  "$module/build/outputs/apk/release/$module-release-unsigned.apk"
"$signer" verify --verbose --print-certs "$output"
