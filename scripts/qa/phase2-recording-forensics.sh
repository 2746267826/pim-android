#!/usr/bin/env bash
# A01/C22 续验：固定 API 隔离宿主 + 两阶段真实进程终止恢复。
# 模拟器 runner 会把 script 按行交给 sh，因此这里保留完整脚本并在函数内执行。
set -uo pipefail

QA_RESULTS="app/build/outputs/qa"
FAIL=0
mkdir -p "$QA_RESULTS"

adb reverse "tcp:${QA_PORT}" "tcp:${QA_PORT}" || true
adb reverse --list || true
echo "QA base: ${QA_BASE} port: ${QA_PORT}"

copy_results() {
  local name="$1"
  local target="$QA_RESULTS/results-$name"
  mkdir -p "$target"
  if [ -d app/build/outputs/androidTest-results/connected/debug ]; then
    cp -R app/build/outputs/androidTest-results/connected/debug/. "$target/" 2>/dev/null || true
  fi
  if [ -f "app/build/outputs/androidTest-results/connected/debug/TEST-emulator-5554 - 14-_app-.xml" ]; then
    cp "app/build/outputs/androidTest-results/connected/debug/TEST-emulator-5554 - 14-_app-.xml" \
      "$target/TEST-emulator-5554-14-app.xml" || true
  fi
}

run_phase() {
  local name="$1"
  local class="$2"
  local phase="${3:-}"
  local args=(
    "-Pandroid.testInstrumentationRunnerArguments.class=${class}"
    "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaApi=${QA_BASE}"
  )
  if [ -n "$phase" ]; then
    args+=("-Pandroid.testInstrumentationRunnerArguments.phase2C22Phase=${phase}")
  fi
  echo "=== $name: $class phase=${phase:-none} ==="
  ./gradlew :app:connectedDebugAndroidTest --no-daemon "${args[@]}" \
    2>&1 | tee "$QA_RESULTS/gradle-$name.log"
  local exit_code=${PIPESTATUS[0]}
  copy_results "$name"
  echo "=== $name gradle-exit=${exit_code} ==="
  [ "$exit_code" -eq 0 ] || FAIL=1
  return 0
}

run_phase a01 com.pim.app.notes.NativeNoteA01OfflineReadbackTest

run_phase c22-seed \
  'com.pim.app.notes.NativeNoteC22ProcessDeathTest#seedRecordingThenLeaveItActiveForARealForceStop' seed

MARKER=/sdcard/Android/data/com.pim.app/files/phase2-c22/process-death.json
if adb pull "$MARKER" "$QA_RESULTS/process-death-seed.json" >/dev/null 2>&1; then
  cat "$QA_RESULTS/process-death-seed.json"
else
  echo "missing process-death seed marker at $MARKER"
  FAIL=1
fi

PID_BEFORE=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r')
echo "pid-before-force-stop=${PID_BEFORE:-<empty>}"
{
  echo "pid-before-force-stop=${PID_BEFORE:-<empty>}"
  adb shell dumpsys activity processes 2>/dev/null | grep -E 'com\.pim\.app|pid=' | head -20 || true
} > "$QA_RESULTS/process-before.txt"

adb shell am force-stop com.pim.app
sleep 2
PID_AFTER=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r')
echo "pid-after-force-stop=${PID_AFTER:-<empty>}"
{
  echo "pid-after-force-stop=${PID_AFTER:-<empty>}"
  adb logcat -d -t 400 | grep -E 'Force stopping com\.pim\.app|am_proc_died|com\.pim\.app.*died' || true
} > "$QA_RESULTS/process-after.txt"
[ -z "$PID_AFTER" ] || FAIL=1

run_phase c22-recover \
  'com.pim.app.notes.NativeNoteC22ProcessDeathTest#realProcessStopRecoversTheSameNoteSessionAudioAndCanContinue' recover

if adb pull /sdcard/Android/data/com.pim.app/files/phase2-c22/recovered.json \
  "$QA_RESULTS/process-death-recovered.json" >/dev/null 2>&1; then
  cat "$QA_RESULTS/process-death-recovered.json"
else
  echo "missing recovered marker"
  FAIL=1
fi

adb logcat -d -v time > "$QA_RESULTS/logcat.txt" || true
{
  adb shell getprop ro.build.version.sdk
  adb shell getprop ro.product.cpu.abi
  adb shell getprop ro.product.model
  adb shell getprop ro.build.version.release
} > "$QA_RESULTS/device.txt"
adb shell dumpsys activity activities > "$QA_RESULTS/activities.txt" || true
curl -s "http://127.0.0.1:${QA_PORT}/__qa/summary" > "$QA_RESULTS/summary-qa.json" || true

exit "$FAIL"
