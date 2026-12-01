# A03 / E02 / A10 首批余项 Android 取证

## 取证身份

- 接单提交：#118 `8b2aa736cd432d61e8a4941e186ac880f1cc9711`
  （`fix(notes): persist the first recording save with the note`，2026-12-01 22:29:57 +0800）
- 本工作树：`/home/coder/orca/workspaces/pim-android/phase2-note-entry-and-upload`
- 候选分支：`codex-linux/a03-e02-a10-acceptance`
- 契约快照：`contract/provenance.json` 记录 `pim-api@11bbd7bc2456769891575ecc64ceb454189a8af9`，
  `contract/openapi.json` SHA-256 `ac6a77a8c343a29ee5df93f197c1ba5f2c4753c361259043cd4c459a8a4b1d27`
- 需求原文：
  - `A03-E02-页面清理与上传入口.md` 第 125–135 行（第二轮用户确认与定稿范围）
  - `A10-列表空态与加载反馈.md` 第 119–129 行（A10 确认汇总与实施交接）
  - `A05-笔记整理方式.md` 第 655–674 行（当前确认的产品规则）

## 历史提交范围

| 分支 / PR | 顶端提交 | 相对 master 的提交 | 差量 | 状态 |
| --- | --- | --- | --- | --- |
| #106 `codex-linux/a03-e02-page-cleanup` | `98434d35416489dce48d34d24a40e491d0ef3683` | `05fc18e`、`98434d3` | 10 文件、336 插入；新增 `NoteA03StateMatrixTest`（245 行），修改列表文案、首读失败重试、上传记录加载态 | OPEN，非 draft，未合并 |
| #111 `codex-linux/a03-e02-recovery-state` | `4e6165f81061ff38e512daad86afd7933d252a3e` | 14 个提交 | 30 文件、2729 插入；包含 #106 的 `20e2e3c`/`ebc48e1`，另含上传读取恢复、材料重读、契约刷新 | OPEN，非 draft，未合并 |
| #118 `codex-linux/a02-a04-android-first-wave` | `8b2aa736cd432d61e8a4941e186ac880f1cc9711`（本次接单） | `master..8b2aa73` 65 个提交 | 68 文件、8847 插入；含 `89bf3b5` A03/E02 清理、`76338a4`/`985a25f` 列表读取重试、`86dd860` 同篇同步恢复 | draft；远端 PR head 已前进到 `f67666c7`，本任务按接单 SHA 取证 |

关键差异：

1. #118 已有 `89bf3b5` 的“完整上传记录收进更多 → 上传记录”和编辑页清理，
   但没有携带 #106/#111 的 `NoteA03StateMatrixTest`，也没有携带 #106 的平实文案与显式加载文案。
2. #118 的列表首读/刷新失败模型比 #106 更强：`NoteLibraryLoadFailure` 区分
   `FirstRead` / `Refresh` / `Note`，`readFailures` 保留历史记录；这是 #118 的已实现优势，应直接取证，不回退到 #106 的单一 `loadFailed`。
3. #118 的上传记录对话框没有 #111 的 `onReload` 读取恢复入口；本任务不断言上传记录读取恢复，
   只断言已确认的“默认折叠、更多入口、单篇关联、真实任务重试”。

## 8b2aa73 既有可执行证据

Actions run `46668100674`（CI，`pull_request`，head `8b2aa736...`）：

- job `142715625914`：Connected tests (stable) 失败；原始 XML
  `TEST-emulator-5554 - 14-_app-.xml` 为 `tests=210, failures=1, errors=0, skipped=17`。
- 唯一失败：`A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList`
  （`ComposeTimeoutException`，20 s）。这是 #118 已知 A04 集成 RED，不属于 A03/E02/A10。
- 同一次运行中通过：
  - `NoteA03CleanupTest` 6/6：普通列表无重复头/常驻上传列表、单篇异常只开关联记录、
    保存失败详情、编辑页清理、录音状态留在底部、保存状态优先级。
  - `A02ListReadRetryAcceptanceTest` 3/3：单篇损坏原位重试、首读失败可重试、
    刷新失败保留行序与首个可见行。
  - `A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry`。
- `NativeNoteUploadTest` 在 stable 运行中被 `assumeTrue` 跳过（未提供 `nativeNotesQaApi`）；
  该类的同篇异常/页面重试证据需要在同 SHA 隔离 Test API 上单独跑。

