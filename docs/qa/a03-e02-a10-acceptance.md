# A03 / E02 / A10 首批余项 Android 取证

## 取证身份

- 迁移基线：#118 `e34d920041bd623b2cd272b2e4292e8ebdf74926`
  （`fix(notes): follow the original search hit while reading`，2026-12-02 00:36:35 +0800；
  已绿 CI run `46698345371`）
- 原接单快照：#118 `8b2aa736cd432d61e8a4941e186ac880f1cc9711`（旧取证分支基于此，仅作历史对照）
- 本工作树：`/home/coder/orca/workspaces/pim-android/phase2-note-entry-and-upload`
- 正式页分支：`codex-linux/a03-e02-a10-formal-page`
- 测试证据 head：`69f21f01afda0465d29b157f95e24373327adf39`
  （代码候选 `8bc4b3e0d1add9b3ef4e8908dfadd1c8f5dbe0a8`，其上追加仅改本文档的提交，不改变代码树）
- RED 分支：`codex-linux/a03-e02-a10-red-e34`，
  head `c3006a5f6408e0a08e404ee6f11d184bd9c0fb19`
- 契约快照：`contract/provenance.json` 记录 `pim-api@11bbd7bc2456769891575ecc64ceb454189a8af9`，
  `contract/openapi.json` SHA-256 `ac6a77a8c343a29ee5df93f197c1ba5f2c4753c361259043cd4c459a8a4b1d27`
- 需求原文：
  - `A03-E02-页面清理与上传入口.md` 第 125–135 行
  - `A10-列表空态与加载反馈.md` 第 119–129 行
  - `A05-笔记整理方式.md` 第 655–674 行

## 历史提交范围

| 分支 / PR | 顶端提交 | 相对 master 的提交 | 差量 | 状态 |
| --- | --- | --- | --- | --- |
| #106 `codex-linux/a03-e02-page-cleanup` | `98434d35416489dce48d34d24a40e491d0ef3683` | `05fc18e`、`98434d3` | 10 文件、336 插入；新增 `NoteA03StateMatrixTest`（245 行），修改列表文案、首读失败重试、上传记录加载态 | OPEN，非 draft，未合并 |
| #111 `codex-linux/a03-e02-recovery-state` | `4e6165f81061ff38e512daad86afd7933d252a3e` | 14 个提交 | 30 文件、2729 插入；包含 #106 的 `20e2e3c`/`ebc48e1`，另含上传读取恢复、材料重读、契约刷新 | OPEN，非 draft，未合并 |
| #118 `codex-linux/a02-a04-android-first-wave` | `e34d920041bd623b2cd272b2e4292e8ebdf74926`（本次迁移基线；旧接单为 `8b2aa736cd432d61e8a4941e186ac880f1cc9711`） | `master..e34d920` 77 个提交 | 77 文件、11473 插入、163 删除；在接单快照上补齐 A04-06 搜索缓存与阅读返回 | draft；基线 CI run `46698345371` 绿，远端后续 head 为 `d39be79` |

关键差异：

1. #118 已有 `89bf3b5` 的“完整上传记录收进更多 → 上传记录”和编辑页清理，
   但没有携带 #106/#111 的 `NoteA03StateMatrixTest`，也没有携带 #106 的平实文案与显式加载文案。
2. #118 的列表首读/刷新失败模型比 #106 更强：`NoteLibraryLoadFailure` 区分
   `FirstRead` / `Refresh` / `Note`，`readFailures` 保留历史记录；这是 #118 的已实现优势，应直接取证，不回退到 #106 的单一 `loadFailed`。
3. #118 的上传记录对话框没有 #111 的 `onReload` 读取恢复入口；本任务不断言上传记录读取恢复，
   只断言已确认的“默认折叠、更多入口、单篇关联、真实任务重试”。

## 旧 1588e1c XML 与 A10 三例判定

run `46694194357`（旧 `a03-e02-a10-acceptance` 分支，head
`1588e1c8e9c3e090881d376e08944cdcc10bddda`）的 stable job `142809629314` 原始 XML 见
artifact `15514777706`：`tests=218, failures=9, errors=0, skipped=18, time=395.544`。

