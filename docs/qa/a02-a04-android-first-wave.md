# A02 / A04 首批 Android：列表与全文搜索入口

工单：`WO-A02-LIBRARY`、`WO-A04-CLIENTS`（首批 Android 集成切片）。
基线：`de8ad403750a83d0f511b82e5c2d993d69c02d6b`（`origin/master`）。
分支：`codex-linux/a02-a04-android-first-wave`；PR #118。

## 基线取证

- 契约快照 `contract/openapi.json` 与上游 `pim-api@222ae27bead4f1758ecd5a32564a0ac1c272906a` 逐字节一致：1,375,175 B，sha256 `ac6a77a8c343a29ee5df93f197c1ba5f2c4753c361259043cd4c459a8a4b1d27`。
- `scripts/ci/check-contract-kotlin.sh` 逐字节通过（生成物与快照一致）。
- 契约已有字段可直接支撑 A02 列表：`NativeNoteSummaryDto` 含 `createdAt`、`lastModifiedAt`、`audio.totalDurationMilliseconds`、`processing.{state,transcriptionState,organizationState,uploadPhase,uploadCreatedAt}`。
- 契约已有 A04 检索面：`GET /api/v1/search`（`q`/`scope`/`match`/`sort`/`page`/`pageSize`），笔记域经 `groups[domain=note]` 返回，`SearchResult` 含 `matchedFields`、`fieldLocations{field,label,index}`、`snippet`、`sourceState`、`updatedAt`、`createdAt`。
- 当前 Android 消费缺口：`ApiService.search` 只发 `q`/`type`；笔记域结果未映射到列表；`NativeNoteSummaryDto` 新字段未被 `NoteLibraryScreen` 读取（列表仍用本地 `NoteEntry`）。

## RED（先失败的业务断言）

测试：`app/src/androidTest/java/com/pim/app/notes/A02A04AcceptanceRedTest.kt`（6 例）。
执行：GitHub Actions run `46486735173`，job `Connected tests (stable) / Connected tests (API 34)` = `142088275469`，head `f47b78cc16fa0fabd23a5447a52e7bf6be9c32cb`。
环境：ubuntu-26.04 runner，AVD `emulator-5554 - API 34`（google_apis x86_64），`notAnnotation=com.pim.app.RequiresDevice`（stable 通道）。
结果：app 测试 XML（`TEST-emulator-5554 - 14-_app-.xml`）为 `tests=193 / failures=6 / errors=0 / skipped=14`，即 173 通过、6 失败、14 跳过、0 errors；runner 汇总的 `Finished 207 tests` 是「193 执行 + 14 跳过」的 runner 口径，不能替代 XML 用例清单计数。失败全部来自本组 6 例，**首条失败均停在查找测试标记（testTag）**，属测试语义未落到用户可见结果，**有效业务 RED 为 0/6**（与第 165 行返修组口径一致）；不是编译、缺依赖或环境错误（同 job 已进入 `> Task :app:connectedDebugAndroidTest` 并跑完整套）。
工件：`instrumented-test-reports-46486735173`，artifact id `15410903256`，GitHub 记录大小 1,459,926 B，`digest sha256:b41ca221bbb74b8fa186d786d5019b2b164eba2f60a634699e58a398c7bcbaeb`。

| 测试名 | 预期（原文） | 实际失败原因 |
|---|---|---|
| `libraryShowsCreatedAndEditedTimesAndBothSortChoices` | 双时间 + 排序可选（A02 L19/L96） | 找不到 `notes-sort-recent-edited` |
| `libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause` | 45+20=1:05:00 且暂停保持（A02 L21/L112） | 找不到 `note-duration-<id>` |
| `libraryKeepsNoRecordingDistinctFromUnreadableNote` | 无录音≠损坏（A02 L22/L130） | 找不到 `note-duration-<id>` |
| `libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible` | 同步行在上、状态行在下（A02 L24/L26/L146） | 找不到 `note-sync-line-<id>` |
| `libraryLoadFailureOffersInPlaceRetry` | 首读失败就地重试（A10 L43–51） | 找不到 `notes-load-retry` |
| `libraryOpensFullTextSearchFromTheNoteList` | 列表→全文搜索（A04 L761） | 找不到 `notes-fulltext-open`（XML 中的第 6 个失败用例名即此名，不是 `fileProviderShareAndStorageFailureAreNonDestructive`） |

原始输出（节选）：

```
com.pim.app.notes.A02A04AcceptanceRedTest > libraryOpensFullTextSearchFromTheNoteList[emulator-5554 - 14] FAILED
	java.lang.AssertionError: Failed to perform isDisplayed check.
	Reason: Expected exactly '1' node but could not find any node that satisfies: (TestTag = 'notes-fulltext-open')
...
emulator-5554 - 14 Tests 191/193 completed. (14 skipped) (6 failed)
Finished 207 tests on emulator-5554 - 14
Tests on emulator-5554 - 14 failed: There was 6 failure(s).
```

同一 head 的 `Contract freshness`（job `142088274845`）与 `Contract codegen freshness`（job `142088274739`）均 success；`build-android / build` 在本记录落盘时仍在运行，不能据此记构建通过。

