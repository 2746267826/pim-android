## 技术修改 / Technical changes

- 修复 QA review `6152147647` 的 Important：`NoteFileStore.entries()` 不再用 `root.listFiles().orEmpty()` 把根目录 EACCES/I/O 失败伪装成空库。根目录确定不存在才返回空列表；根路径非目录或 `listFiles()` 返回 `null` 时抛错。`NoteRepository.initialize()` 只在 `loaded && !loadFailed` 时短路，失败后同进程重试会真正重读存储；失败状态为 `loaded=false`、`loadFailed=true`，`reload()` 失败保留已有可信 `entries/documents` 并标记读取失败。
- 新增 `NoteStorageUnreadableRootTest`（Robolectric，真实 POSIX `--x------`）覆盖缺失/空/非目录根、不可枚举时抛错而非空列表、故障期间 `note.json` 字节与 fileKey/目录摘要不变、同一实例恢复读回原 note、同进程重复 `initialize()` 重试、`reload()` 失败保留旧状态。
- 新增 `NoteStorageFailureRetryUiTest`，走正式 `NativeNotesActivity` Hilt 入口与真实应用私有目录：覆盖原库读取失败后错误 banner/“重新读取”/无空态/新建不可用，恢复后同一 Activity 的同一按钮恢复原 note；以及上传历史读取失败后原 job 与固定材料保留，恢复后同一弹窗按原 job ID 读回。
- 相对 `origin/master@6202dcaae0d2d2c0a5e21b1d186424c1153cad1a` 仅 14 个 A03 直接文件、733 insertions / 34 deletions。`contract/openapi.json`、`contract/provenance.json`、`core/contract/ContractModels.kt`、items 夹具、`scripts/`、`.github/`、workflow 与门禁均为零差量；没有手改自动生成契约、来源或 DTO。
- 新 head `48067aed1199456de16680350f463eb78a258664`（tree `0b4e73365a6e8db405772a52d04821cbf46fd43a`）。QA 修复提交：`9c4ed9c8`、`84b4e11c`、`7da8d61a`、`7de26dc9`、`48067aed`。

## 功能变化 / Feature changes

- 笔记库读取失败不再显示“从一页空白开始”，也不会开放新建覆盖性新篇；页面显示“本地记录暂时无法读取，原文件保留。”和“重新读取”，原有笔记、ID、标题、正文、照片/手写材料与录音状态保留。
- 根目录权限/枚举故障解除后，从原笔记列表页点同一“重新读取”即可恢复，无需重启 Activity；恢复后原 note ID 和正文可重新打开读回，新建入口恢复。
- 上传历史在 `note-uploads` 根目录不可枚举时显示读取失败与原文件保留提示；原 job、固定材料 `localVersion` 和修订可见，解除后从同一弹窗“重新读取”按原 job ID 读回，不误报“暂无上传记录”。
- 既有 A03 页面清理语义保留：重复标题/常驻上传列表已移除，完整上传记录默认折叠在“更多 → 上传记录”，单篇异常只打开关联记录；读取中、读取失败、搜索无命中、保存失败原因和录音状态继续按原优先级展示。

## 如何体验 / How to try it

1. 打开“笔记”：有记录时直接显示列表；空库仅显示“从一页空白开始”的必要引导，不出现重复“笔记”标题或“本机 · 离线记录”等文案。
2. 当本地笔记目录暂时不可枚举时：页面显示“本地记录暂时无法读取，原文件保留。”和“重新读取”，不显示空库引导，新建按钮不可用；原笔记仍在页面上。
3. 恢复目录权限后点“重新读取”：同一页面恢复原笔记列表，原 note ID/标题/正文可打开读回，新建入口恢复。
4. 打开“更多 → 上传记录”：完整上传任务在弹窗内；读取中显示“正在读取上传记录…”，读取失败显示错误与“重新读取”，不会显示“暂无上传记录”。
5. 上传历史读取失败时原 job 和“r<revision>”固定材料仍在；恢复后点同一“重新读取”，同一 job ID 和固定材料回执可见。

## 测试 / Tests

