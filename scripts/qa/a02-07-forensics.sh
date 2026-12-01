#!/usr/bin/env bash
# A02-07 专用取证：在固定 API 隔离宿主上运行仪器用例，并在模拟器退出前取证。
# 模拟器 runner 会把 script 按行交给 sh，因此这里保留完整脚本与真实退出码。
set -uo pipefail

CLASSES="com.pim.app.notes.NativeNoteUploadTest#heldCompletionForOlderVersionLeavesNewerDraftPending,com.pim.app.notes.NativeNoteUploadTest#recoverableFailureShowsReasonAndInPlaceRetry,com.pim.app.notes.NativeNoteUploadTest#pausedFailureResumesSameJobAndVersionAndReadsBackCurrent,com.pim.app.notes.NativeNoteUploadTest#processedRecordingAdvancesOnlyTheTwoTaskClocks"

adb reverse "tcp:${QA_PORT}" "tcp:${QA_PORT}"
echo "QA base: ${QA_BASE} port: ${QA_PORT}"
echo "QA model base: ${QA_MODEL_URL:-<unset>}"
adb reverse --list

./gradlew :app:connectedDebugAndroidTest --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=${CLASSES}" \
  "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaApi=${QA_BASE}" \
  "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaModelUrl=${QA_MODEL_URL:-}" \
  2>&1 | tee gradle-connected.log
GRADLE_EXIT=${PIPESTATUS[0]}
echo "gradle-exit=${GRADLE_EXIT}"

mkdir -p app/build/outputs/qa
if adb exec-out run-as com.pim.app tar -C files -cf - native-note-upload-qa \
  > app/build/outputs/qa/screenshots.tar.tmp; then
  mv app/build/outputs/qa/screenshots.tar.tmp app/build/outputs/qa/screenshots.tar
else
  rm -f app/build/outputs/qa/screenshots.tar.tmp
fi
{
  adb shell getprop ro.build.version.sdk
  adb shell getprop ro.product.cpu.abi
  adb shell getprop ro.product.model
} > app/build/outputs/qa/device.txt
adb shell dumpsys activity activities > app/build/outputs/qa/activities.txt || true
curl -s "http://127.0.0.1:${QA_PORT}/__qa/summary" > app/build/outputs/qa/summary-qa.json || true

exit "${GRADLE_EXIT}"