`3ad40bbf23a597954d29494154d9aa90caecf5e0` 是仅改本文档的提交，对它的 Android Instrumented Tests run `46489183960` 为 skipped；CI run `46489184298` 是另一条运行，不能把 `f47b78c` 的 RED 结果写成 `3ad40bb` 的结果。

## 待独立裁决 / 未覆盖

- 六条断言需独立复审（`ctx_c7e80c5795e8`，v2 口径）通过后，才按支持的用例转绿。
- 数据条件：RedTest 用的是合成笔记与合成录音会话，不代表真实隔离 API 的双账号样例；真实甲乙隔离样例、来源定位、分页失败重试等归后续切片与 Q08 原工单。
- A04 六类内容、图片/手写定位、失败日志关联均尚未在 Android 侧取证。

## Android 时间字段与旧数据兼容（本轮先行调查）

对齐 #633 接口实跑（`pim-api` run `46499699457` / job `142134027119`，artifact `15417106383`，`note-acceptance.json` sha256 `93c1e053…`），在 Android 侧逐段核对“谁在何时把时间写到哪”。以下行号基于基线 `de8ad403750a83d0f511b82e5c2d993d69c02d6b`（= `origin/master` = tag `android-v26.11.1370`）。

### 1. 本地写入路径（`note.json`）

| 环节 | 代码位置 | 写入对象/字段 | 说明 |
| --- | --- | --- | --- |
| 新建 | `src/client-android/app/src/main/java/com/pim/app/notes/NoteDocument.kt:72-76` | `note.json` 根 `createdAtMillis`（`System.currentTimeMillis()`）、`revision=0` | 唯一的本地时间来源；之后编辑不再改写该字段 |
| 编辑保存 | `NoteRepository.kt:156-160`、`183-206` | `note.json` 根 `revision+1`、`blocks`、`title` | 只递增 `revision`，不写任何“最后编辑”时间 |
| 原子落盘 | `NoteFileStore.kt:135-147`、`364-370` | `AtomicFile(folder/note.json)` | 文件 mtime 随写入变化，但**不是**字段值 |
| 列表读取 | `NoteFileStore.kt:53-57` | `NoteEntry(id,title,damaged)` | 仅按目录 `lastModified()` 排序，未暴露任何时间字段 |
| 列表显示 | `NoteLibraryScreen.kt:287-289`、`170-176` | 文本 = `noteDate(note)` = `createdAtMillis` 格式化为 `M月d日 HH:mm` | 列表行只有一个时间，即“创建”，没有“最后编辑” |
| 导入（旧快速记录迁移） | `NoteRepository.kt:263-300`、`365-389` | 根 `createdAtMillis = importedAtMillis`，来源块 `importedAtMillis` | 导入把“导入时刻”写成创建时间，原记录时间另存于来源块 |
| 云端下载/恢复 | `NoteFileStore.kt:62-109`、`CloudNoteRepository.kt:125` | 原样写回服务端 `note.json` 的 `source` | 不改写时间字段；不产生本地编辑时钟 |
| 备份/重试 | `NoteRepository.kt` `reload()`/`checkpoint()` | 不新增时间字段 | 重试沿用原 `createdAtMillis` |

结论：本地从未持久化独立“正文最后编辑时间”。`updatedAtMillis` 只在派生任务、草稿、ASR 等子域存在（`NoteArtifactDraftStore.kt`、`NoteAsrModels.kt:77` 等），与 `note.json` 无关。

### 2. 上传序列化路径（`inputJson` 根与嵌套 `note`）

| 环节 | 代码位置 | 字段 | 语义 |
| --- | --- | --- | --- |
| 材料固定 | `NoteMaterialStore.kt:20-35` | `NoteMaterialInput(id, createdAtMillis, note, recordings)` | 根 `createdAtMillis` = `System.currentTimeMillis()`，即**材料快照准备时刻**；同一快照之后多次上传沿用该值，重试不重算（`create()` 以内容身份复用已有材料包） |
| 嵌套 note | 同上 | `note` = `note.source` 原样拷贝 | 只有 `createdAtMillis`，无正文编辑时间 |
| manifest | `NoteMaterialVersion.kt:38-46` | `versionId/noteId/revision/inputSha256/files` | 无时间字段 |
| 上传请求 | `NoteUploadEngine.kt:30-40` | `BeginNoteMaterialUploadRequest(baseVersionId, snapshot.inputJson, manifestJson, noteId, true, versionId)` | `inputJson` 整串上送，根 `createdAtMillis` 与服务端“版本创建时间”对应 |
| 本地队列 | `NoteUploadStore.kt:22`、`43-50` | `NoteUploadJob.createdAtMillis` | 队列自身时间，不参与服务端列表/搜索 |

结论：Android 上传给服务端的根 `createdAtMillis` 是上传时刻而非正文编辑时刻。服务端把材料版本根时间映射到列表 `lastModifiedAt`（`pim-api` `NoteMaterialUploadStore.cs:1086`），因此“只上传/转写/整理”会推进 `lastModifiedAt`，与 A02-02 预期冲突；#633 实测的 `2026-11-20T00:00:00Z`／`2026-11-10T00:00:00Z` 与该路径一致。

