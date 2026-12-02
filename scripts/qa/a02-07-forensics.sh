#!/usr/bin/env bash
# A01/C22 续验：固定 API 隔离宿主 + 两阶段真实进程终止恢复。
# Gradle connectedAndroidTest 结束时会卸载 APK，因此 C22 两阶段改用 installDebug + am instrument。
set -uo pipefail

QA_RESULTS="app/build/outputs/qa"
FAIL=0
mkdir -p "$QA_RESULTS"

adb reverse "tcp:${QA_PORT}" "tcp:${QA_PORT}" || true
adb reverse --list || true
echo "QA base: ${QA_BASE} port: ${QA_PORT}"

# The cached AVD snapshot can keep APKs signed by a previous runner's debug keystore.
# Remove both packages before each install so a fresh debug keystore does not fail with
# INSTALL_FAILED_UPDATE_INCOMPATIBLE.
reset_packages() {
  adb uninstall com.pim.app.test >/dev/null 2>&1 || true
  adb uninstall com.pim.app >/dev/null 2>&1 || true
}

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

run_gradle_phase() {
  local name="$1"
  local class="$2"
  echo "=== $name: $class ==="
  ./gradlew :app:connectedDebugAndroidTest --no-daemon \
    "-Pandroid.testInstrumentationRunnerArguments.class=${class}" \
    "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaApi=${QA_BASE}" \
    2>&1 | tee "$QA_RESULTS/gradle-$name.log"
  local exit_code=${PIPESTATUS[0]}
  copy_results "$name"
  echo "=== $name gradle-exit=${exit_code} ==="
  [ "$exit_code" -eq 0 ] || FAIL=1
  return 0
}

write_instrument_xml() {
  local name="$1"
  local class="$2"
  local output="$3"
  local passed="$4"
  local target="$QA_RESULTS/results-$name"
  mkdir -p "$target"
  python3 - "$name" "$class" "$output" "$passed" "$target/$name.xml" <<'PY'
import sys, xml.etree.ElementTree as ET
name, cls, output, passed, target = sys.argv[1:6]
text = open(output, encoding="utf-8", errors="replace").read()
suite = ET.Element("testsuite", name=cls, tests="1", failures="0" if passed == "1" else "1",
                   errors="0", skipped="0", hostname="localhost")
case = ET.SubElement(suite, "testcase", classname=cls.rsplit("#", 1)[0],
                     name=cls.rsplit("#", 1)[-1], time="0")
if passed != "1":
    failure = ET.SubElement(case, "failure", message="am instrument did not report success")
    failure.text = text
ET.ElementTree(suite).write(target, encoding="utf-8", xml_declaration=True)
PY
}

reset_packages
run_gradle_phase a01 com.pim.app.notes.NativeNoteA01OfflineReadbackTest

# C13 needs the app-private clock marker after the run. Gradle connectedAndroidTest removes
# the APKs (and no_backup) when it finishes, so install and drive the runner directly here.
echo "=== install app and test APKs for C13 ==="
reset_packages
./gradlew :app:installDebug :app:installDebugAndroidTest --no-daemon \
  > "$QA_RESULTS/gradle-c13-install.log" 2>&1
C13_INSTALL_EXIT=$?
tail -40 "$QA_RESULTS/gradle-c13-install.log" || true
echo "c13-install-exit=$C13_INSTALL_EXIT"
[ "$C13_INSTALL_EXIT" -eq 0 ] || FAIL=1
adb shell pm clear com.pim.app || true

C13_CLASS='com.pim.app.notes.NativeNoteC13SavedRecordingContinueTest#savedRecordingContinuedAndSavedAgainTakesTheSecondSaveClock'
C13_OUT="$QA_RESULTS/c13-instrument.txt"
adb shell am instrument -w -r \
  -e class "$C13_CLASS" -e nativeNotesQaApi "$QA_BASE" \
  com.pim.app.test/androidx.test.runner.AndroidJUnitRunner \
  > "$C13_OUT" 2>&1
C13_EXIT=$?
if adb exec-out run-as com.pim.app cat no_backup/phase2-c13/clock.json \
  > "$QA_RESULTS/c13-clock.json" 2>/dev/null &&
  [ -s "$QA_RESULTS/c13-clock.json" ]; then
  cat "$QA_RESULTS/c13-clock.json"
else
  echo "missing C13 clock marker"
  FAIL=1
fi
if [ "$C13_EXIT" -eq 0 ] && grep -q 'OK (1 test)' "$C13_OUT"; then
  C13_PASS=1
else
  C13_PASS=0
  FAIL=1
fi
write_instrument_xml c13 "$C13_CLASS" "$C13_OUT" "$C13_PASS"

echo "=== install app and test APKs for two-phase C22 ==="
reset_packages
./gradlew :app:installDebug :app:installDebugAndroidTest --no-daemon \
  > "$QA_RESULTS/gradle-c22-install.log" 2>&1
