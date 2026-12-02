#!/usr/bin/env bash
# Q07/F03/F09 专用取证：真实 API 34 模拟器 + 固定隔离 Test API。
# 除原回执、暂存和冲突用例外，本脚本用两次 instrumentation 调用之间执行
# `adb shell am force-stop com.pim.app`，让第二阶段在新 App 进程中读回原件和回执。
set -uo pipefail

REGULAR_CLASSES="com.pim.app.notes.NativeNoteUploadTest#uploadedVersionCleansLocalCopiesAndCloudVersionRemainsReadable,com.pim.app.notes.NativeNoteUploadTest#completeConflictKeepsBothCopiesAndExplicitLocalResolutionCleansOnlyResolvedCandidate,com.pim.app.notes.NativeNoteUploadTest#lateBlobReferenceAtCleanupGateKeepsSharedMaterial,com.pim.app.notes.NativeNoteUploadTest#unreadableSiblingBlobIndexBlocksCleanupUntilSettingsRetryAndRecovery,com.pim.app.notes.NativeNoteUploadTest#lateEditorHoldAtCleanupGateProtectsUntilManualRetry,com.pim.app.notes.NativeNoteUploadTest#partialBlobDeletionStaysFailedAndManualEntryFinishes,com.pim.app.notes.NativeNoteUploadTest#committedStagingDeletionFailureSurvivesSettingsRetryThenRecovers,com.pim.app.notes.NativeNoteUploadTest#partialCommittedStagingDeletionAccumulatesEverySettingsRetry,com.pim.app.notes.NativeNoteUploadTest#ephemeralCachesClearFromSettingsWithoutTouchingPersistentMaterials,com.pim.app.notes.NativeNoteUploadTest#conflictPanelMergesCompatibleMaterialCopiesOfflineAndAdoptsServerParagraph,com.pim.app.notes.NativeNoteUploadTest#conflictPanelKeepServerAndKeepLocalButtonsUseTheirOwnReceipts"
RESTART_PREPARE="com.pim.app.notes.NativeNoteUploadTest#prepareConflictOriginalsForActualProcessRestart"
RESTART_VERIFY="com.pim.app.notes.NativeNoteUploadTest#verifyConflictOriginalsAfterActualProcessRestart"

adb reverse "tcp:${QA_PORT}" "tcp:${QA_PORT}"
echo "QA base: ${QA_BASE} port: ${QA_PORT}"
adb reverse --list

mkdir -p app/build/outputs/qa
: > gradle-connected.log
FAILED=0

run_suite() {
  local name="$1"
  local classes="$2"
  local keep_state="$3"
  local args=(
    :app:connectedDebugAndroidTest --no-daemon
    "-Pandroid.testInstrumentationRunnerArguments.class=${classes}"
    "-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaApi=${QA_BASE}"
  )
  if [ "$keep_state" = "true" ]; then
    args+=("-Pandroid.testInstrumentationRunnerArguments.nativeNotesQaKeepState=true")
    # AGP normally uninstalls the app and test APK after connectedAndroidTest. The
    # restart fixture needs the app data (including no_backup/) to survive until the
    # second instrumentation process, so keep both APKs installed between phases.
    args+=("-Pandroid.injected.androidTest.leaveApksInstalledAfterRun=true")
  fi
  echo "===== suite ${name} =====" | tee -a gradle-connected.log
  ./gradlew "${args[@]}" 2>&1 | tee -a gradle-connected.log
  local code=${PIPESTATUS[0]}
  echo "gradle-exit-${name}=${code}" | tee -a gradle-connected.log
  mkdir -p "app/build/outputs/qa/${name}"
  cp -r app/build/outputs/androidTest-results/connected "app/build/outputs/qa/${name}/" 2>/dev/null || true
  cp -r app/build/reports/androidTests/connected "app/build/outputs/qa/${name}/" 2>/dev/null || true
  if [ "$code" != "0" ]; then FAILED=1; fi
  return "$code"
}

run_suite restart-prepare "$RESTART_PREPARE" true
adb shell pm path com.pim.app > app/build/outputs/qa/restart-package-after-prepare.txt 2>&1 || true
adb shell run-as com.pim.app ls -l no_backup/q07-f09-process-restart.properties \
  > app/build/outputs/qa/restart-marker-after-prepare.txt 2>&1 || true
adb shell run-as com.pim.app cat no_backup/q07-f09-process-restart.properties \
  > app/build/outputs/qa/restart-marker-after-prepare.properties 2>&1 || true
adb shell pidof com.pim.app > app/build/outputs/qa/restart-process-before.txt 2>&1 || true
adb shell am force-stop com.pim.app
sleep 2
adb shell pidof com.pim.app > app/build/outputs/qa/restart-process-after-force-stop.txt 2>&1 || true
adb shell pm path com.pim.app > app/build/outputs/qa/restart-package-after-force-stop.txt 2>&1 || true
run_suite restart-verify "$RESTART_VERIFY" true
run_suite regular "$REGULAR_CLASSES" false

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

exit "${FAILED}"
