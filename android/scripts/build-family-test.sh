#!/usr/bin/env bash
# Build a release APK and sign it with the family-test key, so updates
# install over earlier test builds without losing data.
#   KINCLUDE_TEST_KS   keystore (default ~/.android/kinclude-test.jks)
#   password from      $KINCLUDE_TEST_KS.pass
set -euo pipefail
cd "$(dirname "$0")/.."
KS=${KINCLUDE_TEST_KS:-$HOME/.android/kinclude-test.jks}
SDK=${ANDROID_HOME:-$HOME/Android/Sdk}
BT=$(ls -d "$SDK"/build-tools/* | sort -V | tail -1)
./gradlew -q :app:assembleRelease ${KINCLUDE_GRADLE_ARGS:-}
VERSION=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
OUT=${1:-../kinclude-$VERSION-familytest.apk}
TMP=$(mktemp -d); trap 'rm -rf "$TMP"' EXIT
"$BT/zipalign" -f -p 4 app/build/outputs/apk/release/app-release-unsigned.apk "$TMP/aligned.apk"
"$BT/apksigner" sign --ks "$KS" --ks-pass "file:$KS.pass" --out "$OUT" "$TMP/aligned.apk"
rm -f "$OUT.idsig"
"$BT/apksigner" verify "$OUT"
echo "$OUT"