### 3. 旧版本是否写过独立时钟

| 版本 | SHA | `note.json` 时间字段 | 处理 |
| --- | --- | --- | --- |
| tag `android-v26.11.1245` | `1ee2fe28cb8e8602bb82097c8958020498753da5`（旧 `origin/master`） | 仅 `createdAtMillis` | 无独立时钟 |
| tag `android-v26.11.1239` | `a1b0b7a7a6e7c677451271a8a4edb423ba92f3af` | 仅 `createdAtMillis`；`NoteEntry` 无时间字段，排序用 `lastModified()` | 无独立时钟 |
| tag `android-v26.11.1304` | `dea4aaba21a27b91385fc12c909b75ed11410908`（= A02 旧行 HEAD） | 仅 `createdAtMillis` | 无独立时钟 |
| 未合并分支 `codex-linux/a02-library-recovery`（`ec6e923`） | `ec6e923` | `NoteEntry.updatedAtMillis = File(folder,"note.json").lastModified()` | **文件 mtime 充当编辑时钟**，不可作为已确认正文编辑时间，不采用该口径 |

因此，“旧记录没有正文编辑时间”在 Android 上是既成事实：已查的三个旧发行（`1ee2fe2` / `a1b0b7a` / `dea4aab`）与当前基线 `de8ad40` 都只有 `createdAtMillis`。回落规则必须在服务端（或契约）定义；Android 侧不能凭本地 mtime 推断。

### 4. 旧样本离线编辑前后字段差异

本轮**没有** Android 侧隔离版本样例（未在获准隔离 API 上跑真机写入），故无去凭据的字段差异片段；上表为静态取证。需要 Android 版本 + 产物 + 上述路径关联的证据时，须由获准隔离环境跑真机用例后回填。`#633` 的 API 造数（根 `createdAtMillis` 随版本、嵌套 `note.createdAtMillis` 固定）与本仓写入形状一致，可作为上游参照，但不能替代 Android 写入证据。

### 5. 目录/文件 mtime

`NoteFileStore.entries()`（`NoteFileStore.kt:53-57`）按目录 `lastModified()` 倒序，这是当前列表的默认顺序；该值只反映“最近一次写入文件”的时刻，可被导入、云端下载、备份恢复等非正文操作推进，**不能复原旧正文编辑时间**，仅可作默认排序的近似与诊断。

### 6. 当前契约字段与缺口

- `/api/v1/native-notes`：`NativeNoteSummaryDto` 有 `createdAt`、`lastModifiedAt`，但 `lastModifiedAt` 由材料版本根时间赋值（服务端），**无独立正文编辑时间字段**；旧记录回落规则未定义。
- `/api/v1/search`：契约有 `q/type/scope/match/sort/page/pageSize` 八个参数，`SearchResult` 有 `createdAt`/`updatedAt`/`sortKey`。Android `ApiService.search`（`ApiService.kt:433-437`）只声明 `q`/`type`，**缺 `scope/match/sort/page/pageSize`**；`scripts/contract/client-operations.json` 已登记该 operation。
- 受影响场景：A02-01 双时间与两种排序（缺独立编辑时间来源）、A02-02“仅上传不推进”（服务端赋值问题，Android 只能如实显示）、A04-03 `recent_edited`/`recent_created`（Android 未传 `sort`，搜索排序依赖默认）。
- 本切片可验行为：以现有 `createdAt`/`lastModifiedAt` 呈现双时间、以真实行序验证两种排序的可见差异、A04 入口与参数补齐（`sort` 等）；不可验：正文编辑时间的真实性（需新字段与回落规则）、旧记录回落语义。

### 7. #633 第二轮「同一时点」列表与搜索排序（Android 对照口径）

来源：

- 取证提交 `448a8b45a240c7b6f1a51ca2812719f0702262ae`（`pim-api` PR #633），被测业务基线仍为 `222ae27bead4f1758ecd5a32564a0ac1c272906a`。
- run `46506734195` / job `142158919047`（84/84 通过，9 项已知缺口），artifact `15420382893`，`note-acceptance.json` sha256 `27d2da1f531e9e4949c254d12d943064452a17494cd61511669338e5572c6bcb`。
- 第一轮为 run `46499699457` / job `142134027119` / artifact `15417106383`（sha256 `93c1e053…`）。两轮是独立批次，`noteId`、`currentVersionId` 与时间值必须按各自 run 绑定，不能跨轮混读。

同一时点的服务端实际值（`search[9].listRows`）：

| 笔记 | `noteId` | `currentVersionId` | `createdAt` | 列表 `lastModifiedAt` |
| --- | --- | --- | --- | --- |
| 甲·正文定位 | `411b9227-1639-46a7-8ac3-d3a9c1ffba00` | `99479e0d-1680-40b7-955e-03eebc6d9b1f` | `2026-10-01T00:00:00+00:00` | `2026-11-21T00:00:00+00:00` |
| 甲·材料定位 | `716597bb-056d-4a47-949c-a8bc38d1cd12` | `03055328-a227-482d-b230-ad755790f658` | `2026-10-30T01:30:00+00:00` | `2026-11-10T00:00:00+00:00` |

