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

## 本轮测试与修复提交

| 用途 | 完整 SHA | 说明 |
| --- | --- | --- |
| 初始测试提交 | `ff46fdc2e0ae01d2fb2697ce292da574cbf336cd` | 首次 RED；A10 搜索在初始等待阶段超时，不能作为“空命中提示”的有效 RED，已被下一提交替代 |
| 有效 RED 测试提交 | `c6f5b4124a4508719f029c2a976bf83bd33f2338` | 搜索先完成种子行组合，并补首次/二次失败日志与恢复后保留断言 |
| 生产修复提交 | `c4f81a84d6069a59aa44d64fbff783a032893760` | 补齐列表文案/加载态、同步详情关联入口、上传记录加载态与 `PimNoteRead` 日志 |
| 最终候选提交 | `50dbe4a074a5f2a65be4645d9d408cf260b6f5b7` | A03/A10 定向 GREEN 与隔离同篇上传 GREEN 均绑定此 SHA；仅在其后追加本文档提交 |

所有 Android 构建和模拟器运行都在 GitHub Actions 完成；本机没有执行 Gradle、AVD 或真机。

## 独立复审

独立复审在早期测试 SHA `3aee41d46a01192698a63d0faebfd8da0089202c` 上返回 `NO`，指出：
未合并语义树上的 `note-duration` 断言、A10 搜索在初始等待阶段超时、缺少首次失败日志与成功重试后
保留断言、以及组件页无法证明真实 `noteId/jobId`。对应处置为：

- 两处 `note-duration` 断言已使用 `useUnmergedTree = true`。
- A10 搜索先等待种子记录完成组合，再执行空命中断言；`c6f5b41` 的 RED 已执行到
  `notes-no-results` 缺口。
- 增加首次 `attempt=1`、第二次 `attempt=2` 日志断言，以及成功重试后 `readFailures`
  保留断言。
- 真实入口证据改由固定 API 的 `NativeNoteUploadTest` 提供，回读真实 `noteId/jobId/versionId`。
- 最终 SHA 的增量复审会话未在本次运行内返回结论，故不把“复审通过”写成事实；只记录已实际
  采纳的退回项和对应 GREEN 原件。

## 有效 RED

