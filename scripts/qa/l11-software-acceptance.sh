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
ADB_PROBE_TIMEOUT_SECONDS=10
ADB_COMMAND_TIMEOUT_SECONDS=30
INSTRUMENT_TIMEOUT_SECONDS=180

record() {
  echo "$*" | tee -a "$EVIDENCE/run.log"
}

adb_bounded() {
  local timeout_seconds="$1"
  shift
  timeout --signal=TERM --kill-after=5s "${timeout_seconds}s" adb "$@"
}

collect_stage_diagnostics() {
  local stage="$1"
  local output="$EVIDENCE/$stage-logcat.txt"
  record "$stage collecting the last 300 logcat lines"
  if ! adb_bounded 15 logcat -d -v time -t 300 > "$output" 2>&1; then
    record "$stage logcat collection failed or timed out"
  fi
}

stop_instrumentation() {
  local stage="$1"
  local package
  local failed=0
  for package in com.pim.app.test com.pim.app; do
    if ! adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell am force-stop "$package" >/dev/null 2>&1; then
      record "$stage cleanup force-stop failed or timed out for $package"
      failed=1
    fi
  done
  return "$failed"
}

clear_app_data() {
  local stage="$1"
  if ! adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell pm clear com.pim.app >/dev/null 2>&1; then
    record "$stage pm clear failed or timed out"
    FAIL=1
    return 1
  fi
  return 0
}

read_process_table() {
  adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell ps -A -o PID,NAME
}

process_table_contains_pid() {
  local process_table="$1"
  local pid="$2"
  printf '%s\n' "$process_table" | awk -v expected_pid="$pid" '$1 == expected_pid { found = 1 } END { exit !found }'
}

pull_file() {
  local remote="$1"
  local local_path="$2"
  if ! adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell run-as com.pim.app ls "$remote" >/dev/null 2>&1; then
    rm -f "$local_path"
    return 1
  fi
  if adb_bounded "$ADB_COMMAND_TIMEOUT_SECONDS" exec-out run-as com.pim.app cat "$remote" > "$local_path" 2>/dev/null && [ -s "$local_path" ]; then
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
  if ! adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell run-as com.pim.app ls "files/$remote" >/dev/null 2>&1; then
    rm -f "$archive"
    return 1
  fi
  if adb_bounded "$ADB_COMMAND_TIMEOUT_SECONDS" exec-out run-as com.pim.app tar -C files -cf - "$remote" > "$archive" 2>/dev/null && [ -s "$archive" ]; then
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
  adb_bounded "$INSTRUMENT_TIMEOUT_SECONDS" shell am instrument "${args[@]}" com.pim.app.test/androidx.test.runner.AndroidJUnitRunner \
    > "$output" 2>&1
  local exit_code=$?
  cat "$output" | tee -a "$EVIDENCE/run.log"
  if [ "$exit_code" -eq 0 ] && grep -q 'OK (1 test)' "$output"; then
    record "$name PASS"
    return 0
  fi
  record "$name FAIL (exit=$exit_code)"
  FAIL=1
  if [ "$exit_code" -eq 124 ] || [ "$exit_code" -eq 137 ]; then
    record "$name instrumentation command timed out after ${INSTRUMENT_TIMEOUT_SECONDS}s"
    collect_stage_diagnostics "$name"
    stop_instrumentation "$name"
  fi
  return 1
}

