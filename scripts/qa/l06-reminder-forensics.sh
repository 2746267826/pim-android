#!/usr/bin/env bash
# The existing runner has started the pinned calendar Test API and the API 34 emulator.
set -euo pipefail
suite=$1
prefix=com.pim.app.nativework
qa=app/build/outputs/qa
mkdir -p "$qa/reminder-jvm"
# The L06 same-network case needs to cut only the emulator's WAN path while the
# loopback API stays reachable. The google_apis image is userdebug, so restart
# adbd as root and restore the reverse mapping that adbd restart drops.
adb root >/dev/null 2>&1 || true
adb wait-for-device
adb reverse "tcp:$QA_PORT" "tcp:$QA_PORT"
# Keep Wi-Fi as the default transport when validation is forced down.
adb shell svc data disable >/dev/null 2>&1 || true
adb shell settings put global mobile_data 0 >/dev/null 2>&1 || true
adb shell cmd wifi set-wifi-enabled enabled >/dev/null 2>&1 || true
{
  echo "adb-id=$(adb shell id 2>&1)"
  echo "su-id=$(adb shell su 0 id 2>&1 || true)"
  echo "iptables=$(adb shell which iptables 2>&1 || true)"
} > "$qa/adb-root.txt"
for _ in $(seq 1 30); do
  adb shell dumpsys connectivity | grep -q 'Active default network: none' || break
  sleep 2
done
adb shell dumpsys connectivity > "$qa/connectivity-before.txt" || true
port_file="$PIM_ANDROID_UPLOAD_QA_ROOT/reminder-port"
python3 "$GITHUB_WORKSPACE/qa-harness/scripts/qa/l06-reminder-traffic.py" \
  "$QA_PORT" "$port_file" "$qa/reminder-http.jsonl" &
fixture_pid=$!
trap 'kill "$fixture_pid" 2>/dev/null || true' EXIT
for ((i=0; i<100; i++)); do
  [[ -s "$port_file" ]] && break
  kill -0 "$fixture_pid"
  sleep 0.1
done
port=$(cat "$port_file")
adb reverse "tcp:$port" "tcp:$port"
base="http://127.0.0.1:$port/api/v1/"
set +e
./gradlew :app:testDebugUnitTest --tests "$prefix.NativeWorkbenchRepositoryTest.reminder*" \
  :app:connectedDebugAndroidTest --continue --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=$suite" \
  "-Pandroid.testInstrumentationRunnerArguments.calendarQaApi=$base" 2>&1 | tee gradle-connected.log
result=${PIPESTATUS[0]}
set -e
shopt -s nullglob
jvm=(app/build/test-results/testDebugUnitTest/TEST-com.pim.app.nativework.NativeWorkbenchRepositoryTest*.xml)
if (( ${#jvm[@]} )); then cp "${jvm[@]}" "$qa/reminder-jvm/"; fi
curl -fsS "http://127.0.0.1:$QA_PORT/__qa/summary" > "$qa/reminder-ui.json"
exit "$result"
