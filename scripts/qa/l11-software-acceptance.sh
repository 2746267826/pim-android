#!/usr/bin/env bash
# L11 software acceptance on an isolated emulator. This script is deliberately host-driven:
# `am force-stop` kills the instrumentation process, so the cold-start proof must span two
# separate `am instrument` runs rather than an Activity recreation.
set -uo pipefail

ROOT="$(cd "$(dirname "$0")/../.." && pwd)"
cd "$ROOT/src/client-android"

EVIDENCE="app/build/outputs/androidTest-results/l11-acceptance"
rm -rf "$EVIDENCE"
mkdir -p "$EVIDENCE"
FAIL=0

record() {
  echo "$*" | tee -a "$EVIDENCE/run.log"
}

pull_file() {
  local remote="$1"
  local local_path="$2"
  if ! adb shell run-as com.pim.app ls "$remote" >/dev/null 2>&1; then
    rm -f "$local_path"
    return 1
  fi
  if adb exec-out run-as com.pim.app cat "$remote" > "$local_path" 2>/dev/null && [ -s "$local_path" ]; then
    return 0
  fi
  rm -f "$local_path"
  return 1
}

pull_json() {
  local remote="$1"
  local local_path="$2"
  pull_file "$remote" "$local_path" || return 1
  if python3 -c 'import json,sys; json.load(open(sys.argv[1]))' "$local_path" >/dev/null 2>&1; then
    return 0
  fi
  rm -f "$local_path"
  return 1
}

pull_tree() {
  local remote="$1"
  local name="$2"
  local archive="$EVIDENCE/$name.tar"
  if ! adb shell run-as com.pim.app ls "files/$remote" >/dev/null 2>&1; then
    rm -f "$archive"
    return 1
  fi
  if adb exec-out run-as com.pim.app tar -C files -cf - "$remote" > "$archive" 2>/dev/null && [ -s "$archive" ]; then
    mkdir -p "$EVIDENCE/$name"
    if tar -xf "$archive" -C "$EVIDENCE/$name" 2>/dev/null; then
      rm -f "$archive"
      return 0
    fi
    return 1
  fi
  rm -f "$archive"
  return 1
}

run_instrument() {
  local name="$1"
  local class="$2"
  local phase="${3:-}"
  local output="$EVIDENCE/$name-instrument.txt"
  local args=(-w -r -e class "$class")
  if [ -n "$phase" ]; then
    args+=(-e l11ColdStartPhase "$phase")
  fi
  record "=== $name / $class / phase=${phase:-none} ==="
  adb shell am instrument "${args[@]}" com.pim.app.test/androidx.test.runner.AndroidJUnitRunner \
    > "$output" 2>&1
  local exit_code=$?
  cat "$output" | tee -a "$EVIDENCE/run.log"
  if [ "$exit_code" -eq 0 ] && grep -q 'OK (1 test)' "$output"; then
    record "$name PASS"
    return 0
  fi
  record "$name FAIL (exit=$exit_code)"
  FAIL=1
  return 1
}

start_seed_instrument() {
  local class="$1"
  local phase="$2"
  local output="$EVIDENCE/cold-start-seed-instrument.txt"
  record "=== cold-start-seed / $class / phase=$phase (background until host force-stop) ==="
  adb shell am instrument -w -r -e class "$class" -e l11ColdStartPhase "$phase" \
    com.pim.app.test/androidx.test.runner.AndroidJUnitRunner > "$output" 2>&1 &
  SEED_INSTRUMENT_PID=$!
}

{
  echo "head=$(git -C "$ROOT" rev-parse HEAD)"
  echo "branch=$(git -C "$ROOT" branch --show-current)"
  echo "worktree_status_begin"
  git -C "$ROOT" status --porcelain
  echo "worktree_status_end"
  echo "run_id=${GITHUB_RUN_ID:-local}"
  echo "run_attempt=${GITHUB_RUN_ATTEMPT:-local}"
  echo "started_utc=$(date -u +%FT%TZ)"
} > "$EVIDENCE/head.txt"

record "installing debug app and androidTest APKs"
APP_APK="app/build/outputs/apk/debug/app-debug.apk"
TEST_APK="app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk"
for apk in "$APP_APK" "$TEST_APK"; do
  if [ ! -f "$apk" ]; then
    record "missing APK $apk"
    exit 1
  fi
done
adb install -r -t "$APP_APK" > "$EVIDENCE/adb-install.txt" 2>&1 || {
  cat "$EVIDENCE/adb-install.txt" | tee -a "$EVIDENCE/run.log"
  record "install app FAIL"
  exit 1
}
adb install -r -t "$TEST_APK" >> "$EVIDENCE/adb-install.txt" 2>&1 || {
  cat "$EVIDENCE/adb-install.txt" | tee -a "$EVIDENCE/run.log"
  record "install androidTest FAIL"
  exit 1
}
cat "$EVIDENCE/adb-install.txt" | tee -a "$EVIDENCE/run.log"