| 失败用例 | XML 现象 | 判定 |
| --- | --- | --- |
| `A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList` | 20 秒超时 | 旧 #118 A04 基线红；`e34d920` 已修，迁移后 PASS |
| `A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` | 20 秒超时，仍在等旧文案 | 真实文案缺口；本轮 RED 保留并修复 |
| `A10ListStateAcceptanceTest.secondRefreshFailureKeepsLongListOrderAndVisibleAnchor` | `expected d9987b90... but was 5019e450...` | 测试先滚到顶部点“更多→刷新”，把视口移走；属正式入口等待/导航问题，不是业务锚点丢失 |
| `A10ListStateAcceptanceTest.searchMissKeepsTheTypedConditionAndRestoresOnClear` | 30 秒超时于 `A10ListStateAcceptanceTest.kt:182` | 等待屏幕外的种子行进入组合；属夹具等待问题 |
| `A10ListStateAcceptanceTest.emptyLibraryShowsStartingPointAndCreatesThroughTheProductionEntry` | 30 秒超时于 `:90`，缺 `notes-empty` | 真实空态入口缺口 |
| `NoteA03CleanupTest.emptyLibraryOffersTheStartingPointAndCreates` | 缺 `notes-empty` | 真实 |
| `NoteA03CleanupTest.syncDetailOpensOnlyTheAssociatedUploadAndRetriesTheSameJob` | 缺 `note-list-status-upload-history-*` | 真实 |
| `NoteA03CleanupTest.searchMissKeepsTheTypedConditionAndUsesPlainCopy` | 缺 `notes-no-results`，仍显示“搜索本机笔记” | 真实 |
| `NoteA03CleanupTest.loadingLibraryShowsExplicitProgressAndKeepsCreationDisabled` | 缺 `notes-loading` | 真实 |

结论：`1588e1c` 的 3 条 A10 失败里，锚点与搜索种子等待是测试入口/夹具问题，空态是真实缺口；
`NoteA03` 四条与 A02 就地重试是真实业务缺口。迁移后的 RED 只保留后一类。

## 旧 8b2aa73 基线（历史对照）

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
| 迁移基线 | `e34d920041bd623b2cd272b2e4292e8ebdf74926` | #118 已绿；在其上重新取证，不沿用旧 `8b2aa73` 基线 |
| 初始测试提交 | `59a06fad4f284179c822c6dcaced59944e9b3a84` | 首次 RED；A10 仍用菜单导航，不能区分“正式入口等待”与业务缺口，已被下一提交收紧 |
| 有效 RED 测试提交 | `c3006a5f6408e0a08e404ee6f11d184bd9c0fb19` | A10 先等种子/条目再断言；补首次/二次失败日志、锚点与可见原因断言；A02 就地重试等旧文案 |
| 生产修复提交 | `54f989534d0ee295d15e7726f04b8ebe512946d3` | 列表文案/加载态/空态/搜索空提示、同步详情关联入口、上传记录加载态、`PimNoteRead` 日志 |
| 搜索列表断言 | `67490ecc22bef2a39ff5ec1460596c85a2b2e800`、`3e973b0c54cbaa85dc649afceabd09ecc5728efd`、`8bc4b3e0d1add9b3ef4e8908dfadd1c8f5dbe0a8` | 先等旧搜索结果退出组合，再按 LazyColumn 键索引断言空命中与恢复 |
| 测试证据 head | `69f21f01afda0465d29b157f95e24373327adf39` | 正式页 CI run `46745818192` 绑定此 head；其后的文档提交不改代码树 |

所有 Android 构建和模拟器运行都在 GitHub Actions 完成；本机没有执行 Gradle、AVD 或真机。

## 独立复审

独立复审在上一轮取证分支的早期测试 SHA `3aee41d46a01192698a63d0faebfd8da0089202c` 上返回 `NO`，指出：
未合并语义树上的 `note-duration` 断言、A10 搜索在初始等待阶段超时、缺少首次失败日志与成功重试后
保留断言、以及组件页无法证明真实 `noteId/jobId`。对应处置为：

- 两处 `note-duration` 断言已使用 `useUnmergedTree = true`。
- A10 搜索先等待种子记录完成组合，再滚到种子行并执行空命中断言；`c3006a5` 的 RED
  已执行到 `notes-no-results` 缺口。