- 正式 PR event：`pull_request` run [46913394079](https://github.com/2746267826/pim-android/actions/runs/46913394079) attempt 2，head `48067aed1199456de16680350f463eb78a258664`；checkout 为 PR merge ref `e94e12a36046c2c343f17b3bac8c04ecd060588b`（双亲 `6202dcaa`、`48067aed`，tree `0b4e7336` 与 head tree 相同）。
- 必需 job 全部 success：`resolve-version` `143589029490`、`Contract freshness` `143589096749`、`Contract codegen freshness` `143589097854`、`build-shell-android` `143589031087`、`build-android` `143589098387`、`Connected tests (stable)` `143589028627`、`CI Gate` `143599289206`；`release` `143589034865` 按非 release PR 预期 skipped。
- `build-android / build` 成功执行 `:app:testDebugUnitTest`（log 中 `> Task :app:testDebugUnitTest` 与 `BUILD SUCCESSFUL`），新增 Robolectric 仓库/存储测试在该任务内通过；shell 构建亦成功。
- Stable API 34 artifact `15625784299`（`instrumented-test-reports-46913394079`，ZIP SHA-256 `380fff083c30396f272f6c8507ae0cd1f7ab7104554f76e9f23c9a865736a470`）；XML SHA-256 `573a6cf132cc8d2b7c56d7a1863a6074cc099dfc0735e814e11c4b940465297d`，设备 `emulator-5554 - 14`。
- XML 计数：204 tests / 187 passed / 0 failures / 0 errors / 17 skipped（环境前提未满足的 JUnit assumption；A03 与新增用例无 skip），time 220.637s，timestamp 2026-12-02T15:53:31。
- `NoteA03StateMatrixTest` 8/8 PASS：`emptyLibraryKeepsOnlyUsefulStartingCopy`、`loadingLibraryShowsProgressAndBlocksCreation`、`failedReadOffersRetryInsteadOfAskingForPageReopen`、`searchMissUsesPlainNoteLanguage`、`uploadHistoryReadFailureDoesNotClaimThereAreNoUploads`、`loadingUploadHistoryShowsProgressInsteadOfAnEmptyClaim`、`failedUploadCanRetryFromTheNotesOwnHistory`、`conflictNoticeOpensHistoryAndPointsAtExplicitResolution`。
- `NoteA03CleanupTest` 6/6 PASS：`ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList`、`singleNoteFailureOpensOnlyItsAssociatedUploadRecord`、`saveFailureDetailsShowLocalReasonAndRetryWithoutClaimingCloudSync`、`editorCleanupRemovesLocalDraftAndStaleCloudCopy`、`recordingStateStaysInTheBottomDockInsteadOfReplacingSaveStatus`、`saveFailureThenReviewThenLocalSavedIsTheOnlyTopStatusPriority`。
- 新增正式页面用例 2/2 PASS：`NoteStorageFailureRetryUiTest.libraryReadFailureKeepsOriginalNoteAndRetriesFromTheSamePage`、`NoteStorageFailureRetryUiTest.uploadHistoryReadFailureKeepsJobAndReloadsSameFixedMaterialFromTheDialog`。
- RED 保留：`46902621727`（`Files.getFileStore()` `SecurityException`，2 failures）、`46906804404`（上传卡片 traversal 语义，1 failure）、`46911298450`（缺 `assertTextContains` import，`:app:compileDebugAndroidTestKotlin` 失败）、`46913394079` attempt 1（runner 解析 Hilt 插件 Maven 瞬时失败，connected-only）；均保存日志/XML/JSON，未用旧 SHA 证明新 head。
- 本机按 `AGENTS.md` 未运行 Gradle、未启动 AVD/真机；本地仅做 Git 差量、XML 回读和 SHA-256 复算。

## 需求与验收映射 / Requirement & Acceptance Mapping

| 需求/验收项 | 证据 | 结果 |
| --- | --- | --- |
| QA Important：根目录 EACCES 不得伪装成空库 | `NoteStorageUnreadableRootTest` + 生产 `NoteFileStore.entries()` 修复 | `PASS` |
| 初始读取失败保持 `loaded=false`/`loadFailed=true`，新建不可用 | Robolectric 仓库用例 + 正式页面用例断言 `notes-empty` 不存在、`notes-create` 不可用 | `PASS` |
| 原笔记 ID/标题/正文/材料字节与录音状态不改 | `note.json` 字节、fileKey、目录摘要断言 + XML A03 录音/保存状态用例 | `PASS` |
| 解除故障后同页“重新读取”恢复，无需重启 Activity | `libraryReadFailureKeepsOriginalNoteAndRetriesFromTheSamePage` | `PASS`（API 34 Compose） |
| 上传历史 EACCES 保留原 job/材料并可同页重试 | `uploadHistoryReadFailureKeepsJobAndReloadsSameFixedMaterialFromTheDialog` + `NoteUploadRepository.reload()` | `PASS`（API 34 Compose） |
| 同进程重复 initialize/reload 不被失败或虚假 loaded 短路 | `repositoryKeepsFailedLoadUnloadedAndRetriesSameInstanceAfterPermissionRestore` | `PASS`（JVM task） |
| A03 StateMatrix 8/8、Cleanup 6/6 不回退 | stable XML 具名用例全部 PASS | `PASS`（API 34 Compose） |
| 契约、生成 DTO、items 夹具、workflow 零差量 | `git diff --name-only origin/master...HEAD -- contract scripts .github ...` 输出为空；两项 Contract freshness success | `PASS` |
| actual `pull_request` 全部门禁 | run `46913394079` attempt 2；resolve/build/shell/stable/CI Gate 全 success | `PASS` |
| 真机 OPPO/平板、断网重连、多窗口、OEM 输入法、`run-instrumented` full | 本机无真机/平板环境；只有 API 34 stable emulator 证据 | `NOT-VERIFIED` |
| 上传服务器逐文件回执 | 未伪造 `serverUpload` DTO；只证明原 job/固定材料/失败恢复 | `NOT-VERIFIED` |