正文篇本轮 `lastModifiedAt` 为 11/21，是续录后重传的材料包根时间；第一轮的 11/20 是“仅上传录音”后的快照。两者都说明该字段随材料包根时间走，而不是正文编辑时间（本轮正文编辑仍是 11/03）。

搜索两种排序的实际响应（`q=梯度&scope=note&match=all&page=1&pageSize=50`，均 HTTP 200、`totalCount=2`）：

| 排序 | 行序 | `noteId` | `createdAt` | `updatedAt` |
| --- | --- | --- | --- | --- |
| `recent_edited` | 1 | `716597bb…`（材料） | `2026-10-30T01:30:00+00:00` | `2026-11-30T20:32:13.0151908+00:00` |
| `recent_edited` | 2 | `411b9227…`（正文） | `2026-10-01T00:00:00+00:00` | `2026-11-30T20:32:11.4654292+00:00` |
| `recent_created` | 1 | `716597bb…`（材料） | `2026-10-30T01:30:00+00:00` | `2026-11-30T20:32:13.0151908+00:00` |
| `recent_created` | 2 | `411b9227…`（正文） | `2026-10-01T00:00:00+00:00` | `2026-11-30T20:32:11.4654292+00:00` |

`sortKey` 首段即该排序第一键：`recent_edited` 取 `updatedAt`（服务端受理上传版本的时间或派生快照时间取大），`recent_created` 取 `createdAt`。

**两种搜索排序都为材料篇在前的原因**：材料篇 `updatedAt`（20:32:13）晚于正文篇（20:32:11），且材料篇 `createdAt`（10-30）也晚于正文篇（10-01）；两个第一键同向，因此两种排序结果一致。本轮数据**无法**区分“按正文编辑排序”与“按上传时刻排序”；要分离两者，必须让“正文编辑时间”与“上传时刻/创建时间”的次序相互矛盾，而服务端当前没有正文编辑时间字段，构造不出来。

**Android 侧对照结论**：

- 列表：`NoteLibraryScreen` 只渲染 `createdAtMillis`（`note-date`），没有 `lastModifiedAt` 行；即使接上，本轮 `lastModifiedAt`=11/21（续录后）也会把正文篇排到材料篇前，与“最近创建”顺序相反——但这只是材料包时钟，不能当作产品确认的编辑时间。
- 搜索：Android `ApiService.search`（`ApiService.kt:433-437`）不传 `sort`，因此列表进搜索后实际只能拿服务端默认 `relevance`；`recent_edited`/`recent_created` 在 Android 侧尚未可用，属 A04-03 未消费项。
- `updatedAt` 与 `sortKey` 已由 `SearchResult` 生成类型提供，客户端具备展示与二次排序的字段基础，但语义是“服务端受理时间”，不是正文编辑时间。
- 旧格式链 `0e50a73f-fe10-40ee-9e30-08cdcfe38223` 为 **API 合成探针**：省略 `note.updatedAtMillis` 时列表读材料根时间（9/12 → 9/20），把候选字段设为 10/05 仍被忽略。它是服务端行为探针，不代表 Android 旧发行版写入了该字段。

以上只记录“现行响应消费”与“正文编辑时钟的产品预期”，两者分别留证：前者对应本轮四行实际响应，后者仍是 A02-02/A04-03 的契约缺口（无正文编辑时间字段、回落规则未定）。

## 返修后 RED（生产入口与真实数据路径）

head `61a637db14f12c6bacd5d92699e552f447f95b8e`，CI run `46516564677`，`Connected tests (stable) / Connected tests (API 34)` job `142193753342`（失败，8m56s），`build-android / build` job `142193752674`（成功），`Contract freshness`/`Contract codegen freshness` 均成功。设备：GitHub Actions `emulator-5554 - API 34`（google_apis x86_64），`notAnnotation=com.pim.app.RequiresDevice`。

app 测试 XML（`TEST-emulator-5554 - 14-_app-.xml`）：`tests=193 / failures=6 / errors=0 / skipped=14 / time=205.964`。6 例全部来自 `A02A04AcceptanceRedTest`，且**首条失败都在真实业务断言上**，不是编译、缺依赖或环境错误。artifact `instrumented-test-reports-46516564677`，id `15425078218`，1,457,855 B，`digest sha256:850904b57180ca4ad39ae40715302f1518c1077ca9746ee419156400ce08ae00`。

| 测试名 | 首条业务失败（原文行号） |
|---|---|
| `libraryShowsCreatedAndEditedTimesAndBothSortChoices` | 行内只有 `11月1日 09:00` 一个时间，没有“创建 / 最后编辑”两个标签（A02 L19/L96/L106） |
| `libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause` | 行内只有标题、摘录、`11月18日 08:00`，没有本篇累计录音时长；65 秒来自 45+20 的合成夹具（A02 L21/L112/L116） |
| `libraryKeepsNoRecordingDistinctFromUnreadableNote` | 无录音笔记行只有标题/摘录/时间，没有“无录音”（A02 L22/L128–130） |
| `libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible` | 行内首条失败在“本机文件写入失败”这条真实保存异常文案上；行内录音状态、上下两行位置与右对齐属后续行为，待各自可执行回执（A02 L24–26/L146） |
| `libraryLoadFailureOffersInPlaceRetry` | 单篇损坏记录已显示“无法读取”，首条失败在缺少就地“重试”；列表首读页级失败属另一路径（A10 L45–51/L123–127） |
| `libraryOpensFullTextSearchFromTheNoteList` | 列表可见文本里没有“全文搜索”入口（A04 L749–759/L761） |