## 现有实现与需求差异

| 编号 | 已实现 | 8b2aa73 可执行证据 | 缺口 |
| --- | --- | --- | --- |
| A03 文案清理 | 已移除“笔记”大标题、“本机 · 离线记录”、常驻长说明；编辑页已移除“本机原稿”、固定 Markdown 说明、过期云处理文案 | `NoteA03CleanupTest` 6/6 通过 | 列表仍写“搜索本机笔记”“没有匹配的本机笔记”“全程可以离线”；首读加载只有裸进度条，没有“正在读取记录…” |
| E02 上传入口 | 完整上传任务默认不出现在列表；右上角“更多 → 上传记录”可打开；单篇异常行有“查看上传记录” | `ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList`、`singleNoteFailureOpensOnlyItsAssociatedUploadRecord` 通过 | 同步详情展开后没有“查看关联上传记录”入口；没有用具名仪器用例断言详情 → 关联记录 → 真实 `jobId` 重试 |
| A03 编辑页 | 顶部保留保存状态/正文同步状态；失败详情可重试；录音在底部独立表达 | `editorCleanupRemovesLocalDraftAndStaleCloudCopy`、`recordingStateStaysInTheBottomDock...` 通过 | 本轮不新增编辑页业务行为，只复核现有证据 |
| A10 首读/空库 | 首读失败区分成功空库；空库有“从一页空白开始”和新建 FAB；失败有原因和“重试读取” | `A02ListReadRetryAcceptanceTest.firstListReadFailure...`、`A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` 通过 | 首次读取只有 `LinearProgressIndicator`，没有显式“正在读取记录…”；空库/加载没有稳定 testTag 供具名断言 |
| A10 刷新失败 | 已有列表更新失败保留 rows/documents；失败条在 LazyColumn 外，附“重试更新”；`readFailures` 保留历史 | `refreshFailureKeepsVisibleRowsAndPositionThenRetryRestoresCompleteOrderOnce` 通过 | 只覆盖一次刷新失败；没有覆盖“第二次刷新失败”后长列表行序与浏览位置仍不丢 |
| A10 搜索空命中 | 本地搜索空命中保留搜索词，清空后恢复列表 | 旧用例只断言“没有匹配的本机笔记” | 没有按新文案“没有匹配的笔记”断言条件保留；旧断言需随文案修改 |
| A10 失败日志 | `NotesState.readFailures` 保留 `scope/reason/attempt/noteId`，成功重试不清除 | `A02ListReadRetryAcceptanceTest` 断言失败记录保留 | 生产读取失败没有写入可抓取的 logcat；本轮补 `PimNoteRead` 日志并在测试输出中记录记录内容 |
| A05 目录/标签/回收站 | 当前 Android 原生笔记没有正式文件夹、标签、回收站 DTO/端点 | — | `contract/openapi.json` 的 `/api/v1/native-notes*` 无 folder/tag/trash 端点；按仓规不得手写接口，标为 `BLOCKED` |

## 本轮变更边界

- 只改 `NoteLibraryScreen.kt` 的已确认列表文案/加载态、同步详情关联入口；
  `NoteUploadSheets.kt` 增加详情内入口；`NoteUploadHistoryDialog.kt` 增加关联身份 testTag；
  `NoteRepository.kt` 增加失败日志。不新增接口、不改 DTO、不改 CI 门禁。
- 新增 A03/A10 具名仪器测试与隔离同篇异常测试；使用仓内既有 CI
  `.github/workflows/ci.yml` 的 `workflow_dispatch` / PR 入口取证，不新增或修改 workflow，
  不接入或绕过 `CI Gate`。
- 先以“测试提交”取得有效 RED，再提交修复取得 GREEN；RED/GREEN 均需绑定同一完整 SHA、
  运行 ID、原始 XML 与逐条未验证项。

## 待回填

- 测试提交 SHA、RED run/job/artifact、失败用例与断言。
- 修复提交 SHA、GREEN run/job/artifact、逐用例耗时与 XML。
- 隔离 Test API run（固定 `pim-api@11bbd7bc...`）的 summary、noteId/jobId/versionId。
- 真机逐条记录：本机不启动真机；获准设备条件、责任端与 `NOT-VERIFIED` 项。