- 增加首次 `attempt=1`、第二次 `attempt=2` 日志断言，以及成功重试后 `readFailures`
  保留断言。
- 真实入口证据改由固定 API 的 `NativeNoteUploadTest` 提供，回读真实 `noteId/jobId/versionId`。
- A10 刷新测试改用 `A02ListReadRetryAcceptanceTest` 的正式列表夹具（生产导航 + 真仓库 +
  磁盘故障），不再为了点“更多→刷新”把视口移回顶部；失败前 `clearLogcat`，断言日志新鲜度与
  页面可见原因，避免把导航副作用误判成业务锚点丢失。
- `1588e1c` 旧 XML 已逐条重判：A10 锚点/搜索种子等待属测试入口问题，空态与 A03 缺口属真实业务缺口。
- 最终 SHA 的增量复审会话未在本次运行内返回结论，故不把“复审通过”写成事实；只记录已实际
  采纳的退回项和对应 GREEN 原件。

## 有效 RED（e34d920）

run [`46746427949`](https://github.com/2746267826/pim-android/actions/runs/46746427949)，head
`c3006a5f6408e0a08e404ee6f11d184bd9c0fb19`，stable job `142997426176`，artifact
[`instrumented-test-reports-46746427949`](https://github.com/2746267826/pim-android/actions/runs/46746427949/artifacts/15541929706)。

XML `TEST-emulator-5554 - 14-_app-.xml`：
`tests=225, failures=10, errors=0, skipped=21, time=348.106`。10 条全部是真实业务缺口；
没有 harness 超时，也没有旧 A04 用例失败。

| 具名用例 | RED 断言/现象 |
| --- | --- |
| `A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` | 20 秒超时，仍在等旧文案“没有匹配的本机笔记” |
| `A10ListStateAcceptanceTest.secondRefreshFailureKeepsLongListOrderAndVisibleAnchor` | `PimNoteRead` 日志为空，首次刷新失败没有可回查日志 |
| `A10ListStateAcceptanceTest.searchMissKeepsTheTypedConditionAndRestoresOnClear` | 缺少 `notes-no-results` |
| `A10ListStateAcceptanceTest.emptyLibraryShowsStartingPointAndCreatesThroughTheProductionEntry` | 缺少 `notes-empty` |
| `NoteA03CleanupTest.emptyLibraryOffersTheStartingPointAndCreates` | 缺少 `notes-empty` |
| `NoteA03CleanupTest.ordinaryLibraryHasNoRepeatedHeaderOrResidentUploadList` | 仍出现“点选后才下载并校验到本机”旧云端说明 |
| `NoteA03CleanupTest.syncDetailOpensOnlyTheAssociatedUploadAndRetriesTheSameJob` | 同步详情缺 `note-list-status-upload-history-*` |
| `NoteA03CleanupTest.searchMissKeepsTheTypedConditionAndUsesPlainCopy` | 仍显示“搜索本机笔记” |
| `NoteA03CleanupTest.loadingUploadHistoryShowsProgressInsteadOfAnEmptyClaim` | 缺少 `note-upload-loading` |
| `NoteA03CleanupTest.loadingLibraryShowsExplicitProgressAndKeepsCreationDisabled` | 缺少 `notes-loading` |

`resolve-version`、`Contract freshness`、`Contract codegen freshness`、`build-android`、
`build-shell-android` 均成功；`Connected tests (stable)` 与 `CI Gate` 因上述 10 条真实缺口为红。
这是预期的 RED，不作为通过证据。

## GREEN（e34d920）

正式页 run [`46745818192`](https://github.com/2746267826/pim-android/actions/runs/46745818192)，
head `69f21f01afda0465d29b157f95e24373327adf39`，stable job `142995232660`，artifact
[`instrumented-test-reports-46745818192`](https://github.com/2746267826/pim-android/actions/runs/46745818192/artifacts/15540692255)。

XML `TEST-emulator-5554 - 14-_app-.xml`：
`tests=225, failures=0, errors=0, skipped=21, time=231.294`。`resolve-version`、
`Contract freshness`、`Contract codegen freshness`、`build-android`、`build-shell-android`
均成功；connected stable 成功；`CI Gate` job `143007765098` success；`release` 因
`workflow_dispatch` 非 `master` 而 skipped（不是失败）。

代码候选为 `8bc4b3e0d1add9b3ef4e8908dfadd1c8f5dbe0a8`（tree
`634532acce90a8a9fd20d4a6f0037cf680c92f2d`）；正式页 head `69f21f0` 只在其上追加本文档，
APK 与测试代码树未变。

A03 `NoteA03CleanupTest` 11/11、A10 `A10ListStateAcceptanceTest` 3/3 全部 PASS；
`A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` 与
`libraryOpensFullTextSearchFromTheNoteList` 也 PASS；`A02ListReadRetryAcceptanceTest` 3/3 PASS。
关键具名结果：

- `secondRefreshFailureKeepsLongListOrderAndVisibleAnchor`（1.385 s）：先 `clearLogcat`，
  第一次失败后断言首个可见行仍是原 anchor，`PimNoteRead` 出现 `attempt=1`；原位重试后
  出现 `attempt=2`，并把 `refreshFailure.reason` 原文断言为页面可见文本；12 篇顺序、正文、
  首次/二次失败后的 anchor 均不变；成功重试后 `readFailures` 仍保留 `[1, 2]`。
- `searchMissKeepsTheTypedConditionAndRestoresOnClear`（1.111 s）：空命中显示
  `notes-no-results`，保留输入“不存在的标题”，LazyColumn 键索引对两篇种子均为 `-1`；
  清空后两篇按原 key 恢复。
- `emptyLibraryShowsStartingPointAndCreatesThroughTheProductionEntry`（0.955 s）：
  `notes-empty` 与“从一页空白开始”可见，经 `notes-create` 进入正式编辑页并只产生一篇笔记。
- `NoteA03CleanupTest` 11/11：普通列表无重复头/常驻上传列表，“更多 → 上传记录”仍可打开；
  同步详情 → 关联记录 → 同一失败任务原位重试；加载/空库/搜索空提示/上传加载态；
  原始错误原因与“正在录音”状态保留。
- `NativeNoteUploadTest` 的 8 条在 stable 中 skipped（未提供 `nativeNotesQaApi`，属预期）；
  真实入口与版本级 fault 由下一节隔离 run 证明。

## 隔离同篇上传（版本级 fault）

固定 API 与正式页同 head 运行：

- run [`46749875658`](https://github.com/2746267826/pim-android/actions/runs/46749875658)，
  job `143009840053`，success；artifact
  [`isolated-forensics-a04-search-46749875658`](https://github.com/2746267826/pim-android/actions/runs/46749875658/artifacts/15542213772)。
- XML `TEST-emulator-5554 - 14-_app-.xml`：
  `NativeNoteUploadTest.sameNoteFailureOpensAssociatedUploadHistoryAndRetriesTheSameJob`
  为 `tests=1, failures=0, errors=0, skipped=0, time=17.971`，用例耗时 16.790 秒。
- checkout：Android `69f21f01afda0465d29b157f95e24373327adf39`，tree
  `c97ce3ec73a248ff9ac7f88d22c43aca6a628350`，API
  `11bbd7bc2456769891575ecc64ceb454189a8af9`，harness
  `8e8dfbe0d8d570a301a164449568e636508b7a99`。
- 版本级故障：`fault?kind=part&versionId=b6bd55a1-dab6-424a-a1ce-114241720e3a&count=0`
  （持续 503）；主机记录 `fault kind=part count=-1 version=b6bd55a1...` 与
  `rewrite-503 part version=b6bd55a1... faultedCalls=1`。页面显示
  “服务器暂时未确认保存”；从同步详情打开本篇关联记录，清除故障后从卡片原位重试。
- 实际身份：`noteId=a9de18d8-9564-4fec-8586-a55e5292fb04`，
  `jobId=691928d8-05b6-44a0-891f-8546b6deb89d`，
  `versionId=b6bd55a1-dab6-424a-a1ce-114241720e3a`，`revision=1`。
  主机事件记录 `same-note-retry note=a9de18d8... job=691928d8... version=b6bd55a1... revision=1`；
  `completedCalls=1`、`faultedCalls=1`、`receivedParts=4`。
- 隔离脚本的 `run-as com.pim.app` 截图归档仍失败，`screenshots.tar` 只含
  `run-as: unknown package: com.pim.app`，不是有效 tar；本项截图未取得，不作为通过依据。

## 需求逐项结果

| 项 | 结果 | 证据 |
| --- | --- | --- |
| A03 列表/编辑页重复文案清理 | PASS | GREEN run `46745818192`，A03 11/11；`ordinaryLibrary...`、`searchMiss...`、`editorCleanup...` |
| E02 上传记录默认折叠、更多入口、单篇关联 | PASS | `ordinaryLibrary...`、`singleNoteFailure...`、`syncDetail...`、隔离同篇用例 |
| E02 真实同步详情 → 关联记录 → 同 job 重试 | PASS | 隔离 run `46749875658`，`noteId/jobId/versionId/revision` 已回读 |
| A03 原始错误与录音状态保留 | PASS（组件页） | `syncDetail...` 同时断言失败原因与“正在录音”；真实录音设备未验证 |
| A10 首读加载 | PASS（组件页） | `loadingLibraryShowsExplicitProgressAndKeepsCreationDisabled`、`notes-loading` |
| A10 空库可新建 | PASS | `emptyLibraryShowsStartingPointAndCreatesThroughTheProductionEntry` |
| A10 失败原因、日志、原位重试、后续成功 | PASS | `secondRefreshFailure...`；`clearLogcat` 后抓到 `attempt=1/2`，成功重试后保留 `readFailures=[1,2]` |
| A10 二次刷新失败保留长列表顺序/位置 | PASS | `secondRefreshFailure...`（12 篇、anchor 不变、可见 reason） |
| A10 搜索空命中保留条件 | PASS | `searchMissKeepsTheTypedConditionAndRestoresOnClear`（键索引 `-1`、清空恢复） |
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

- 旧 `1588e1c` XML 里的 `A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList`
  20 秒超时属于旧 `8b2aa73` 基线；`e34d920` 已修，迁移后的 GREEN run `46745818192` 中该用例 PASS。
  旧 XML 仅用于判定 A10 的“正式入口等待 vs 真实缺口”，不作为最终通过证据。
- RED run `46746427949` 的 `CI Gate` 因 10 条真实缺口为红，这是预期的 RED，不是通过证据；
  最终 GREEN run `46745818192` 的 `CI Gate` 才是通过证据。
- A05 目录/标签/回收站 `BLOCKED`；A08 平板布局不属本轮范围。
- 真机、真实麦克风、中文 IME、`MOCK_LOCATION` 未验证；需要获准真机按用例逐条补。
- 隔离同篇上传的 `screenshots.tar` 只含 `run-as: unknown package: com.pim.app`，不是有效 tar；
  noteId/jobId/versionId/revision 与版本级 fault、同 job 重试由 XML、QA summary 和 host events 证明。
- 上传记录“读取失败后的重新读取”未纳入本轮断言；本轮只验证加载态、默认折叠和关联/重试入口。
- 本机未执行 Gradle、AVD 或真机；所有 Android 证据均来自 GitHub Actions。

## 复现

```sh
# 正式页（最终 head；本仓库 CI，不在本机跑 Gradle）
gh workflow run ci.yml --ref codex-linux/a03-e02-a10-formal-page

# 有效 RED（测试-only head）
gh workflow run ci.yml --ref codex-linux/a03-e02-a10-red-e34

# 隔离版本级 fault（正式页 head）
gh workflow run a02-07-forensics.yml \
  --ref codex-linux/a04-harness-source-update-forensics \
  -f suite=a04-search \
  -f android_sha=69f21f01afda0465d29b157f95e24373327adf39 \
  -f api_sha=11bbd7bc2456769891575ecc64ceb454189a8af9 \
  -f test_classes='com.pim.app.notes.NativeNoteUploadTest#sameNoteFailureOpensAssociatedUploadHistoryAndRetriesTheSameJob'
```

`a02-07-forensics.yml` 只从已有分支触发，未修改任何 workflow 或门禁。正式页分支
`codex-linux/a03-e02-a10-formal-page` 已推送，代码候选 `8bc4b3e0d1add9b3ef4e8908dfadd1c8f5dbe0a8`，
正式页 head `69f21f01afda0465d29b157f95e24373327adf39`；RED 分支
`codex-linux/a03-e02-a10-red-e34` 为测试-only head。未直推 `master`，未创建替代 PR，
集成与 QA 送审由负责人控制。