对照受审提交 `f47b78cc16fa0fabd23a5447a52e7bf6be9c32cb` 的独立裁决：原六例首条失败全部停在查找 `testTag`，有效业务 RED 为 0/6。本 head 的六例首条失败改为实际入口、数据、交互或可见结果，测试语义（testTag 存在性）与业务断言已拆开。

测试设施修正记录（均为测试代码，不改产品行为，也不构成业务 RED）：

- `c99b744` 编译失败：多余的 `onAllNodes` import 与 `"$label行…"` 未加花括号。
- `0912837`/`6ef9a9c`：`NotesDepsEntryPoint` 原写在 androidTest 源集，Hilt 不从测试源集生成入口，运行期 `ClassCastException`；已移到 `app/src/debug/.../A02A04QaEntryPoint.kt`（与既有 `SyncUpgradeQaEntryPoint` 同模式）。
- `61a637d` 前一版 A04 用例的合成正文里含“全文搜索”字样，点击落到笔记卡片而非搜索入口；已改掉并删除会被本机过滤框满足的输入框断言。该 head 的首条失败是“列表没有全文搜索入口”，实际点击跳转仍待入口实现后取证。

## 差量去向与契约消费（本轮补充）

- A04 搜索：`ApiService.search` 只声明 `q`/`type`，契约 `/api/v1/search` 另有 `scope/match/sort/page/pageSize`（`contract/openapi.json` 的 parameters 逐个比对）。`scripts/contract/client-operations.json` 已登记 `search`。待独立复审通过入口断言后，按旧行 `df65715` 的参数集合在 `222ae27` 契约下补齐，禁止手改生成类型。
- `NativeNoteSummaryDto` 的 `createdAt`/`lastModifiedAt` 已可消费；`NoteLibraryScreen` 仍只渲染本地 `createdAtMillis`。服务端语义（`lastModifiedAt` ← 材料包根时间）见上文时间字段调查，客户端不据此伪造“最后正文编辑”。
- `#93`/`#110` 两个契约刷新 PR 的 pin 与当前 `222ae27` 字节不同，未纳入本轮；本仓快照已是 `222ae27` 字节。

## A02-07 正文修订与上传回执（源码 + 已有 Actions）

权威汇编见 `/home/coder/.orca/bots/android/dispatch/20261201-a02-a04-pr118-a02-07-sync-sources.md`（本机队列源流为 `msg_0bd384cb94b6`，API 侧为 `android-a02-07-current-body-sync-receipt.md`）。源码固定在 `dae48e80c0991c58dc8cea2f63b14fee10b9f2dc`；该提交相对基线只改测试与文档，`notes/` 主源码与契约为基线内容。

**身份链。** 编辑只走本机通道：`NoteRepository.update`（`NoteRepository.kt:154-165`）推进 `revision` 并落 `notes/<noteId>/note.json`；`checkpoint`（`:171-209`）成功后用 `savedRevisions[noteId]`、失败用 `saveProblems[noteId]`。冻结时才生成上传身份：`NoteMaterialStore.create`（`NoteMaterialStore.kt:22-35`）把当时 `note.id`/`revision` 写进 `input.json`，`NoteUploadStore.create`（`NoteUploadStore.kt:43-56`）记 `noteId`、冻结 `revision`、`versionId`、`inputSha256`/`manifestSha256`、绑定 `ownerId`/`serverIdentity`，`baseVersionId` 取同绑定下最近一个 `Uploaded` 的 `versionId`。服务端对应 `noteId`、`versionId`、`baseVersionId`、`currentVersionId`。

**确认与失败来源。** `NoteUploadEngine.runLocked`（`NoteUploadEngine.kt:12-84`）以 begin→分块→complete 全序核 ID 与散列；`NoteMaterialReceipts.withServerReceipt`（`NoteMaterialReceipts.kt:98-138`）只在校验一致时写回执。失败按 `NoteUploadWorker.kt:30-69` 映射为 `WaitingForNetwork`/`Failed`/`NeedsLogin`，原因是同一任务上的 `problem`；「核对此版本并继续」复用同一 `jobId`/`versionId`。

**两处口径订正。** `NoteStatusPresentation.kt:65-74` 把 `Uploaded` 映射为空提醒，因此某篇旧版成功回执晚到会收起该行的旧上传提示；只有编辑页「保存与上传状态」还会显示「材料上传：服务器已接收完整材料」且省略修订号。`currentVersionId` 是服务端**当前指针**，可与回执自身的 `versionId` 不同，`NoteUploadReconciler` 不把二者等同。

