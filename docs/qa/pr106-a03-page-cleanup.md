# PR #106 A03 页面状态与可重试读取交付报告（AtomicFile 替换窗口修复最终轮）

- 日期：2026-12-03（Asia/Shanghai）
- PR：https://github.com/2746267826/pim-android/pull/106
- 最终正式 head：`6832b5c89127302c3067dba6f1648e4606b79739`
- 最终 head tree：`c47247b5d3c7d7f5abefa4adb78fdcfed01d5638`
- 评审 base：`master@d86d33143ce9942d38c38225c6055f5efb1406ac`
- `refs/pull/106/merge`：`575373d13bd42fa3dde108c1dcc6bb57694803d2`，parents `d86d3314` + `6832b5c8`，tree `c47247b5`（与 head tree 相同）
- 结论：QA review `6163384875` 对完整 head `6832b5c8` / tree `c47247b5` 判 PASS（Critical 0 / Important 0 / Minor 1），并按锁定 head 合入 `master`，merge commit 为 `bee441936955c32f9c9519dfecc699276a570c49`。
- 集成边界：合入前未使用 auto-merge；功能 PR 未改 workflow、门禁、分支保护、契约快照或生成 DTO。合入后的 master push run 首次 attempt 因模拟器作业冷构建超时被取消，失败作业重跑 attempt 2 全绿。

## 1. QA 退回与历史现场

| 项目 | 值 |
| --- | --- |
| 本轮 QA FAIL review | `6162315390`（Critical 0 / Important 1 / Minor 0） |
| 同 head 已撤回 review | `6162287149`（最初 PASS，后明确撤回） |
| 退回时完整 head | `5b30bbf834dfe688d43dc132173cfc666b8e4ce0` |
| 退回时 tree | `726bafb32c2545abbe87e063b3f8028353786a8c` |
| 退回时 run（当时全绿，但被固定源码交错判 FAIL） | `47008995070` attempt 1 |
| 退回时 stable artifact | `15675570789`（ZIP `1535996` / `e60ffb95…`，XML `37051` / `41d3cb71…`，249/223/26/0/0） |
| 更早 QA FAIL review | `6161047656`（head `02762774` / tree `4d35b49b`，run `46988727584`，artifact `15662669267`） |
| 更早 QA FAIL review | `6154867680`（head `48067aed` / tree `0b4e7336`，run `46913394079`，artifact `15625784299`） |
| 历史全绿 head（非最终证据） | `e0f1c6830ba5ae0f42f950bf45692a7e9534b2a0`（run `46984377646`，artifact `15662691471`） |

以上旧 head、旧 run、旧 artifact/XML、旧 review 与全部 RED 均保留在 GitHub 和 `docs/qa/evidence/`，不顺延为最终证据。

本轮 RED / 中间失败全部保留、未 rerun：

| head | run | 结果 | artifact / XML |
| --- | --- | --- | --- |
| `391969a9` | `47016777287` attempt 1 | build-android failure（JVM 新回归）；stable failure（正式页 false-success） | `15677263480`；XML 250/223/26/1/0 |
| `3a320eee` | `47020569520` attempt 1 | build-android success（产品修复生效）；stable 仅测试断言从 merged 树找子标签失败 | `15680470573`；XML 250/223/26/1/0 |

历史 RED 清单：`5269878f` / `46999194223`；`5b9ed74f` / `47001423623` / `15671500201`；`89a76d70` / `47002281930` / `15671456995`；`02ac776a` / `47006105982` / `15671453891`。

## 2. 修复设计（互斥锁 + 提交后读回）

