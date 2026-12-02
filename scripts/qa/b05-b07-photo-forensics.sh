#!/usr/bin/env bash
# B05-B07 正文照片取证：在固定 API 隔离宿主上运行合成分支的仪器用例。
# 只读取隔离账号与合成图片；不接触生产库。
set -uo pipefail

CLASSES="${PHOTO_TEST_CLASSES:-com.pim.app.notes.NativeNotePhotoForensicsTest#editedCopiedPhotoUploadsOneOriginalAndReadsBackTwoBlocks,com.pim.app.notes.NativeNotePhotoForensicsTest#cloudRestoreRebuildsDerivedFromOriginalRecipe,com.pim.app.notes.NativeNotePhotoActionsTest}"

adb reverse "tcp:${QA_PORT}" "tcp:${QA_PORT}"
echo "QA base: ${QA_BASE} port: ${QA_PORT}"
adb reverse --list

./gradlew :app:connectedDebugAndroidTest --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=${CLASSES}" \
  "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaApi=${QA_BASE}" \
  "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaProfile=phone" \
  2>&1 | tee gradle-connected.log
GRADLE_EXIT=${PIPESTATUS[0]}
echo "gradle-exit=${GRADLE_EXIT}"

mkdir -p app/build/outputs/qa
if adb exec-out run-as com.pim.app tar -C files -cf - native-note-photo-forensics \
  > app/build/outputs/qa/photo-screenshots.tar.tmp; then
  mv app/build/outputs/qa/photo-screenshots.tar.tmp app/build/outputs/qa/photo-screenshots.tar
else
  rm -f app/build/outputs/qa/photo-screenshots.tar.tmp
fi
{
  adb shell getprop ro.build.version.sdk
  adb shell getprop ro.product.cpu.abi
  adb shell getprop ro.product.model
} > app/build/outputs/qa/device.txt
adb shell dumpsys activity activities > app/build/outputs/qa/activities.txt || true
curl -s "http://127.0.0.1:${QA_PORT}/__qa/summary" > app/build/outputs/qa/summary-qa.json || true

exit "${GRADLE_EXIT}"