**迟到回执的现状。** `rN` 在途、本机已存 `rN+1` 且 `rN+1` 尚无任务时，`latestUploadJobForNote`（`NoteStatusPresentation.kt:54-63`，只按 `noteId` + `createdAtMillis` + 阶段 + 任务 ID）仍展示 `rN`：成功则收起列表提示、`rN+1` 未被标成待同步；失败则列表继续报 `rN` 的异常。若 `rN+1` 已有更晚入队任务则取新任务。这是当前行为记录，A02-07 的“正文同步状态”仍无独立契约字段。

**已证 / 缺证。** 已证：`61a637db` run `46516564677` / job `142193753342` / artifact `15425078218` 中 `NoteA03CleanupTest` 六例通过（注入 `Failed` 任务后从单篇进入关联记录、保存详情与底部录音条）；`bd111974` run `46532922037` / job `142251326748` / artifact `15433920987` 证本机保存与冻结版本读回（未发 HTTP）。缺证：Android 同篇真实传输失败与同 `jobId` 重试、隔离 API `/current` 读回 `currentVersionId`、迟到回执前后列表/编辑页的实际观察、同行上方真实同步异常与下方活动录音并列（需契约字段）。

## Android 实际写入序列（联调取证用例）

用例：`app/src/androidTest/java/com/pim/app/notes/A02A04TimeFieldSerializationTest.kt`，只读真实生产仓库写下的文件（`note.json`、材料包 `input.json`、`manifest.json`），不引入候选字段。设备与通道同 stable 仪器测试（GitHub Actions `emulator-5554 - API 34`，google_apis x86_64，`notAnnotation=com.pim.app.RequiresDevice`）。

首轮执行：head `6b51dde119e18465adc6128c3860164c83c3348e`，CI run `46530011675`，API 34 job `142241223176`。该用例 **通过**（`time 1.233s`，0 failures）；artifact `instrumented-test-reports-46530011675`，id `15431982506`，1,477,889 B，`digest sha256:9b8fa242678d37d9739f82bf7d21c4b7c779a5cd7b2f35a4f6f1c86fc7a59ccc`。同批 app XML 为 `tests=194 / failures=6 / errors=0 / skipped=14`。

照片步骤计入的提交：head `bd111974d69668167746d72c158dad3edd316aea`，CI run `46532922037`，API 34 job `142251326748`（失败，但失败仍是同一批 6 例业务断言）。app XML 为 `tests=194 / failures=6 / errors=0 / skipped=14 / time=219.888`；`bodyEditAndRecordingUploadKeepSeparateClocksInObservedFields` **通过**（`time 1.312s`，0 failures）。artifact `instrumented-test-reports-46532922037`，id `15433920987`，1,435,275 B，`digest sha256:4e32afb302a97df7e4c1161da949b38980c6a1abdd2e6b0cff94c1d5ed85e38c`。`build-android / build`（job `142251326452`）success，两个契约 job success。

该 head 的去凭据 logcat（`TAG=A02A04TimeFields`，合成 `noteId=f8cb8cc8-3671-4d24-adab-2241705e4021`，毫秒均为 UTC epoch）：

```text
创建: revision=0 timeKeys=[createdAtMillis] createdAtMillis=1796080369481 noteJsonMtime=1796080369481
离线改正文: revision=1 timeKeys=[createdAtMillis] createdAtMillis=1796080369481 noteJsonMtime=1796080369521
仅新增录音材料（不进正文）: noteRevision=1 note.createdAtMillis=1796080369481 包根 createdAtMillis=1796080369741 note.json.createdAtMillis=1796080369481
正文插入照片: revision=2 timeKeys=[createdAtMillis] createdAtMillis=1796080369481 noteJsonMtime=1796080370013
```

解读：创建后 `note.json` 的 mtime 与 `createdAtMillis` 恰好相同（同一写入）；正文编辑与照片插入只把 mtime 推进（`…369521`、`…370013`）而 `createdAtMillis` 不变——这正是“目录/文件 mtime 可作近似、不可复原正文编辑时间”的实际表现。材料包根时间比创建时间晚 260 ms，是快照准备时刻，与正文编辑（`…369521`）不同。

按步骤断言的实际字段（`note.updatedAtMillis` 等候选字段保持缺席）：

| 步骤 | 谁赋值 | `revision` | `note.json` 时间字段 | 材料包根 `createdAtMillis` | 正文是否变 |
| --- | --- | --- | --- | --- | --- |
| 创建（`NoteFileStore.save`） | `NoteDocument.create()` | 0 | 只有 `createdAtMillis` | — | 初始空正文 |
| 离线改正文并保存（`NoteRepository.update`） | 只递增 `revision` | 1 | 仍只有 `createdAtMillis`，创建时间不变 | — | 是 |
| 仅新增录音材料（`NoteMaterialRepository.freeze`） | `NoteMaterialStore.create()` | 1（沿用） | 包内 `note` 仍只有 `createdAtMillis` | 冻结时刻（`>= 冻结前 System.currentTimeMillis()`） | 否 |
| 稍后上传同一快照（`uploadSnapshot`） | 复用材料包 | 1 | 与包内一致 | 与冻结时相同 | 否 |
| 正文插入照片（`withBlocks(blocks + photoBlock)`） | `NoteRepository.update` | 2 | 仍只有 `createdAtMillis` | — | 是（新增 `photo` 块） |

