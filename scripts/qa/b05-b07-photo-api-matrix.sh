#!/usr/bin/env bash
# Evidence-only matrix: run the body-photo manifest durability cases on API 26-29.
set -uo pipefail

ROOT="${GITHUB_WORKSPACE:?}"
OUT="${ROOT}/qa-root"
mkdir -p "${OUT}"

adb shell getprop ro.build.version.sdk | tr -d '\r' > "${OUT}/device-api.txt"
adb shell getprop ro.build.version.release | tr -d '\r' >> "${OUT}/device-api.txt"
adb shell getprop ro.product.cpu.abi | tr -d '\r' >> "${OUT}/device-api.txt"
adb shell getprop ro.product.model | tr -d '\r' >> "${OUT}/device-api.txt"
{
  echo "androidCommit=$(git -C "${ROOT}" rev-parse HEAD)"
  echo "androidTree=$(git -C "${ROOT}" rev-parse 'HEAD^{tree}')"
  echo "apiLevel=${MATRIX_API:?}"
  echo "harnessCommit=$(git -C "${ROOT}/qa-harness" rev-parse HEAD)"
} > "${OUT}/checkout.txt"

cd "${ROOT}/src/client-android"
CLASSES="${MATRIX_TEST_CLASSES:-com.pim.app.notes.NativeNotePhotoActionsTest,com.pim.app.notes.NativeNoteManifestConcurrencyTest}"
./gradlew :app:connectedDebugAndroidTest --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=${CLASSES}" \
  2>&1 | tee "${OUT}/gradle-connected.log"
GRADLE_EXIT=${PIPESTATUS[0]}

mkdir -p "${OUT}/xml"
find app/build/outputs/androidTest-results/connected -name '*.xml' -type f \
  -exec cp {} "${OUT}/xml/" \; 2>/dev/null || true
adb exec-out run-as com.pim.app tar -C files -cf - native-note-photo-forensics \
  > "${OUT}/photo-evidence.tar.tmp" \
  && mv "${OUT}/photo-evidence.tar.tmp" "${OUT}/photo-evidence.tar" \
  || rm -f "${OUT}/photo-evidence.tar.tmp"
find "${OUT}" -type f -exec sha256sum {} \; | sort > "${OUT}/SHA256SUMS"
exit "${GRADLE_EXIT}"
