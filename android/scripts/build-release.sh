#!/usr/bin/env bash
# Build Kinclude's release APK, signed with the release key. Every public
# build must use this key: Android and Zapstore accept an update only from
# the key that signed the first install.
#   KINCLUDE_RELEASE_KS   keystore (default ~/.kinclude-release/kinclude-release.jks)
#   password from         $KINCLUDE_RELEASE_KS.pass
set -euo pipefail
cd "$(dirname "$0")/.."
KS=${KINCLUDE_RELEASE_KS:-$HOME/.kinclude-release/kinclude-release.jks}
VERSION=$(sed -n 's/.*versionName = "\(.*\)".*/\1/p' app/build.gradle.kts)
KINCLUDE_TEST_KS="$KS" exec scripts/build-family-test.sh "${1:-../kinclude-$VERSION.apk}"
