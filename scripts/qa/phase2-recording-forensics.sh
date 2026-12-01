#!/usr/bin/env bash
# A01/C03/C15/C22 续验：在固定 API 的隔离回环宿主上运行正常入口仪器用例，
# 并在模拟器退出前取证。模拟器 runner 按行调度 script，因此这里保留完整脚本。
set -uo pipefail

CLASSES="com.pim.app.notes.NativeNoteA01OfflineReadbackTest"

adb reverse "tcp:${QA_PORT}" "tcp:${QA_PORT}"
echo "QA base: ${QA_BASE} port: ${QA_PORT}"
adb reverse --list

./gradlew :app:connectedDebugAndroidTest --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=${CLASSES}" \
  "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaApi=${QA_BASE}" \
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
if adb pull /sdcard/Android/data/com.pim.app/files/native-note-upload-qa \
  app/build/outputs/qa/external-screenshots >/dev/null 2>&1; then
  echo "external screenshots collected"
fi
{
  adb shell getprop ro.build.version.sdk
  adb shell getprop ro.product.cpu.abi
  adb shell getprop ro.product.model
  adb shell getprop ro.build.version.release
} > app/build/outputs/qa/device.txt
adb shell dumpsys activity activities > app/build/outputs/qa/activities.txt || true
curl -s "http://127.0.0.1:${QA_PORT}/__qa/summary" > app/build/outputs/qa/summary-qa.json || true

exit "${GRADLE_EXIT}"
