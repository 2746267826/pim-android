## 技术修改 / Technical changes

- 将原 head `98434d35416489dce48d34d24a40e491d0ef3683` 与新 `origin/master@8725cc4cbb2299eb57f1beb80c4488dd3d09d387` 合并，生成 head `293b4504e6c9287affaba60f570ef37996a4015b`（tree `0e247f3d89c2cbb9cb5074fa13c0ff201882d196`，双亲分别为旧 head 与新 master）。
- 冲突文件 `NativeNotesScreen.kt` 以新 master 为底，仅补 A03 的 `onReloadNotes`/`onReloadUploads` 入口；保留 master 已有的录音中断恢复、跳过录音说明和 `onContinueRecording` 语义，未回退无关行为。
- A03 候选相对新 master 仅 10 个直接文件、336 insertions / 15 deletions：笔记库页状态与重试入口、上传记录折叠/加载/失败重试、ViewModel/Repository 重载和新增 Compose 状态矩阵测试。
- `contract/openapi.json`、`contract/provenance.json`、`core/contract/ContractModels.kt`、items 夹具、workflow、门禁和生成规则均为零差量；没有手改自动生成契约或夹带无关历史变化。

## 功能变化 / Feature changes

- 笔记库去除重复的“笔记”大标题、“本机 · 离线记录”、记录数量说明和常驻工程化提示；空库只保留开始写笔记的必要引导。
- 笔记库读取中显示明确进度；读取失败显示“重新读取”，经 `NotesViewModel.retryNotesLoad()` 重试，不再要求重新打开页面；搜索无命中保持“没有匹配的笔记”这一条件与文案。
- 完整上传记录仍默认折叠在“更多 → 上传记录”；单篇异常只打开该篇的关联上传记录。上传记录加载中、读取失败和真实失败任务分别显示进度、错误与“重新读取”入口，不再误报“暂无上传记录”。
- 保存失败原因、保存状态、待核对正文、录音状态和冲突/重试反馈均保留；不通过删除错误提示实现页面清理。

## 如何体验 / How to try it

1. 打开应用进入“笔记”：有记录时列表直接显示卡片；空库显示“从一页空白开始”，不会出现“本机 · 离线记录”或“N 篇记录，保存在这台设备”。
2. 断开读取来源或模拟本地库读取失败：页面显示“本地记录暂时无法读取，原文件保留。”和“重新读取”；点按后重新加载。
3. 点右上角“更多 → 上传记录”：完整任务列表在该对话框内；加载中显示“正在读取上传记录…”，读取失败显示错误和“重新读取”，不会显示“暂无上传记录”。
4. 单篇笔记出现“上传未完成”或“上传冲突”时，点“查看上传记录”只显示该篇关联任务；失败任务可继续重试，冲突任务提示到材料版本中显式选择保留版本。
5. 编辑页保存失败、待核对正文、已保存本机和录音恢复状态仍按原优先级显示，错误原因和重试入口不被页面清理删除。

## 测试 / Tests