同一步骤的 `Log.i`(TAG `A02A04TimeFields`) 记录 `noteId`、`revision`、时间字段集合、`createdAtMillis` 与 `note.json` 文件 mtime，可在 Actions 的 logcat 产物里按用例名检索。

据此可确认的实际行为（当前提交，非产品裁决）：

- 正文编辑与插入照片都只推进 `revision`，**不产生任何本地编辑时钟**；`createdAtMillis` 始终等于创建值。
- 材料包根 `createdAtMillis` 是“材料快照准备时刻”；同一快照再次上传沿用原值，不重算。
- `manifest.json` 无时间字段；上传队列 `NoteUploadJob.createdAtMillis` 是本地队列时间，不进入 `inputJson`/`manifestJson`。
- 服务端把材料包根时间映射到列表 `lastModifiedAt`（见第 2、7 节），因此“仅新增录音材料/插入照片后再上传”都会推进该字段，而正文编辑时间在客户端从未被记录。

已由事项 5 主人答复 `e139` 锁定两项语义（原调查按冻结提交保留，不改写上面的观测值）：

- 照片或新录音**首次保存到本篇材料列表**时，即使正文不变，「最后编辑」记为本次保存材料的时间；正文编辑与把卡片插入正文记为保存内容的时间。此后同一材料组包、离线补传、上传受理、转写与整理各用任务时间，笔记保留最近一次内容编辑时间。
- 旧笔记有可信创建时间、编辑时间不可查明时，界面显示「编辑时间未知」；`最近编辑` 以创建时间参与同一组比较，`最近创建` 仍按创建时间；持久化读回与重开仍可辨认未知。

按 e139 仍需的外部依赖与缺证：转写与整理步骤的实际写入（需受控 ASR 与派生任务）；旧发行版的真实持久化运行（见下节仅完成标签源码装配）；隔离真实 API 的列表与搜索读回（共同字段含义、未知值表示与整组排序待 API/Web 固定契约提交）。本机首次保存、重开与未知显示/排序已按下节新增断言取证。

### 取证口径（本轮比较的到底是什么）

- 用例里“上传快照”的比较是 **解析后 JSON 内容相等**（`Json.parseToJsonElement(input.toString())` 与 `Json.parseToJsonElement(snapshot.inputJson)` 的 `toString()` 对比），**不是原始字节比较**。
- 原始字节的约束在生产代码里：`NoteMaterialStore.uploadSnapshot`（`NoteMaterialStore.kt:61-70`）用 `materialDigest(inputJson) == committed.inputSha256` 校验固定输入字节未被改动；manifest 里 `inputSha256` 是对 `input.json` 原始字节的 SHA-256。用例只是间接通过这条校验，没有单独做逐字节 diff。
- **实际 HTTP 补传未覆盖**：本用例全程离线，没有绑定会话或网络请求。真实补传入口是 `NoteUploadEngine`（`NoteUploadEngine.kt:30-68`，`beginNoteMaterialUpload` → 分片 `uploadNoteMaterialPart` → `completeNoteMaterialUpload`），需要已登录的绑定会话；这属于隔离真实 API 路径，本轮未跑。
- 生产写入入口：建笔记/改正文/插照片都经 `NoteRepository.create()/update()`（`NoteRepository.kt:149-165`）落到 `NoteFileStore.save()`（`NoteFileStore.kt:135-147`）；材料经 `NoteMaterialRepository.freeze()`（`NoteMaterialRepository.kt:43-48`）→ `NoteMaterialStore.create()`。用例没有调用 UI 卡片点击，属仓库层真实入口。
- 反射只用于确认队列类型有 `createdAtMillis` 字段；manifest 的“无时间字段”是运行期对真实文件断言（`assertNull(manifest["createdAtMillis"])`）。

### 旧发行版可运行资产

已定位 release APK（`gh release view`）：`android-v26.11.1370` `pim-android-v26.11.1370.apk` 15,409,152 B `sha256:1c413db8b100de88f65f93030b8edafb774ec9c2310e62136d6ac4cd2ab04e7b`；`android-v26.11.1239` 15,297,504 B 等。缺的是**执行**：stable 仪器通道只安装本 PR 构建的 APK，本机又不允许起 AVD，所以旧 APK 的实跑（安装、离线编辑、仅上传、读回）尚无回执。缺证项：旧 APK 运行环境、可控受理端、受控 ASR。

### 旧正式版 1304：标签源码 + 最小测试装配的实跑（不等于已发布 APK）

独立取证工作树 `/home/coder/orca/workspaces/pim-android/a02-a04-legacy-1304-timefields`，分支 `codex-linux/a02-a04-legacy-1304-timefields`，基线 `dea4aaba21a27b91385fc12c909b75ed11410908`（= `android-v26.11.1304` 源码）。提交 `e975de9` 加入探针、debug EntryPoint 与仅手动触发的 job，`ed89cf7772771cafa3ce2339b358a1169ccda046` 等待材料准备完成。

