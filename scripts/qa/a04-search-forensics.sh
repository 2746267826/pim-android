#!/usr/bin/env bash
# Existing forensics dispatch; the endpoint and emulator belong to this run.
set -euo pipefail
[[ "$QA_BASE" == "http://127.0.0.1:$QA_PORT/api/v1/" && "$QA_PORT" != 5858 ]]
adb reverse "tcp:$QA_PORT" "tcp:$QA_PORT"
# Cached runner images can contain an APK signed by an earlier runner.
# The cold-start phases below share one installation after this initial cleanup.
for package in com.pim.app.test com.pim.app; do
  if adb shell pm path "$package" | grep -q '^package:'; then
    adb uninstall "$package"
  fi
done
adb shell wm size 960x1800
adb shell wm density 320
adb shell settings put global auto_time_zone 0
set_zone() {
  adb shell cmd alarm set-timezone "$1"
  test "$(adb shell getprop persist.sys.timezone | tr -d '\r')" = "$1"
}
set_zone Asia/Shanghai
prefix=com.pim.app.nativework
suite="${A04_TEST_CLASSES:-$prefix.NativeCalendarNativeContentTest,$prefix.L05CalendarIsolatedAcceptanceTest,$prefix.L05CalendarRepairAcceptanceTest}"
if [[ "$suite" == *L06ReminderAcceptanceTest* ]]; then
  exec bash "$GITHUB_WORKSPACE/qa-harness/scripts/qa/l06-reminder-forensics.sh" "$suite"
fi
qa=app/build/outputs/qa
mkdir -p "$qa/calendar-jvm"
cp "$PIM_ANDROID_UPLOAD_QA_ROOT/fixture.json" "$qa/fixture.json"
set +e
./gradlew :app:testDebugUnitTest --tests "$prefix.NativeCalendar*" \
  --tests "$prefix.NativeWorkbenchRepositoryTest.calendarRange*" \
  :app:connectedDebugAndroidTest --continue --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=$suite" \
  "-Pandroid.testInstrumentationRunnerArguments.calendarQaApi=$QA_BASE" \
  "-Pandroid.testInstrumentationRunnerArguments.calendarExpectedZone=Asia/Shanghai" 2>&1 | tee gradle-connected.log
gradle_exit=${PIPESTATUS[0]}
set -e
shopt -s nullglob
jvm=(app/build/test-results/testDebugUnitTest/TEST-com.pim.app.nativework.NativeCalendar*.xml)
jvm+=(app/build/test-results/testDebugUnitTest/TEST-com.pim.app.nativework.NativeWorkbenchRepositoryTest*.xml)
if (( ${#jvm[@]} )); then cp "${jvm[@]}" "$qa/calendar-jvm/"; fi
curl -fsS "http://127.0.0.1:$QA_PORT/__qa/summary" > "$qa/calendar-reads.json"

# connectedDebugAndroidTest removes the APKs. Reuse the very same artifacts.
if [[ "$suite" == *L05CalendarRepairAcceptanceTest* || "$suite" == *L05CalendarIsolatedAcceptanceTest* ]]; then
  adb install -r -t app/build/outputs/apk/debug/app-debug.apk
  adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
fi
ny_exit=0
if [[ "$suite" == *L05CalendarRepairAcceptanceTest* ]]; then
  mkdir -p "$qa/zones"
  adb shell pm clear com.pim.app
  set_zone America/New_York
  adb shell am instrument -w -r \
    -e class "$prefix.L05CalendarRepairAcceptanceTest#selectedBeijingDayReadsAndOpensTheMidnightOccurrence" \
    -e calendarQaApi "$QA_BASE" -e calendarExpectedZone America/New_York \
    com.pim.app.test/androidx.test.runner.AndroidJUnitRunner > "$qa/zones/new-york.txt"
  curl -fsS "http://127.0.0.1:$QA_PORT/__qa/summary" > "$qa/calendar-dual-zone-reads.json"
  python3 "$GITHUB_WORKSPACE/qa-harness/scripts/qa/l05-zone-result.py" "$qa/zones" || ny_exit=$?
fi

if [[ "$suite" == *L05CalendarIsolatedAcceptanceTest* ]]; then
  set_zone Asia/Shanghai
  adb shell pm clear com.pim.app
  mkdir -p "$qa/cold"
  for method in firstOpenTodayAndSelectMonth newProcessRestoresMonth unknownModeFallsBackToDay wrongTypeFallsBackToDay; do
    adb shell am force-stop com.pim.app
    adb shell am instrument -w -r -e class "$prefix.L05CalendarColdStartTest#$method" \
      -e calendarQaApi "$QA_BASE" -e calendarPreferenceFixture "$method" \
      com.pim.app.test/androidx.test.runner.AndroidJUnitRunner > "$qa/cold/$method.txt"
  done
  python3 "$GITHUB_WORKSPACE/qa-harness/scripts/qa/l05-cold-results.py" "$qa/cold"
fi
(( gradle_exit == 0 && ny_exit == 0 ))
