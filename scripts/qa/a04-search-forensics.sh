#!/usr/bin/env bash
# This branch reuses the existing dispatch entry point. Only loopback fixtures are supported.
set -euo pipefail
[[ "$QA_BASE" == "http://127.0.0.1:$QA_PORT/api/v1/" && "$QA_PORT" != 5858 ]]
adb reverse "tcp:$QA_PORT" "tcp:$QA_PORT"
adb shell settings put global auto_time_zone 0
adb shell cmd alarm set-timezone Asia/Shanghai
test "$(adb shell getprop persist.sys.timezone | tr -d '\r')" = Asia/Shanghai
prefix=com.pim.app.nativework
suite="${A04_TEST_CLASSES:-$prefix.NativeCalendarNativeContentTest,$prefix.L05CalendarIsolatedAcceptanceTest}"
qa=app/build/outputs/qa
mkdir -p "$qa/calendar-jvm"
cp "$PIM_ANDROID_UPLOAD_QA_ROOT/fixture.json" "$qa/fixture.json"
set +e
./gradlew :app:testDebugUnitTest --tests "$prefix.NativeCalendar*" \
  --tests "$prefix.NativeWorkbenchRepositoryTest.calendarRange*" \
  :app:connectedDebugAndroidTest --continue --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=$suite" \
  "-Pandroid.testInstrumentationRunnerArguments.calendarQaApi=$QA_BASE" 2>&1 | tee gradle-connected.log
gradle_exit=${PIPESTATUS[0]}
set -e
shopt -s nullglob
jvm=(app/build/test-results/testDebugUnitTest/TEST-com.pim.app.nativework.NativeCalendar*.xml)
jvm+=(app/build/test-results/testDebugUnitTest/TEST-com.pim.app.nativework.NativeWorkbenchRepositoryTest*.xml)
if (( ${#jvm[@]} )); then cp "${jvm[@]}" "$qa/calendar-jvm/"; fi
curl -fsS "http://127.0.0.1:$QA_PORT/__qa/summary" > "$qa/calendar-reads.json"
if [[ "$suite" != *L05CalendarIsolatedAcceptanceTest* ]]; then exit "$gradle_exit"; fi

# One installation and the same data directory across separate instrumentation processes.
adb install -r -t app/build/outputs/apk/debug/app-debug.apk
adb install -r -t app/build/outputs/apk/androidTest/debug/app-debug-androidTest.apk
adb shell pm clear com.pim.app
mkdir -p "$qa/cold"
for method in firstOpenTodayAndSelectMonth newProcessRestoresMonth unknownModeFallsBackToDay wrongTypeFallsBackToDay; do
  adb shell am force-stop com.pim.app
  adb shell am instrument -w -r -e class "$prefix.L05CalendarColdStartTest#$method" \
    -e calendarQaApi "$QA_BASE" -e calendarPreferenceFixture "$method" \
    com.pim.app.test/androidx.test.runner.AndroidJUnitRunner > "$qa/cold/$method.txt"
done
python3 "$GITHUB_WORKSPACE/qa-harness/scripts/qa/l05-cold-results.py" "$qa/cold"
exit "$gradle_exit"