adb shell pm clear com.pim.app >/dev/null 2>&1 || true
start_seed_instrument \
  'com.pim.app.L11ColdStartAcceptanceTest#seedDarkThroughTheFormalSettingsEntry' seed

SEED_MARKER="$EVIDENCE/cold-start-seed.json"
for _ in $(seq 1 120); do
  pull_json files/l11-acceptance/cold-start-seed.json "$SEED_MARKER" && break
  sleep 1
done
if [ ! -s "$SEED_MARKER" ]; then
  record "cold-start seed marker missing"
  FAIL=1
else
  record "cold-start seed: $(tr -d '\n' < "$SEED_MARKER")"
fi

PID_BEFORE=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
record "pid-before-force-stop=${PID_BEFORE:-<empty>}"
{
  echo "pid-before-force-stop=${PID_BEFORE:-<empty>}"
  adb shell dumpsys activity processes 2>/dev/null | grep -E 'com\.pim\.app|pid=' | head -20 || true
} > "$EVIDENCE/process-before-force-stop.txt"

adb shell am force-stop com.pim.app
for _ in $(seq 1 30); do
  kill -0 "$SEED_INSTRUMENT_PID" 2>/dev/null || break
  sleep 1
done
kill "$SEED_INSTRUMENT_PID" 2>/dev/null || true
wait "$SEED_INSTRUMENT_PID" 2>/dev/null || true
cat "$EVIDENCE/cold-start-seed-instrument.txt" >> "$EVIDENCE/run.log" 2>/dev/null || true
PID_AFTER=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
for _ in $(seq 1 15); do
  [ -z "$PID_AFTER" ] && break
  sleep 1
  PID_AFTER=$(adb shell pidof com.pim.app 2>/dev/null | tr -d '\r' | awk '{print $1}')
done
record "pid-after-force-stop=${PID_AFTER:-<empty>}"
{
  echo "pid-after-force-stop=${PID_AFTER:-<empty>}"
  adb logcat -d -t 500 | grep -E 'Force stopping com\.pim\.app|am_proc_died|com\.pim\.app.*died' || true
} > "$EVIDENCE/process-after-force-stop.txt"
if [ -z "$PID_BEFORE" ] || [ -n "$PID_AFTER" ]; then
  record "force-stop condition not met (before=${PID_BEFORE:-<empty>} after=${PID_AFTER:-<empty>})"
  FAIL=1
fi

run_instrument cold-start-recover \
  'com.pim.app.L11ColdStartAcceptanceTest#darkChoiceAndPureBlackSurfaceSurviveTheRealProcessStop' recover
RECOVERY_MARKER="$EVIDENCE/cold-start-recovery.json"
pull_json files/l11-acceptance/cold-start-recovery.json "$RECOVERY_MARKER" || true
if [ ! -s "$RECOVERY_MARKER" ]; then
  record "cold-start recovery marker missing"
  FAIL=1
else
  record "cold-start recovery: $(tr -d '\n' < "$RECOVERY_MARKER")"
  SEED_PID=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["seedPid"])' "$RECOVERY_MARKER" 2>/dev/null || true)
  RECOVERY_PID=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["recoveryPid"])' "$RECOVERY_MARKER" 2>/dev/null || true)
  if [ -z "$SEED_PID" ] || [ -z "$RECOVERY_PID" ] || [ "$SEED_PID" = "$RECOVERY_PID" ]; then
    record "cold-start PIDs are missing or unchanged seed=${SEED_PID:-?} recovery=${RECOVERY_PID:-?}"
    FAIL=1
  fi
fi
pull_tree l11-acceptance cold-start-evidence || { record "cold-start evidence tree missing"; FAIL=1; }

adb shell pm clear com.pim.app >/dev/null 2>&1 || true
run_instrument ink-png-export \
  'com.pim.app.notes.L11InkPngExportAcceptanceTest#formalInkActionExportsExactlyOnePngWithWhitePaperAndTwoStrokeColors'
pull_json files/l11-acceptance/ink-export-evidence.json "$EVIDENCE/ink-export-evidence.json" || {
  record "ink export evidence missing"
  FAIL=1
}
pull_tree l11-export-test ink-export-files || { record "ink export files missing"; FAIL=1; }
if [ -d "$EVIDENCE/ink-export-files/l11-export-test" ]; then
  INK_COUNT=$(find "$EVIDENCE/ink-export-files/l11-export-test" -maxdepth 1 -type f | wc -l | tr -d ' ')
  record "ink exported file count=$INK_COUNT"
  [ "$INK_COUNT" = "1" ] || FAIL=1