- `NoteFileStore` 按根目录绝对路径共享 `ReentrantLock`；`entries()/read()/save()/verify()` 全部在锁内。全库刷新、首读、单篇读取与 checkpoint 的正式文件读写路径互斥，reader 不再删除在途 writer 的 `note.json.new`。
- `save()` 在 `atomicWrite()`（含 `fd.sync()` 与 `finishWrite()`）之后立即 `read(note.id)` 读回，只有 `revision` 与 `source` 都和待保存 document 完全一致才返回成功；否则抛 `IOException("Note manifest replacement was not committed ...")`。
- `checkpoint()` 在 `writes` Mutex 内执行：需要新写时 `store.save(note)`，已确认修订时 `store.verify(note)`；只有上述读回成功后才推进 `savedRevisions`、清除 `errors`/`saveProblems`。
- `NoteRepository.initialize()/reload()` 的整库读取在 `initialization` + `writes` 内完成；`retryReadNote()` 也在 `writes` 内；checkpoint 保存与提交校验同一 `writes`。`loadSnapshotBarrierForTest` 仍在 `loadNotes` 之后、`writes` 之外，避免读操作长期持锁造成死锁/饿死。
- 失败时：`saveProblems` 与 `errors` 由后台 saver 发布到正式页面；`documents[A]` 与页面正文保持 r+1；`savedRevisions[A]` 保持 r；磁盘 `note.json` 与原 manifest 字节保持 r。同页“重试本地保存”成功后磁盘 r+1，新建的 `NoteRepository` 实例 `initialize()` 读回 r+1。
- 测试 seam 仅测试使用：`afterFsyncBeforeFinishWriteForTest`（`fd.sync()` 后、`finishWrite()` 前，生产默认 null）与 `fileStoreForTest`（只暴露生产 store）；生产默认路径不变，未暴露发布 UI 失败注入开关。

## 3. 提交序列与差量

- 提交序列（基于 `5b30bbf8`）：`391969a9`（确定性 RED 测试 + 最小 seam）→ `3a320eee`（读写互斥 + 提交读回校验）→ `6832b5c8`（保存失败文案改读未合并语义树，修测试断言）。
- 相对 `master@d86d3314`：**27 files changed, 2176 insertions(+), 123 deletions(-)**，只含 A03 页面状态/读取重试、上传历史及其直接测试与 `web-continuation-v1` 测试资产。
- 契约零差量：`contract/openapi.json` blob `82a469e2…`（sha256 `c5fb27c3…`）、`contract/provenance.json` blob `44879730…`（`2f39dc72…`）、`ContractModels.kt` blob `c32857ff…`（`c77ce413…`），均与 master blob 完全相同；`contract/`、`scripts/`、`.github/workflows/` 零差量。

## 4. 确定性 RED

- RED head `391969a9`，actual run `47016777287` attempt 1：
  - `build-android` job `143948169903` failure：`NoteLibraryReadRecoveryTest.checkpointDoesNotAdvanceSavedRevisionWhenAtomicReplacementIsLost`（AssertionError；Gradle 以 `NoteLibraryReadRecoveryTest.kt:334` 的 inline `runBlocking` 帧报告），2575 tests / 1 failed。
  - `Connected tests (stable)` job `143948170130` failure：`NoteA03StorageRecoveryUiTest.atomicReplacementWindowIsReportedAndSamePageRetryCommitsNewRevision`（2.645s）
    `java.lang.AssertionError: 替换失败时不得推进 savedRevisions expected:<0> but was:<1>` at `NoteA03StorageRecoveryUiTest.kt:463`。
  - artifact `15677263480`：ZIP `1559543` 字节 / `91de1794b0120a1860b3538746ec439248d69abdb4c3b84d2fb76fd92dec0dae`；XML `37655` 字节 / `c92f9b1bee2f4ea9015f07d93438c71a6f2b7a3dc8eca78c923eaf13581b881e`，250/223/26/1/0，time `371.75s`，timestamp `2026-12-03T02:23:56`。
  - `CI Gate` `143957087389` failure；`release` `143955835542` skipped。
- 中间 head `3a320eee`，actual run `47020569520` attempt 1：`build-android` `143961027628` success（证明修复对 JVM 生效），`build-shell`/两项契约 success；stable `143961027933` 只失败在测试从 merged 语义树查找卡片子标签（`No node found ... note-save-problem-...`，非产品失败）。artifact `15680470573`（ZIP `1563002` / `a3a40734…`）；XML `38141` / `114e6fdd…`，250/223/26/1/0。该断言已在 `6832b5c8` 改为未合并树。

## 5. 最终 GREEN（同 head，attempt 1）