- 正式 PR event：`pull_request` run [46884697535](https://github.com/2746267826/pim-android/actions/runs/46884697535)，head `293b4504e6c9287affaba60f570ef37996a4015b`；checkout 为 PR merge ref `ed93130171f437e0af0174807034a655b4490fe1`（双亲 `8725cc4`、`293b4504`，tree 与 head 相同）。
- 必需 job 全部 success：`resolve-version` `143472639422`、`Contract freshness` `143472713400`、`Contract codegen freshness` `143472713491`、`build-shell-android` `143472713537`、`build-android` `143472713664`、`Connected tests (stable)` `143472713835`、`CI Gate` `143483554667`；`release` `143483557412` 按非 release PR 预期 skipped。
- `build-android / build` 成功执行 `:app:testDebugUnitTest`（log 中 `> Task :app:testDebugUnitTest` 与 `BUILD SUCCESSFUL in 8m 31s`），shell 构建亦成功。
- Stable API 34 artifact `15608096258`（`instrumented-test-reports-46884697535`，ZIP SHA-256 `3b0a8f748935d515d5c7001bc3190a88c359c613c507c9886dacc83c90fe2a41`）；XML SHA-256 `c6983e38ef54ed86890a6aec25bf2e6ba622c05abab3151a3401f51a4559b67c`，设备 `emulator-5554 - 14`。
- XML 计数：202 tests / 0 failures / 0 errors / 17 skipped（环境前提未满足的 JUnit assumption；A03 用例无 skip），time 223.184s，timestamp 2026-12-02T13:01:11。
- `NoteA03StateMatrixTest` 8/8 PASS：`emptyLibraryKeepsOnlyUsefulStartingCopy`、`loadingLibraryShowsProgressAndBlocksCreation`、`failedReadOffersRetryInsteadOfAskingForPageReopen`、`searchMissUsesPlainNoteLanguage`、`uploadHistoryReadFailureDoesNotClaimThereAreNoUploads`、`loadingUploadHistoryShowsProgressInsteadOfAnEmptyClaim`、`failedUploadCanRetryFromTheNotesOwnHistory`、`conflictNoticeOpensHistoryAndPointsAtExplicitResolution`。
- `NoteA03CleanupTest` 6/6 PASS：`ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList`、`singleNoteFailureOpensOnlyItsAssociatedUploadRecord`、`saveFailureDetailsShowLocalReasonAndRetryWithoutClaimingCloudSync`、`editorCleanupRemovesLocalDraftAndStaleCloudCopy`、`recordingStateStaysInTheBottomDockInsteadOfReplacingSaveStatus`、`saveFailureThenReviewThenLocalSavedIsTheOnlyTopStatusPriority`。
- 本机按 `AGENTS.md` 未运行 Gradle、未启动 AVD/真机；本地仅做 Git 差量、XML 回读和 SHA-256 复算。
- 旧 head `98434d3` 的 `pull_request` run `46198293308` 已保全：`Contract freshness` 因旧快照 `5f5bffc6…` 与上游 `6fed0a41…` 不一致而红；合并新 master 后同一检查在新 head 转绿。旧稳定报告（188 tests / 0 failures / 14 skipped）仍保留在证据目录。

## 需求与验收映射 / Requirement & Acceptance Mapping

| 需求/验收项 | 证据 | 结果 |
| --- | --- | --- |
| A03：合并新 master 并清除重复契约/生成物差量 | `git diff --name-only origin/master..HEAD` 仅 10 个 A03 直接文件；contract/provenance/DTO/items/workflow 为零 | `PASS` |
| A03：笔记库空态、加载、读取失败/重试与搜索无命中条件 | `NoteA03StateMatrixTest` 8 个用例 + stable XML | `PASS`（API 34 Compose） |
| A03：上传记录默认折叠，完整记录从“更多”打开 | `NoteA03CleanupTest.ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList`、`NoteA03StateMatrixTest` 上传历史用例 | `PASS`（API 34 Compose） |
| A03：单篇异常只显示关联任务，失败/冲突有真实重试入口 | `failedUploadCanRetryFromTheNotesOwnHistory`、`conflictNoticeOpensHistoryAndPointsAtExplicitResolution`、`singleNoteFailureOpensOnlyItsAssociatedUploadRecord` | `PASS`（API 34 Compose） |
| A03：保存失败原因、保存状态、录音状态不被清理删除 | `NoteA03CleanupTest` 6 个用例、`recordingStateStaysInTheBottomDockInsteadOfReplacingSaveStatus` | `PASS`（API 34 Compose） |
| A03：不猜接口、不手改生成契约 | 契约/DTO/workflow 零差量；`Contract freshness`、`Contract codegen freshness` 均 success | `PASS` |
| A03：真实设备、断网重连、多窗口与 OEM 输入法 | 本机无真机/平板环境；当前只有 API 34 stable emulator 证据 | `NOT-VERIFIED` / `BLOCKED` |
