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
# connectedDebugAndroidTest uninstalls the app after the run, so run-as usually fails.
# Validate the stream before publishing; never upload a tar that only contains a
# run-as error string. The instrumentation archives its verified redacted log rows
# through /__qa/device-log, which is captured in summary.json.
archive_app_dir() {
  local source_dir="$1" target="$2"
  if adb exec-out run-as com.pim.app tar -C files -cf - "$source_dir" > "${target}.tmp" 2>/dev/null \
    && tar -tf "${target}.tmp" >/dev/null 2>&1; then
    mv "${target}.tmp" "$target"
  else
    rm -f "${target}.tmp"
  fi
}
archive_app_dir native-note-upload-qa app/build/outputs/qa/screenshots.tar
archive_app_dir logs app/build/outputs/qa/app-logs.tar
{
  adb shell getprop ro.build.version.sdk
  adb shell getprop ro.product.cpu.abi
  adb shell getprop ro.product.model
} > app/build/outputs/qa/device.txt
adb shell dumpsys activity activities > app/build/outputs/qa/activities.txt || true
curl -s "http://127.0.0.1:${QA_PORT}/__qa/summary" > app/build/outputs/qa/summary-qa.json || true

exit "${GRADLE_EXIT}"