run [`46718111345`](https://github.com/2746267826/pim-android/actions/runs/46718111345)，head
`c6f5b4124a4508719f029c2a976bf83bd33f2338`，stable job `142895834699`，artifact
[`instrumented-test-reports-46718111345`](https://github.com/2746267826/pim-android/actions/runs/46718111345/artifacts/15526543443)。

XML `TEST-emulator-5554 - 14-_app-.xml`：
`tests=219, failures=11, errors=0, skipped=18, time=303.319`。其中 10 条是本任务缺口，
1 条是既有 A04 用例；没有把 skipped 计为通过。

| 具名用例 | RED 断言/现象 |
| --- | --- |
| `NoteA03CleanupTest.ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList` | 仍出现“点选后才下载并校验到本机”旧云端说明 |
| `NoteA03CleanupTest.syncDetailOpensOnlyTheAssociatedUploadAndRetriesTheSameJob` | 同步详情缺少 `note-list-status-upload-history-*` |
| `NoteA03CleanupTest.loadingLibraryShowsExplicitProgressAndKeepsCreationDisabled` | 缺少 `notes-loading` |
| `NoteA03CleanupTest.emptyLibraryOffersTheStartingPointAndCreates` | 缺少 `notes-empty` |
| `NoteA03CleanupTest.searchMissKeepsTheTypedConditionAndUsesPlainCopy` | 仍显示“搜索本机笔记” |
| `NoteA03CleanupTest.loadingUploadHistoryShowsProgressInsteadOfAnEmptyClaim` | 缺少 `note-upload-loading` |
| `A10ListStateAcceptanceTest.secondRefreshFailureKeepsLongListOrderAndVisibleAnchor` | 抓不到首次 `PimNoteRead` 刷新失败日志 |
| `A10ListStateAcceptanceTest.searchMissKeepsTheTypedConditionAndRestoresOnClear` | 缺少 `notes-no-results`，已执行到空命中提示断言 |
| `A10ListStateAcceptanceTest.emptyLibraryShowsStartingPointAndCreatesThroughTheProductionEntry` | 缺少 `notes-empty` |
| `A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` | 仍等待旧文案“没有匹配的本机笔记”，新文案未实现 |

既有、与本任务无关的 RED：
`A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList` 在 20 秒
`ComposeTimeoutException` 超时（`A02A04AcceptanceRedTest.kt:436`）。它在接单基线和所有后续
运行中均失败，不由本轮文案/入口修复引入。

## GREEN

生产修复后先取 A03/A10 定向原件：

- run [`46733431687`](https://github.com/2746267826/pim-android/actions/runs/46733431687)，
  head `50dbe4a074a5f2a65be4645d9d408cf260b6f5b7`，job `142950738006`，success；
  artifact [`isolated-forensics-a04-search-46733431687`](https://github.com/2746267826/pim-android/actions/runs/46733431687/artifacts/15536660245)。
- XML：`tests=14, failures=0, errors=0, skipped=0, time=22.642`。
- checkout：Android `50dbe4a...`，tree `95b58eb423df5b653db6c1a9e62708a30420b50d`，
  API `11bbd7bc2456769891575ecc64ceb454189a8af9`，harness `8e8dfbe0d8d570a301a164449568e636508b7a99`。

同一 final SHA 的全量 stable：
run [`46733408140`](https://github.com/2746267826/pim-android/actions/runs/46733408140)，
stable job `142955921613`，artifact
[`instrumented-test-reports-46733408140`](https://github.com/2746267826/pim-android/actions/runs/46733408140/artifacts/15535937846)。
XML 为 `tests=219, failures=1, errors=0, skipped=18, time=204.026`；唯一失败仍是既有
`A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList` 的 20 秒超时。
`resolve-version`、`Contract freshness`、`Contract codegen freshness`、`build-android`、
`build-shell-android` 均成功；`Connected tests (stable)` 失败使 `CI Gate` 红、`release` skipped。
因此本轮不能声称整条 CI 绿。

A03 `NoteA03CleanupTest` 11/11、A10 `A10ListStateAcceptanceTest` 3/3 全通过；
`A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` 也通过。关键具名结果：

- `ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList`：普通列表无重复头/常驻上传列表；
  “更多 → 上传记录”仍能打开完整记录。
- `singleNoteFailureOpensOnlyItsAssociatedUploadRecord`：单篇异常只显示本篇关联记录。
- `syncDetailOpensOnlyTheAssociatedUploadAndRetriesTheSameJob`：同步详情 → 关联记录 →
  同一失败任务的页面重试回调；同时保留失败原因和录音状态。
- `loadingLibraryShowsExplicitProgressAndKeepsCreationDisabled`、
  `emptyLibraryOffersTheStartingPointAndCreates`、
  `loadingUploadHistoryShowsProgressInsteadOfAnEmptyClaim`：加载态/空库/上传记录加载态。
- `secondRefreshFailureKeepsLongListOrderAndVisibleAnchor`：二次刷新失败后 12 篇长列表顺序、
  正文、首个可见行不变，失败条原位重试后读回新增笔记；日志抓取到
  `PimNoteRead: note-read-failure scope=Refresh reason=文件损坏或存储不可用 attempt=1`
  与 `attempt=2`，成功后 `readFailures` 仍保留两次记录。
- `searchMissKeepsTheTypedConditionAndRestoresOnClear`：搜索空命中保留关键词和独立提示，
  LazyColumn 键索引为 `-1`，清空后恢复两篇笔记。
- `libraryLoadFailureOffersInPlaceRetry`：
  旧“本机”空命中文案不再出现，新空态文案与重试入口可用。

## 隔离同篇上传

固定 API 与真实页面同 SHA 运行：

- run [`46737490822`](https://github.com/2746267826/pim-android/actions/runs/46737490822)，
  job `142965247161`，success；artifact
  [`isolated-forensics-a04-search-46737490822`](https://github.com/2746267826/pim-android/actions/runs/46737490822/artifacts/15536713547)。
- `NativeNoteUploadTest.sameNoteFailureOpensAssociatedUploadHistoryAndRetriesTheSameJob`：
  `tests=1, failures=0, errors=0, skipped=0, time=17.148`，用例耗时 15.861 秒。
- checkout：Android `50dbe4a074a5f2a65be4645d9d408cf260b6f5b7`，tree
  `95b58eb423df5b653db6c1a9e62708a30420b50d`，API
  `11bbd7bc2456769891575ecc64ceb454189a8af9`，harness
  `8e8dfbe0d8d570a301a164449568e636508b7a99`。
- QA summary：先对 `versionId=b15e0337-279a-443b-a257-be0a03da73ba` 注入持续 503；
  页面失败后打开本篇关联记录，再从卡片原位重试；清除故障后同一任务完成。
  `completedCalls=1`、`faultedCalls=1`、`receivedParts=4`。
- 实际身份：`noteId=69eea83c-32f3-4a1e-8a83-48f4b20c931d`，
  `jobId=ce18e0a8-e9d7-4e51-8896-bf24c222cbae`，
  `versionId=b15e0337-279a-443b-a257-be0a03da73ba`，`revision=1`。
  主机事件明确记录 `same-note-retry note=... job=... version=... revision=1`。
- 隔离脚本的 `run-as com.pim.app` 截图归档失败，`screenshots.tar` 只含
  `run-as: unknown package: com.pim.app`；本项截图未取得，不作为通过依据。

## 需求逐项结果

| 项 | 结果 | 证据 |
| --- | --- | --- |
| A03 列表/编辑页重复文案清理 | PASS | A03 11/11；`ordinaryLibrary...`、`searchMiss...`、`editorCleanup...` |
| E02 上传记录默认折叠、更多入口、单篇关联 | PASS | `ordinaryLibrary...`、`singleNoteFailure...`、`syncDetail...`、隔离同篇用例 |
| E02 真实同步详情 → 关联记录 → 同 job 重试 | PASS | 隔离 run `46737490822`，`noteId/jobId/versionId` 已回读 |
| A03 原始错误与录音状态保留 | PASS（组件页） | `syncDetail...` 同时断言失败原因与“正在录音”；真实录音设备未验证 |
| A10 首读加载 | PASS（组件页） | `loadingLibraryShowsExplicitProgressAndKeepsCreationDisabled`、`notes-loading` |
| A10 空库可新建 | PASS | `emptyLibraryShowsStartingPointAndCreatesThroughTheProductionEntry` |
| A10 失败原因、日志、原位重试、后续成功 | PASS | `secondRefreshFailure...` + `PimNoteRead` 原件 |
| A10 二次刷新失败保留长列表顺序/位置 | PASS | `secondRefreshFailure...`（12 篇、anchor 不变） |
| A10 搜索空命中保留条件 | PASS | `searchMissKeepsTheTypedConditionAndRestoresOnClear` |
| A05 文件夹/标签/回收站 | BLOCKED | 当前契约无对应原生笔记端点/字段 |
| 真机交互/真实麦克风/真实设备布局 | NOT-VERIFIED | 本机与 CI 均未使用真机；需获准设备逐条补 |

## A05 契约结论

固定快照为 `pim-api@11bbd7bc2456769891575ecc64ceb454189a8af9`，
`contract/openapi.json` SHA-256
`ac6a77a8c343a29ee5df93f197c1ba5f2c4753c361259043cd4c459a8a4b1d27`。
`/api/v1/native-notes`（`contract/openapi.json:44343`）只有 `offset` / `limit`；
`NativeNoteSummaryDto`（`contract/openapi.json:15821`）没有 folder、tag、trash 字段；
`/api/v1/files/folders`（`contract/openapi.json:36733`）属于文件模块，不是原生笔记目录。
因此 A05 的完整目录、标签、回收站和移动/恢复行为均为 `BLOCKED`：需要 `pim-api` 先实现并更新
`contract/openapi.json`，客户端再刷新快照接入；本轮没有手写契约外接口，也没有用文件文件夹冒充
原生笔记目录。

## 未验证与限制

- `A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList` 既有 20 秒超时仍使
  full stable 和 `CI Gate` 为红；本轮没有修改它，也没有把 Gate 描述为通过。
- A05 目录/标签/回收站 `BLOCKED`；A08 平板布局不属本轮范围。
- 真机、真实麦克风、中文 IME、`MOCK_LOCATION` 未验证；需要获准真机按用例逐条补。
- 隔离同篇上传的截图归档失败；noteId/jobId/versionId 与 QA events 仍由 XML 和 summary 证明。
- 上传记录“读取失败后的重新读取”未纳入本轮断言；本轮只验证加载态、默认折叠和关联/重试入口。

## 复现

```sh
# 全量 stable（本仓库 CI；不在本机跑 Gradle）
gh workflow run ci.yml --ref codex-linux/a03-e02-a10-acceptance

# A03/A10 定向 + 固定 Test API 的隔离同篇上传
gh workflow run a02-07-forensics.yml \
  --ref codex-linux/a04-harness-source-update-forensics \
  -f suite=a04-search \
  -f android_sha=50dbe4a074a5f2a65be4645d9d408cf260b6f5b7 \
  -f api_sha=11bbd7bc2456769891575ecc64ceb454189a8af9 \
  -f test_classes='com.pim.app.notes.NativeNoteUploadTest#sameNoteFailureOpensAssociatedUploadHistoryAndRetriesTheSameJob'
```

`a02-07-forensics.yml` 只从已有分支触发，未修改任何 workflow 或门禁。候选分支
`codex-linux/a03-e02-a10-acceptance` 已推送；未直推 `master`，未创建替代 PR，集成与 QA 送审由负责人控制。
