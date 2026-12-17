# master run 47030786558 attempt 1

- Head: `bee441936955c32f9c9519dfecc699276a570c49`
- Event: `push`
- Result: `cancelled`
- Connected job: `143994897517`, API 34 stable step started `2026-12-03T03:54:05Z` and was cancelled at `2026-12-03T04:51:21Z`
- CI Gate: `144020686009`, failure because `R_CONNECTED=cancelled`
- Successful jobs: resolve-version `143994836621`, Contract freshness `143994897012`, Contract codegen `143994897104`, build-shell `143994897231`, build-android `143994897248`, release `144002538907`

The connected log shows that instrumentation did not start. `:app:mergeExtDexDebug` ran from `04:15:39Z` to `04:30:20Z`, and `:app:compileDebugKotlin` began at `04:43:16Z` before the job-level 60-minute timeout cancelled the step at `04:51:21Z`. The upload step found no test report and warned that no artifact would be uploaded.

The Android and Shell APK artifacts still exist. Their ZIP digests and inner APK hashes are recorded in `apk-zip-sha256.txt`, `main-apk-sha256.txt`, and `shell-apk-sha256.txt`.