INSTALL_EXIT=$?
tail -40 "$QA_RESULTS/gradle-c22-install.log" || true
echo "install-exit=${INSTALL_EXIT}"
[ "$INSTALL_EXIT" -eq 0 ] || FAIL=1
adb shell pm clear com.pim.app || true

SEED_CLASS='com.pim.app.notes.NativeNoteC22ProcessDeathTest#seedRecordingThenLeaveItActiveForARealForceStop'
RECOVER_CLASS='com.pim.app.notes.NativeNoteC22ProcessDeathTest#realProcessStopRecoversTheSameNoteSessionAudioAndCanContinue'
SEED_OUT="$QA_RESULTS/c22-seed-instrument.txt"
RECOVER_OUT="$QA_RESULTS/c22-recovery-instrument.txt"

adb shell am instrument -w -r \
  -e class "$SEED_CLASS" -e phase2C22Phase seed \
  com.pim.app.test/androidx.test.runner.AndroidJUnitRunner \
  > "$SEED_OUT" 2>&1 &
SEED_HOST_PID=$!

SEED_OK=0
for i in $(seq 1 90); do
  if adb exec-out run-as com.pim.app cat no_backup/phase2-c22/process-death.json \
    > "$QA_RESULTS/process-death-seed.json" 2>/dev/null &&
    head -c 1 "$QA_RESULTS/process-death-seed.json" | grep -q '{'; then
    SEED_OK=1
    break
  fi
  sleep 1
done

PID_BEFORE=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
echo "pid-before-force-stop=${PID_BEFORE:-<empty>}"
{
  echo "pid-before-force-stop=${PID_BEFORE:-<empty>}"
  adb shell dumpsys activity processes 2>/dev/null | grep -E 'com\.pim\.app|pid=' | head -20 || true
} > "$QA_RESULTS/process-before.txt"

adb shell am force-stop com.pim.app
PID_AFTER=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
for i in $(seq 1 10); do
  [ -z "$PID_AFTER" ] && break
  sleep 1
  PID_AFTER=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
done
echo "pid-after-force-stop=${PID_AFTER:-<empty>}"
{
  echo "pid-after-force-stop=${PID_AFTER:-<empty>}"
  adb logcat -d -t 400 | grep -E 'Force stopping com\.pim\.app|am_proc_died|com\.pim\.app.*died' || true
} > "$QA_RESULTS/process-after.txt"
for i in $(seq 1 30); do
  kill -0 "$SEED_HOST_PID" 2>/dev/null || break
  sleep 1
done
kill "$SEED_HOST_PID" 2>/dev/null || true
wait "$SEED_HOST_PID" 2>/dev/null || true

if [ "$SEED_OK" -ne 1 ] || [ -z "$PID_BEFORE" ] || [ -n "$PID_AFTER" ]; then
  echo "C22 seed/force-stop conditions were not met (seed=$SEED_OK pid-before=${PID_BEFORE:-<empty>} pid-after=${PID_AFTER:-<empty>})"
  FAIL=1
  SEED_PASS=0
else
  SEED_PASS=1
fi
write_instrument_xml c22-seed "$SEED_CLASS" "$SEED_OUT" "$SEED_PASS"

adb shell am instrument -w -r \
  -e class "$RECOVER_CLASS" -e phase2C22Phase recover \
  com.pim.app.test/androidx.test.runner.AndroidJUnitRunner \
  > "$RECOVER_OUT" 2>&1
RECOVER_EXIT=$?
if adb exec-out run-as com.pim.app cat no_backup/phase2-c22/recovered.json \
  > "$QA_RESULTS/process-death-recovered.json" 2>/dev/null &&
  [ -s "$QA_RESULTS/process-death-recovered.json" ]; then
  cat "$QA_RESULTS/process-death-recovered.json"
else
  echo "missing recovered marker"
  FAIL=1
fi
if [ "$RECOVER_EXIT" -eq 0 ] && grep -q 'OK (1 test)' "$RECOVER_OUT"; then
  RECOVER_PASS=1
else
  RECOVER_PASS=0
  FAIL=1
fi
write_instrument_xml c22-recover "$RECOVER_CLASS" "$RECOVER_OUT" "$RECOVER_PASS"

echo "=== install app and test APKs for saved-original C22 ==="
reset_packages
./gradlew :app:installDebug :app:installDebugAndroidTest --no-daemon \
  > "$QA_RESULTS/gradle-c22-saved-install.log" 2>&1
SAVED_INSTALL_EXIT=$?
tail -40 "$QA_RESULTS/gradle-c22-saved-install.log" || true
echo "saved-install-exit=$SAVED_INSTALL_EXIT"
[ "$SAVED_INSTALL_EXIT" -eq 0 ] || FAIL=1
adb shell pm clear com.pim.app || true