- 正式 PR event：`pull_request` run **`47023521927` attempt 1**，head `6832b5c8`，conclusion success。
- checkout：`refs/pull/106/merge@575373d13bd42fa3dde108c1dcc6bb57694803d2`，parents `d86d3314` + `6832b5c8`，tree `c47247b5` 与 head tree 相同。未使用 failed-job rerun、attempt 2 或 `workflow_dispatch`。

| job | id | 结论 |
| --- | --- | --- |
| resolve-version | `143970790519` | success |
| Contract codegen freshness | `143970841544` | success |
| Contract freshness | `143970841628` | success |
| build-android / build | `143970841768` | success（`:app:testDebugUnitTest` BUILD SUCCESSFUL in 6m 8s） |
| build-shell-android / build | `143970841914` | success |
| Connected tests (stable) / API 34 | `143970842186` | success |
| CI Gate | `143978631246` | success |
| release | `143976805287` | skipped（非 release PR 预期） |

- stable artifact `15680784760`（`instrumented-test-reports-47023521927`）：
  - ZIP `1545827` 字节，SHA-256 `6491c455211dee843eb6ecbcf9c78414d16eb252187e3231a43da2a5f12ff0b6`
  - XML `37215` 字节，SHA-256 `627121c9fe2643c2d0718f05462890b97bd7730e29564a32b26df95cc11c5759`
  - 设备 `emulator-5554 - 14`；计数 **250 tests / 224 passed / 26 skipped / 0 failures / 0 errors**，time `304.631s`，timestamp `2026-12-03T03:12:30`
- 主 APK `pim-android-v26.12.1724-pr.106-575373d-vc101724.apk`：`15545600` 字节 / `f6994a72f077fbd5d2ad28cae262dfeaf9a887228665e6df7b9cc32bd334f660`
- Shell APK `pim-shell-android-v26.12.1724-pr.106-575373d-vc101724.apk`：`2551226` 字节 / `f90c6ad6a85443789cc33ddea7cebf0b29edc8186a1ee66a0abf179b3faa9f0b`
- 具名 PASS：`atomicReplacementWindowIsReportedAndSamePageRetryCommitsNewRevision` 5.070s；`samePageRereadKeepsCheckpointRevisionPublishedAfterItsDiskSnapshot` 1.941s；旧三条 `cloudReadFailure…` 7.612s、`singleUnreadableManifest…` 2.545s、`libraryReloadKeepsNewerInMemoryRevision…` 4.122s。

## 6. 既有语义不回退

- `NoteStorageFailureRetryUiTest` 3/3：`libraryReadFailure…` 0.909s、`firstReadFailure…` 0.859s、`uploadHistoryReadFailure…` 1.212s。
- `NoteA03StateMatrixTest` 8/8（`failedUploadCanRetryFromTheNotesOwnHistory` 0.809s、`conflictNoticeOpensHistoryAndPointsAtExplicitResolution` 0.782s）。
- `NoteA03CleanupTest` 11/11；`A02A04AcceptanceRedTest.libraryShowsCreatedAndEditedTimesAndBothSortChoices` 1.437s。
- `A10ListStateAcceptanceTest` 3/3（`secondRefreshFailureKeepsLongListOrderAndVisibleAnchor` 1.866s、`searchMissKeepsTheTypedConditionAndRestoresOnClear` 1.647s）。
- A10 原子状态发布 JVM 两项（`refreshFailurePublishesRecordAndMarkerInOneSnapshot`、`firstReadFailurePublishesRecordAndMarkerInOneSnapshot`）在最终 `build-android` 的 `:app:testDebugUnitTest` 中通过。

## 7. 仍为 NOT-VERIFIED

- 真机 OPPO/平板、断网重连、多窗口、OEM 输入法、`run-instrumented` full：无同 SHA 新原件。
- 上传服务器逐文件回执：未伪造 `serverUpload` DTO；只证明原 job/固定材料/失败恢复。
- 本机按 AGENTS.md 未运行 Gradle/AVD/真机；所有 Android 结果来自 GitHub Actions（API 34 emulator-5554）。

## 8. 证据路径与校验