fi

adb shell pm clear com.pim.app >/dev/null 2>&1 || true
run_instrument ink-png-recreate \
  'com.pim.app.notes.L11InkPngExportAcceptanceTest#delayedPickerResultAfterActivityRecreateStillExportsOriginalInkPng'
pull_json files/l11-acceptance/ink-export-recreate-evidence.json "$EVIDENCE/ink-export-recreate-evidence.json" || {
  record "ink recreate export evidence missing"
  FAIL=1
}
pull_tree l11-export-test ink-recreate-files || { record "ink recreate export files missing"; FAIL=1; }
if [ -d "$EVIDENCE/ink-recreate-files/l11-export-test" ]; then
  INK_RECREATE_COUNT=$(find "$EVIDENCE/ink-recreate-files/l11-export-test" -maxdepth 1 -type f | wc -l | tr -d ' ')
  record "ink recreate exported file count=$INK_RECREATE_COUNT"
  [ "$INK_RECREATE_COUNT" = "1" ] || FAIL=1
fi

adb shell pm clear com.pim.app >/dev/null 2>&1 || true
run_instrument ink-png-write-failure \
  'com.pim.app.notes.L11InkPngExportAcceptanceTest#formalInkExportWriteFailureDeletesPickerCreatedEmptyDocumentViaDocumentsContract'
pull_json files/l11-acceptance/ink-export-write-failure-evidence.json "$EVIDENCE/ink-export-write-failure-evidence.json" || {
  record "ink write-failure cleanup evidence missing"
  FAIL=1
}
pull_tree l11-export-test ink-write-failure-files || { record "ink write-failure files missing"; FAIL=1; }
if [ -d "$EVIDENCE/ink-write-failure-files/l11-export-test" ]; then
  INK_FAILURE_COUNT=$(find "$EVIDENCE/ink-write-failure-files/l11-export-test" -maxdepth 1 -name 'PIM-ink-*.png' -type f | wc -l | tr -d ' ')
  record "ink write-failure remaining PIM-ink png count=$INK_FAILURE_COUNT (expected 0)"
  [ "$INK_FAILURE_COUNT" = "0" ] || FAIL=1
fi

adb shell pm clear com.pim.app >/dev/null 2>&1 || true
run_instrument ink-png-marker-destroy \
  'com.pim.app.notes.L11InkPngExportAcceptanceTest#destroyedNotesActivityIsNotReachableFromProductionCallbackMarkerAfterExportDelivery'
pull_json files/l11-acceptance/ink-export-marker-destroy-evidence.json "$EVIDENCE/ink-export-marker-destroy-evidence.json" || {
  record "ink marker destroy evidence missing"
  FAIL=1
}
if [ -s "$EVIDENCE/ink-export-marker-destroy-evidence.json" ]; then
  if python3 -c 'import json,sys; d=json.load(open(sys.argv[1])); sys.exit(0 if d["callbackReceiverWasActivity"] and d["markerEmptyAfterDestroy"] and not d["destroyedInstanceReachable"] else 1)' "$EVIDENCE/ink-export-marker-destroy-evidence.json"; then
    record "ink marker destroy: receiver=activity, entry empty after destroy"
  else
    record "ink marker destroy evidence assertions failed"
    FAIL=1
  fi
fi

adb shell pm clear com.pim.app >/dev/null 2>&1 || true
run_instrument photo-theme-pixels \
  'com.pim.app.notes.L11PhotoThemePixelAcceptanceTest#photoPixelsStayExactWhenFollowSystemLightAndDarkSurroundingsChange'
pull_json files/l11-acceptance/photo-theme-evidence.json "$EVIDENCE/photo-theme-evidence.json" || {
  record "photo theme evidence missing"
  FAIL=1
}
pull_tree l11-acceptance/photo-theme photo-theme-images || { record "photo theme images missing"; FAIL=1; }

adb logcat -d -v time > "$EVIDENCE/logcat.txt" || true
{
  echo "sdk=$(adb shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "release=$(adb shell getprop ro.build.version.release | tr -d '\r')"
  echo "abi=$(adb shell getprop ro.product.cpu.abi | tr -d '\r')"
  echo "model=$(adb shell getprop ro.product.model | tr -d '\r')"
  echo "finished_utc=$(date -u +%FT%TZ)"
} > "$EVIDENCE/device.txt"
adb shell dumpsys activity activities > "$EVIDENCE/activities.txt" 2>/dev/null || true

if [ "$FAIL" -ne 0 ]; then
  record "L11 acceptance FAIL"
else
  record "L11 acceptance PASS"
fi
exit "$FAIL"
