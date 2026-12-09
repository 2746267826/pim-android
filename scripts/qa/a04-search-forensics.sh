#!/usr/bin/env bash
# Run from src/client-android on the existing API 34 forensics runner.
# The fixed API supplies a disposable user through /__qa/device-login.
set -euo pipefail
[[ "${GITHUB_ACTIONS:-}" == true ]]
[[ "$QA_BASE" == "http://127.0.0.1:$QA_PORT/api/v1/" && "$QA_PORT" != 5858 ]]

mode="${A04_TEST_CLASSES:-p04-acceptance}"
package=com.pim.app
jvm=(
  "$package.keepalive.KeepAliveViewModelRefreshTest"
  "$package.recovery.RunningStateRestorerTest"
  "$package.mobile.usage.UsageAccessCheckerTest"
)
device=(
  "$package.ui.root.PimRootScreenNavTest"
  "$package.ui.permissions.CollectionPermissionSystemReturnTest"
  "$package.ui.permissions.CollectionIdentityAcceptanceTest"
)
case "$mode" in
  p04-before) ;;
  p04-recovery-before)
    jvm=(
      "$package.ui.settings.SettingsServerMutationTest.resumeShowsThePermissionSnapshotThatActuallyBlockedOrStartedRecovery"
      "$package.status.NetworkStatusProviderFlowTest.onLost_switchesToMobile"
    )
    device=("$package.ui.permissions.CollectionIdentityAcceptanceTest#airplaneModeKeepsTheRecordedHeartbeatAndPermissionReadingsVisible")
    ;;
  p04-review-before)
    jvm=("$package.keepalive.ExactAlarmReadbackTest")
    device=("$package.keepalive.ui.KeepAliveDiagnosticsReadbackTest")
    ;;
  p04-acceptance)
    jvm+=(
      "$package.permissions.PermissionStatusRepositoryTest"
      "$package.mobile.usage.UsageAccessCheckerFailureTest"
      "$package.status.CollectionPermissionStatusTest"
      "$package.status.StatusPermissionNavigatorTest"
      "$package.status.NetworkStatusProviderFlowTest"
      "$package.ui.settings.SettingsServerMutationTest"
      "$package.location.service.ForegroundLocationServiceTest.restrictedNotificationsBlockStickyServiceRecoveryBeforeForegroundCollection"
      "$package.ui.today.TodayCollectionHealthMapperTest"
      "$package.ui.today.TodayLocalStatusSummaryTest"
      "$package.keepalive.KeepAliveErrorTextTest"
      "$package.keepalive.ExactAlarmReadbackTest"
      "$package.keepalive.KeepAliveAlarmSchedulerTest"
      "$package.keepalive.KeepAliveLedgerTest"
      "$package.keepalive.KeepAliveCoordinatorTest"
      "$package.keepalive.WakeExecutionChainTest"
      "$package.keepalive.FulfillmentRateTest"
    )
    device+=(
      "$package.ui.permissions.PermissionCenterScreenTest"
      "$package.ui.settings.SettingsPermissionSectionTest"
      "$package.ui.today.TodayScreenTest"
      "$package.ui.status.StatusCenterScreenTest#statusCenterResumeRefreshesPermissionSnapshotAndLocalStatus"
      "$package.ui.status.StatusCenterScreenTest#eachPermissionKeepsItsOwnCategoryStatusAndAction"
      "$package.ui.status.StatusCenterScreenTest#collectionHealthShowsRestrictedAndFailedStatesAndRoutesPermissionActions"
      "$package.ui.status.StatusCenterScreenTest#keepaliveReadAndRetryAreIndependentOfPermissionsNetworkUploadAndHeartbeat"
      "$package.ui.status.StatusCenterScreenTest#permissionSettingsLaunchFailureShowsSafeActionableMessage"
      "$package.keepalive.ui.KeepAliveScreenTest"
      "$package.keepalive.ui.KeepAliveDiagnosticsReadbackTest"
    )
    ;;
  *) echo "Unknown P04 suite: $mode" >&2; exit 2 ;;
esac

adb reverse "tcp:$QA_PORT" "tcp:$QA_PORT"
for apk in com.pim.app.test com.pim.app; do
  if adb shell pm path "$apk" | grep -q '^package:'; then adb uninstall "$apk"; fi
done
output=app/build/outputs/qa/p04
mkdir -p "$output/jvm"
adb shell getprop ro.build.version.sdk > "$output/android-api.txt"
adb shell getprop ro.product.model > "$output/device-model.txt"
printf '%s\n' "${jvm[@]}" > "$output/jvm-selection.txt"
printf '%s\n' "${device[@]}" > "$output/device-selection.txt"
unit_args=()
for selector in "${jvm[@]}"; do unit_args+=(--tests "$selector"); done
device_arg=$(IFS=,; echo "${device[*]}")

result=0
./gradlew :app:testDebugUnitTest "${unit_args[@]}" :app:connectedDebugAndroidTest --continue --no-daemon \
  "-Pandroid.testInstrumentationRunnerArguments.class=$device_arg" \
  "-Pandroid.testInstrumentationRunnerArguments.calendarQaApi=$QA_BASE" || result=$?
shopt -s nullglob
reports=(app/build/test-results/testDebugUnitTest/TEST-*.xml)
if (( ${#reports[@]} )); then cp "${reports[@]}" "$output/jvm/"; else result=1; fi
exit "$result"
