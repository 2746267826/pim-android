#!/usr/bin/env bash
# A04 真实搜索取证：固定 Test API + 正式 Android 页面。
# 模拟器 runner 会按行交给 sh，因此保留完整脚本和真实退出码。
set -uo pipefail

CLASSES="${A04_TEST_CLASSES:-com.pim.app.notes.A04SearchIsolatedAcceptanceTest}"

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
if adb exec-out run-as com.pim.app tar -C files -cf - logs \
  > app/build/outputs/qa/app-logs.tar.tmp; then
  mv app/build/outputs/qa/app-logs.tar.tmp app/build/outputs/qa/app-logs.tar
else
  rm -f app/build/outputs/qa/app-logs.tar.tmp
fi
{
  adb shell getprop ro.build.version.sdk
  adb shell getprop ro.product.cpu.abi
  adb shell getprop ro.product.model
} > app/build/outputs/qa/device.txt
adb shell dumpsys activity activities > app/build/outputs/qa/activities.txt || true
curl -s "http://127.0.0.1:${QA_PORT}/__qa/summary" > app/build/outputs/qa/summary-qa.json || true

exit "${GRADLE_EXIT}"