start_seed_instrument() {
  local class="$1"
  local phase="$2"
  local output="$EVIDENCE/cold-start-seed-instrument.txt"
  record "=== cold-start-seed / $class / phase=$phase (background until host force-stop) ==="
  adb_bounded 300 shell am instrument -w -r -e class "$class" -e l11ColdStartPhase "$phase" \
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
adb_bounded 120 install -r -t "$APP_APK" > "$EVIDENCE/adb-install.txt" 2>&1 || {
  cat "$EVIDENCE/adb-install.txt" | tee -a "$EVIDENCE/run.log"
  record "install app FAIL"
  exit 1
}
adb_bounded 120 install -r -t "$TEST_APK" >> "$EVIDENCE/adb-install.txt" 2>&1 || {
  cat "$EVIDENCE/adb-install.txt" | tee -a "$EVIDENCE/run.log"
  record "install androidTest FAIL"
  exit 1
}
cat "$EVIDENCE/adb-install.txt" | tee -a "$EVIDENCE/run.log"

SEED_MARKER="$EVIDENCE/cold-start-seed.json"
SEED_READY=0
SEED_STARTED=0
if clear_app_data cold-start-seed; then
  start_seed_instrument \
    'com.pim.app.L11ColdStartAcceptanceTest#seedDarkThroughTheFormalSettingsEntry' seed
  SEED_STARTED=1
  SEED_DEADLINE=$((SECONDS + 120))
  while [ "$SECONDS" -lt "$SEED_DEADLINE" ]; do
    pull_json files/l11-acceptance/cold-start-seed.json "$SEED_MARKER" && break
    if ! kill -0 "$SEED_INSTRUMENT_PID" 2>/dev/null; then
      record "cold-start seed instrumentation exited before writing its marker"
      break
    fi
    sleep 1
  done
  if [ -s "$SEED_MARKER" ]; then
    SEED_READY=1
    record "cold-start seed: $(tr -d '\n' < "$SEED_MARKER")"
  else
    record "cold-start seed marker missing"
    FAIL=1
    collect_stage_diagnostics cold-start-seed
  fi
else
  record "cold-start seed SKIPPED (app data could not be cleared)"
fi

if [ "$SEED_STARTED" -eq 1 ]; then
  PID_BEFORE=$(python3 -c 'import json,sys; print(json.load(open(sys.argv[1]))["pid"])' "$SEED_MARKER" 2>/dev/null || true)
  PID_BEFORE_VALID=1
  if [[ ! "$PID_BEFORE" =~ ^[0-9]+$ ]]; then
    PID_BEFORE=""
    PID_BEFORE_VALID=0
    record "cold-start seed marker did not contain a valid process PID"
    collect_stage_diagnostics cold-start-pid-before
    FAIL=1
    SEED_READY=0
  elif ! PROCESS_TABLE_BEFORE=$(read_process_table); then
    PID_BEFORE_VALID=0
    record "cold-start process-table query failed or timed out"
    collect_stage_diagnostics cold-start-pid-before
    FAIL=1
    SEED_READY=0
  elif ! process_table_contains_pid "$PROCESS_TABLE_BEFORE" "$PID_BEFORE"; then
    PID_BEFORE_VALID=0
    record "cold-start seed PID $PID_BEFORE was absent before force-stop"
    record "cold-start process table: $(tr '\n' ';' <<< "$PROCESS_TABLE_BEFORE")"
    FAIL=1
    SEED_READY=0
  fi
  record "pid-before-force-stop=${PID_BEFORE:-<empty>}"
  {
    echo "pid-before-force-stop=${PID_BEFORE:-<empty>}"
    adb_bounded "$ADB_COMMAND_TIMEOUT_SECONDS" shell dumpsys activity processes 2>/dev/null | grep -E 'com\.pim\.app|pid=' | head -20 || true
  } > "$EVIDENCE/process-before-force-stop.txt"

  if ! stop_instrumentation cold-start-seed; then
    record "cold-start host force-stop failed or timed out"
    FAIL=1
    SEED_READY=0
  fi
  # The bounded adb command normally exits when force-stop ends instrumentation. If adb itself
  # is unresponsive, its own 300-second timeout still bounds this wait and terminates the child.
  wait "$SEED_INSTRUMENT_PID" 2>/dev/null || true
  cat "$EVIDENCE/cold-start-seed-instrument.txt" >> "$EVIDENCE/run.log" 2>/dev/null || true

  PID_AFTER_VALID=1
  PID_AFTER="$PID_BEFORE"
  for _ in $(seq 1 15); do
    [ "$PID_AFTER_VALID" -eq 1 ] || break
    [ -z "$PID_AFTER" ] && break
    sleep 1
    if ! PROCESS_TABLE_AFTER=$(read_process_table); then
      PID_AFTER_VALID=0
      record "cold-start process-table query after force-stop failed or timed out"
      collect_stage_diagnostics cold-start-pid-after
      FAIL=1
      SEED_READY=0
      break
    fi
    if ! process_table_contains_pid "$PROCESS_TABLE_AFTER" "$PID_BEFORE"; then
      PID_AFTER=""
      break
    fi
  done
  record "pid-after-force-stop=${PID_AFTER:-<empty>}"
  {
    echo "pid-after-force-stop=${PID_AFTER:-<empty>}"
    printf '%s\n' "${PROCESS_TABLE_AFTER:-process-table query unavailable}"
    adb_bounded "$ADB_COMMAND_TIMEOUT_SECONDS" logcat -d -t 500 | grep -E 'Force stopping com\.pim\.app|am_proc_died|com\.pim\.app.*died' || true
  } > "$EVIDENCE/process-after-force-stop.txt"
  if [ "$PID_BEFORE_VALID" -ne 1 ] || [ "$PID_AFTER_VALID" -ne 1 ] || [ -z "$PID_BEFORE" ] || [ -n "$PID_AFTER" ]; then
    record "force-stop condition not verified (before=${PID_BEFORE:-<empty>} after=${PID_AFTER:-<empty>})"
    FAIL=1
    SEED_READY=0
  fi
else
  record "cold-start force-stop SKIPPED (seed instrumentation did not start)"
  SEED_READY=0
fi

if [ "$SEED_READY" -eq 1 ]; then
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
else
  record "cold-start recovery SKIPPED (seed marker or verified force-stop unavailable)"
fi

clear_app_data ink-export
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

clear_app_data ink-recreate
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

clear_app_data ink-write-failure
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

clear_app_data ink-marker-destroy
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

clear_app_data photo-theme
run_instrument photo-theme-pixels \
  'com.pim.app.notes.L11PhotoThemePixelAcceptanceTest#photoPixelsStayExactWhenFollowSystemLightAndDarkSurroundingsChange'
pull_json files/l11-acceptance/photo-theme-evidence.json "$EVIDENCE/photo-theme-evidence.json" || {
  record "photo theme evidence missing"
  FAIL=1
}
pull_tree l11-acceptance/photo-theme photo-theme-images || { record "photo theme images missing"; FAIL=1; }

adb_bounded "$ADB_COMMAND_TIMEOUT_SECONDS" logcat -d -v time > "$EVIDENCE/logcat.txt" || record "final logcat collection failed or timed out"
{
  echo "sdk=$(adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell getprop ro.build.version.sdk | tr -d '\r')"
  echo "release=$(adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell getprop ro.build.version.release | tr -d '\r')"
  echo "abi=$(adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell getprop ro.product.cpu.abi | tr -d '\r')"
  echo "model=$(adb_bounded "$ADB_PROBE_TIMEOUT_SECONDS" shell getprop ro.product.model | tr -d '\r')"
  echo "finished_utc=$(date -u +%FT%TZ)"
} > "$EVIDENCE/device.txt"
adb_bounded "$ADB_COMMAND_TIMEOUT_SECONDS" shell dumpsys activity activities > "$EVIDENCE/activities.txt" 2>/dev/null || true

if [ "$FAIL" -ne 0 ]; then
  record "L11 acceptance FAIL"
else
  record "L11 acceptance PASS"
fi
exit "$FAIL"