SAVED_SEED_CLASS='com.pim.app.notes.NativeNoteC22ProcessDeathTest#seedSavedOriginalThenContinueForARealForceStop'
SAVED_RECOVER_CLASS='com.pim.app.notes.NativeNoteC22ProcessDeathTest#recoverSavedOriginalAfterProcessStopAndContinueSameSession'
SAVED_SEED_OUT="$QA_RESULTS/c22-saved-seed-instrument.txt"
SAVED_RECOVER_OUT="$QA_RESULTS/c22-saved-recover-instrument.txt"
SAVED_SEED_MARKER="$QA_RESULTS/saved-seed.json"
SAVED_RECOVERED_MARKER="$QA_RESULTS/saved-recovered.json"

adb shell am instrument -w -r \
  -e class "$SAVED_SEED_CLASS" -e phase2C22Phase seed-saved \
  com.pim.app.test/androidx.test.runner.AndroidJUnitRunner \
  > "$SAVED_SEED_OUT" 2>&1 &
SAVED_SEED_HOST_PID=$!

SAVED_SEED_OK=0
for i in $(seq 1 120); do
  if adb exec-out run-as com.pim.app cat no_backup/phase2-c22/saved-seed.json \
    > "$SAVED_SEED_MARKER" 2>/dev/null &&
    head -c 1 "$SAVED_SEED_MARKER" | grep -q '{'; then
    SAVED_SEED_OK=1
    break
  fi
  sleep 1
done

SAVED_PID_BEFORE=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
echo "saved-pid-before-force-stop=${SAVED_PID_BEFORE:-<empty>}"
{
  echo "pid-before-force-stop=${SAVED_PID_BEFORE:-<empty>}"
  adb shell dumpsys activity processes 2>/dev/null | grep -E 'com\.pim\.app|pid=' | head -20 || true
} > "$QA_RESULTS/saved-process-before.txt"

adb shell am force-stop com.pim.app
SAVED_PID_AFTER=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
for i in $(seq 1 10); do
  [ -z "$SAVED_PID_AFTER" ] && break
  sleep 1
  SAVED_PID_AFTER=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
done
echo "saved-pid-after-force-stop=${SAVED_PID_AFTER:-<empty>}"
{
  echo "pid-after-force-stop=${SAVED_PID_AFTER:-<empty>}"
  adb logcat -d -t 400 | grep -E 'Force stopping com\.pim\.app|am_proc_died|com\.pim\.app.*died' || true
} > "$QA_RESULTS/saved-process-after.txt"
for i in $(seq 1 30); do
  kill -0 "$SAVED_SEED_HOST_PID" 2>/dev/null || break
  sleep 1
done
kill "$SAVED_SEED_HOST_PID" 2>/dev/null || true
wait "$SAVED_SEED_HOST_PID" 2>/dev/null || true

SAVED_SEED_CRASHED=0
grep -q 'Process crashed' "$SAVED_SEED_OUT" && SAVED_SEED_CRASHED=1
SAVED_SEED_ASSERTION_FAIL=0
grep -qE 'AssertionError|FAILURES!!!' "$SAVED_SEED_OUT" && SAVED_SEED_ASSERTION_FAIL=1

if [ "$SAVED_SEED_OK" -ne 1 ] || [ -z "$SAVED_PID_BEFORE" ] || [ -n "$SAVED_PID_AFTER" ] ||
  [ "$SAVED_SEED_CRASHED" -ne 1 ] || [ "$SAVED_SEED_ASSERTION_FAIL" -ne 0 ]; then
  echo "saved C22 seed/force-stop conditions were not met (seed=$SAVED_SEED_OK pid-before=${SAVED_PID_BEFORE:-<empty>} pid-after=${SAVED_PID_AFTER:-<empty>} crashed=$SAVED_SEED_CRASHED assertion-fail=$SAVED_SEED_ASSERTION_FAIL)"
  FAIL=1
  SAVED_SEED_PASS=0
else
  SAVED_SEED_PASS=1
fi
write_instrument_xml c22-saved-seed "$SAVED_SEED_CLASS" "$SAVED_SEED_OUT" "$SAVED_SEED_PASS"

adb shell am instrument -w -r \
  -e class "$SAVED_RECOVER_CLASS" -e phase2C22Phase recover-saved \
  com.pim.app.test/androidx.test.runner.AndroidJUnitRunner \
  > "$SAVED_RECOVER_OUT" 2>&1
SAVED_RECOVER_EXIT=$?
if adb exec-out run-as com.pim.app cat no_backup/phase2-c22/saved-recovered.json \
  > "$SAVED_RECOVERED_MARKER" 2>/dev/null &&
  [ -s "$SAVED_RECOVERED_MARKER" ]; then
  cat "$SAVED_RECOVERED_MARKER"
else
  echo "missing saved recovered marker"
  FAIL=1
fi
if [ "$SAVED_RECOVER_EXIT" -eq 0 ] && grep -q 'OK (1 test)' "$SAVED_RECOVER_OUT"; then
  SAVED_RECOVER_PASS=1
else
  SAVED_RECOVER_PASS=0
  FAIL=1
fi
write_instrument_xml c22-saved-recover "$SAVED_RECOVER_CLASS" "$SAVED_RECOVER_OUT" "$SAVED_RECOVER_PASS"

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