- `docs/qa/evidence/pr106-run-47016777287-red-391969a9/`：`summary.md`、`run.json`、`jobs.json`、`artifacts.json`、`artifact.zip`、`xml/`、`build-android-full.log`、`SHA256SUMS`。
- `docs/qa/evidence/pr106-run-47020569520-green-attempt1-3a320eee/`：`summary.md`、`artifact.zip`、`xml/`、`SHA256SUMS`。
- `docs/qa/evidence/pr106-run-47023521927-green-6832b5c8/`：`summary.md`、`artifact.zip`、`xml/`、`apk/main`、`apk/shell`、`build-android.log`、`merge-commit.json`、`SHA256SUMS`。
- 汇总校验：`docs/qa/evidence/pr106-SHA256SUMS-2026-12-03-atomic-window.txt`，可用 `sha256sum -c` 复算。

## 9. QA PASS 与精确合入

- GitHub review `6163384875` 状态为 `COMMENTED`，正文明确 PASS / Critical 0 / Important 0 / Minor 1，绑定 commit `6832b5c89127302c3067dba6f1648e4606b79739`，tree `c47247b5d3c7d7f5abefa4adb78fdcfed01d5638`。
- PR #106 已合入为 `bee441936955c32f9c9519dfecc699276a570c49`，parents 为 `d86d33143ce9942d38c38225c6055f5efb1406ac` 与评审 head，merge tree 仍为 `c47247b5d3c7d7f5abefa4adb78fdcfed01d5638`。`origin/master` 已回读为该 merge commit。
- PR 从 `d86d3314` 到 merge commit 为 27 files、`+2176/-123`。三份契约 blob 保持 `82a469e2` / `44879730` / `c32857ff`，workflow、scripts 和生成 DTO 零差量。
- QA Minor 1 为历史计数勘误：`47016777287` 和 `47020569520` 的两份历史 XML 均为 250 tests / 223 passed / 26 skipped / 1 failure / 0 errors。PR 正文旧表述中的 224 passed 不改变两份 RED 原件或最终裁决。

## 10. master push CI

- master push run `47030786558` 绑定 head `bee4419369`。attempt 1 的 resolve-version、两项契约 freshness、Android/JVM、Shell、release 均成功；API 34 stable job `143994897517` 在 60 分钟硬限时被取消，CI Gate `144020686009` 因 connected cancelled 失败。
- attempt 1 的 connected 日志显示实际仪器测试没有开始。`mergeExtDexDebug` 约占 15 分钟，`app:compileDebugKotlin` 从 04:43:16Z 运行到 04:51:21Z 的硬超时；报告目录尚不存在，upload 步骤按 `if-no-files-found: warn` 记录无文件。该次结论为冷构建 / runner 超时，不是具体仪器测试失败。
- 保留首败后仅重跑 failed jobs。attempt 2 的 stable job `144024355307` 在 `05:03:07Z–05:17:39Z` 成功，CI Gate `144030814138` 成功，run conclusion 为 success。
- attempt 2 stable artifact `15687993824` 为 1,566,846 bytes，SHA-256 `ab298836651b30d30d609582232d64cb7ec1de48229da7ce09b2085921552f63`。XML 为 37,208 bytes，SHA-256 `8339a73b6b71121ca57a80824c95409a7481137f8b552706c4b9397d8d3ed26e`，实计 250 tests / 224 passed / 26 skipped / 0 failures / 0 errors。
- master 主 APK 与 Shell APK 工件分别为 `15683619321` / `15682668980`，ZIP 摘要与 GitHub digest 一致；内含 APK SHA-256 分别为 `dcb6b71a56f66966898f79910dbf489662e08483ee551e881b2e14e550ee38df` 与 `4497dfdadcbaad266037d95fd4f918a451f7f6830519d61bfc379c7cf5bbfb79`。
- attempt 1 证据在 `docs/qa/evidence/pr106-master-run-47030786558-timeout-attempt1/`，attempt 2 证据在 `docs/qa/evidence/pr106-master-run-47030786558-green-attempt2/`；两目录均保存 run/job/artifact 元数据、日志或稳定 XML 与独立 SHA-256 清单。
- 最终独立回读结果在 `docs/qa/evidence/pr106-final-audit-2026-12-03.txt`，其中 `sha256sum -c` 覆盖两个 master 证据目录的全部主原件。