- run `46542178232`，`Connected tests (API 34)` job `142283449951` = **success**（00:05:01–00:15:41Z），仅执行 `Run A02 legacy time-field probe (tag source build)` 步骤；stable/full 两个常规步骤按该分支 workflow 设计 skipped。
- artifact `instrumented-test-reports-46542178232`，id `15436903797`，18,012 B，`digest sha256:2994a7424563f0e5835d779619bf6c5e1ac1ff0d8fd1fa7711f915184345e520`。
- app XML：`tests=1 / failures=0 / errors=0 / skipped=0`，套件 `time=1.373`；用例 `legacyReleaseWritesOnlyTheCreationClockAroundBodyEditsAndUploads` 单例 `time=0.689`（设备 `emulator-5554 - API 34`，google_apis x86_64）。
- logcat（`TAG=A02LegacyTimeFields`，毫秒为 UTC epoch）：

```text
1304 创建: revision=0 timeKeys=[createdAtMillis] createdAtMillis=1796084112095 noteJsonMtime=1796084112094
1304 离线改正文: revision=1 timeKeys=[createdAtMillis] createdAtMillis=1796084112095 noteJsonMtime=1796084112122
1304 仅材料快照: revision=1 timeKeys=[createdAtMillis] createdAtMillis=1796084112095 noteJsonMtime=1796084112122
1304 包根 createdAtMillis=1796084112177 包内 createdAtMillis=1796084112095 note.json mtime=1796084112122
```

本次跑的是 **1304 标签源码加装测试探针**，不是正式 APK：正式 APK `pim-android-v26.11.1304.apk` 已取得 15,364,608 B、`sha256:84c559b19eb7416ceaff2778dc52e5201e8031fa574ec25f5c7b664510b37ea0`（缓存在本机 `/tmp/old1304/`，不入仓），但现有仪器通道只安装本分支构建的 APK，**尚未安装运行正式 APK**。该探针的“空材料快照”用例通过同版 `uploadSnapshot` 读回，比较的是解析后 JSON 而非原始字节；同版无独立正文编辑时钟的结论与上表静态核对一致，但不代表 APK 已实跑。

## 已知 RED 清单与逐例迁回

`b19c37d3` 的 API 34 作业（run `46557328134` / job `142335672421` / artifact `15444476797`）共 196 例：174 通过、8 已知业务失败、0 errors、14 跳过，原始 XML 已入仓为 `docs/qa/evidence/a02-a04-known-red/TEST-api34-app-b19c37d3.xml`（sha256 `36359d08ad85a86a4b84e086e6f27d0c523bd6ff0972fccf43878564341d639a`）。

八条失败已按全限定类名 + 方法名 + 失败锚点登记在 `src/client-android/qa/known-red/a02-a04-known-red.json`，机制、双通道与迁回规则见 [`a02-a04-known-red.md`](a02-a04-known-red.md)。旧 `61a637db`（artifact `15425078218`）的 193 例中，六条 `A02A04AcceptanceRedTest` 失败的类名、方法名和首差消息与本基线逐字一致；193→196 的增量是 e139 两例失败加一例 `A02A04TimeFieldSerializationTest` 通过，旧用例没有状态翻转。

`2038d73`（#118 集成提交，API 34 run `46581463082` / job `142418626711` / artifact `15456270814`，200 例、180 通过、6 失败、14 跳过，XML sha256 `1bd5a1fd…2aa4e`）的逐例结果：`libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause`（2.255 s）、`libraryShowsCreatedAndEditedTimesAndBothSortChoices`（1.161 s）、`libraryMarksFirstNoteMaterialSaveAsLastEditWithoutChangingCreation`（36.229 s）三条已具名通过并迁回正式必过回归；首次保存与组包/准备时刻的隔离程度、以及编辑时刻真实来源仍按 3623fda/86de03a、e139 与 API 证据核验。其余五条仍失败，首差已前进：录音三态到 90 秒断言（`:221`）、行状态仍缺「本机文件写入失败」（`:262`）、未知编辑时间到排序回落（`:252`）。清单外 `A02A04TimeFieldSerializationTest#bodyEditAndRecordingUploadKeepSeparateClocksInObservedFields` 在该提交以 `lastEditedAtMillis` 断言失败，在未合入产品提交的 `42f0ec2` 分支两次以 30 s `ComposeTimeoutException` 失败，两者都按正式回归红灯记录、不豁免。原始 XML 已入仓为 `docs/qa/evidence/a02-a04-known-red/TEST-api34-app-2038d73.xml` 与 `docs/qa/evidence/a02-a04-known-red/TEST-api34-app-42f0ec2-stable.xml`。

迁回提交 `b402cf5`（树 `4a5e50c5`）的 Actions run `46590477612` 双通道实测：报告通道 job `142446816158` 通过（清单内 8 例，3 条 promoted 通过、5 条按锚点失败），artifact `15459143937`，XML sha256 `062dbcb…bf771f5cda`；stable job `142446816758` 为 195 例（200 − 5 条 known-red）180 通过、1 失败、14 跳过，唯一失败是清单外 `S65O48…` 的 `lastEditedAtMillis` 断言，artifact `15460330510`，XML sha256 `e2641916…8982f`。证据与判定报告在 `docs/qa/evidence/a02-a04-known-red/final-b402cf5/`。
