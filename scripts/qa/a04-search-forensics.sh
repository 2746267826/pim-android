#!/usr/bin/env bash
# A04 真实搜索取证：固定 Test API + 正式 Android 页面。
# 模拟器 runner 会按行交给 sh，因此保留完整脚本和真实退出码。
set -euo pipefail

CLASSES="${A04_TEST_CLASSES:-com.pim.app.notes.A04SearchIsolatedAcceptanceTest}"

# Reuse the API assembly already running for A. A separate test process creates its own database,
# material root, keys and loopback port. The Android test checks the subject via real login.
second_root="$(mktemp -d "$RUNNER_TEMP/a04-second-api.XXXXXXXX")"
api_project="$GITHUB_WORKSPACE/pim-api/tests/Pim.UnitTests/Pim.UnitTests.csproj"
test "$(git -C "$GITHUB_WORKSPACE/pim-api" rev-parse HEAD)" = "$PIM_API_SHA"
PIM_ANDROID_UPLOAD_QA_ROOT="$second_root" dotnet test "$api_project" --no-build --no-restore \
  --filter 'FullyQualifiedName~TemporaryAndroidUploadHostTests' --results-directory "$second_root/results" \
  > "$second_root/host.log" 2>&1 &
second_pid=$!
cleanup_second() {
  touch "$second_root/stop"
  wait "$second_pid" || true
}
trap cleanup_second EXIT
for ((attempt=0;attempt<90;attempt++)); do
  if [[ -s "$second_root/ready.json" ]]; then break; fi
  if ! kill -0 "$second_pid" 2>/dev/null; then
    echo "Second isolated host exited before readiness" >&2
    tail -35 "$second_root/host.log"
    exit 1
  fi
  sleep 1
done
test -s "$second_root/ready.json"
second_origin="$(jq -er '.url' "$second_root/ready.json")"
[[ "$second_origin" =~ ^http://127\.0\.0\.1:([0-9]+)$ ]]
second_port="${BASH_REMATCH[1]}"
[[ "$second_port" != "$QA_PORT" && "$second_port" != "5858" ]]
adb reverse "tcp:$second_port" "tcp:$second_port"
adb reverse "tcp:${QA_PORT}" "tcp:${QA_PORT}"
echo "QA base: ${QA_BASE} port: ${QA_PORT}"
adb reverse --list

set +e
./gradlew :app:testDebugUnitTest \
  --tests 'com.pim.app.notes.NoteSearchRepositoryTest' \
  --tests 'com.pim.app.notes.NotesViewModelSearchTest' \
  --tests 'com.pim.app.notes.CloudNoteWebContinuationGoldenTest' \
  --tests 'com.pim.app.notes.NoteSearchLandingTest' \
  :app:connectedDebugAndroidTest --continue --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=${CLASSES}" \
  "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaApi=${QA_BASE}" \
  "-Pandroid.testInstrumentationRunnerArguments.secondNotesQaApi=$second_origin/api/v1/" \
  2>&1 | tee gradle-connected.log
GRADLE_EXIT=${PIPESTATUS[0]}
set -e
echo "gradle-exit=${GRADLE_EXIT}"

mkdir -p app/build/outputs/qa/search-jvm
shopt -s nullglob
reports=(app/build/test-results/testDebugUnitTest/TEST-com.pim.app.notes.*.xml)
if (( ${#reports[@]} )); then cp "${reports[@]}" app/build/outputs/qa/search-jvm/; fi
if adb exec-out run-as com.pim.app tar -C files -cf - native-note-upload-qa \
  > app/build/outputs/qa/screenshots.tar.tmp; then
  mv app/build/outputs/qa/screenshots.tar.tmp app/build/outputs/qa/screenshots.tar
else
  rm -f app/build/outputs/qa/screenshots.tar.tmp
fi
{
  adb shell getprop ro.build.version.sdk
  adb shell getprop ro.product.cpu.abi
  adb shell getprop ro.product.model
} > app/build/outputs/qa/device.txt
adb shell dumpsys activity activities > app/build/outputs/qa/activities.txt || true
curl -s "http://127.0.0.1:${QA_PORT}/__qa/summary" > app/build/outputs/qa/summary-qa.json || true

# Keep only counts and synthetic aliases for the paired-services evidence.
for host in A B; do
  if [[ "$host" == A ]]; then origin="http://127.0.0.1:$QA_PORT"; else origin="$second_origin"; fi
  curl --fail --silent --show-error "$origin/__qa/summary" |
    jq --arg alias "$host" --arg api "$PIM_API_SHA" \
      '{server:$alias,api:$api,currentReads,materialReads,heldReads,releasedReads,completedWindows,simulatedFailures,
        completedSearches:(.searches|length)}' > "app/build/outputs/qa/isolated-server-$host.json"
done
# connectedDebugAndroidTest uninstalls the app. Its per-test logcat is retained by the runner.
python3 - <<'PYTHON'
import json
from pathlib import Path

outputs = Path("app/build/outputs")
observations = []
for path in sorted((outputs / "androidTest-results").rglob("logcat-*.txt")):
    for line in path.read_text(errors="replace").splitlines():
        if " I PimSearchQA: " in line:
            record = json.loads(line.split(" I PimSearchQA: ", 1)[1])
            observations.append(json.dumps(record, ensure_ascii=False))
(outputs / "qa" / "search-acceptance.jsonl").write_text("".join(row + "\n" for row in observations))
PYTHON

exit "${GRADLE_EXIT}"
