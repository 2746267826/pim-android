# A02/A04 首批 Android 差量去向表

工单：`WO-A02-LIBRARY`、`WO-A04-CLIENTS`；派工 `ctx_14764689da61` / `task_6d4666e0a45c`。
本文只记录差量来源、比对结论、采用范围与依据；在独立复审通过对应 RED 前，不迁入任何行为实现。

## 0. 基线与校验

| 项 | 值 | 证据 |
| --- | --- | --- |
| 本仓 | `2746267826/pim-android` | — |
| 起始 SHA | `de8ad403750a83d0f511b82e5c2d993d69c02d6b`（= `origin/master`） | `git rev-parse` |
| 分支 / PR | `codex-linux/a02-a04-android-first-wave` / #118 | — |
| 契约快照 | 1,375,175 B，sha256 `ac6a77a8c343a29ee5df93f197c1ba5f2c4753c361259043cd4c459a8a4b1d27` | `sha256sum contract/openapi.json` |
| 上游字节核对 | `pim-api@222ae27bead4f1758ecd5a32564a0ac1c272906a` 的 `contract/openapi.json` 与上表**逐字节相同**；`11bbd7bc`（当前 API `origin/master`）与 `945f0ad` 也为同一字节 | `git -C /home/coder/ORCAproject/pim-api show <sha>:contract/openapi.json \| sha256sum` |
| 上游不同字节的旧 pin | `337ca06d…` = `6fed0a41…`（1,327,894 B）；`d4ad06b3…` = `5f5bffc6…`（1,309,674 B） | 同上 |
| CI 契约门禁 | `Contract freshness` job `142088274845`、`Contract codegen freshness` job `142088274739` 在 head `f47b78c` 上 success | run `46486735173` |
| 旧行保全回执 | `批次-1-回执.md` sha256 `00cb46579b2e0a504ddea2024f504c096559560123582817920533be7f3161d5`；`batch-01-row-record.json` sha256 `4ed96e64a9a7c8d0b55d3624b07fb6216893e25e669f44d63d0b78fbb52cf2b5` | `sha256sum` 回读 |
| A02 快照 | HEAD `dea4aaba21a27b91385fc12c909b75ed11410908`，15 个工作区文件（2 未跟踪）；逐文件散列抽检一致（如 `NoteLibraryModel.kt` = `8c30422993f89ec3…`） | 回执与快照 `工作区/files` |
| A04 快照 | HEAD `7195fb110c4e64cf36f9756e7b7d5d00a2982e07`，15 个工作区文件（3 未跟踪）；抽检一致（如 `NoteSearchModels.kt` = `a70ebbaf9728df8f…`） | 同上 |

关键关系：A02 行 HEAD `dea4aab` **已是当前 master 的祖先**（`git merge-base --is-ancestor` 为真），该行已提交内容全部在基线内；A04 行从 `dea4aab` 再前进 6 个提交，当前差量 = 6 个提交 + 15 个工作区文件。

## 1. A02-ANDROID 行

来源：`/home/coder/.t3/worktrees/pim-android/a02-note-library-closed-loop`（只读），快照 `原始材料/行快照/A02-ANDROID`。
行内 `contract/`、`provenance` 与生成物 `ContractModels.kt` 指向 `pim-api@337ca06`（1,327,894 B），**落后于当前基线**（`222ae27` / 1,375,175 B）。

| 差量（行内文件/内容） | 行内 HEAD/工作区 | 相对当前基线的判定 | 去向 | 依据 |
| --- | --- | --- | --- | --- |
| `contract/openapi.json`、`contract/provenance.json` 刷新到 `337ca06` | 工作区修改 | 旧 pin，与当前基线字节不同 | **不采用**；如后续需刷新，只走 `scripts/ci/fetch-contract.sh` | 当前快照已是 `222ae27` 字节 |
| `scripts/contract/client-operations.json` + `cancelNoteMaterialUpload`（`DELETE /api/v1/native-notes/versions/{versionId}`） | 工作区修改 | 契约存在该 operation；属上传取消能力 | **留原工单**（#115/#111，A03/E02 上传域）；不并入 A02 列表 | 本单交集仅为列表、单篇失败恢复、隐藏上传入口 |
| `ContractModels.kt`（由 `337ca06` 生成，含 `AiPurpose`、`clientOperationId`、`replayed` 等） | 工作区修改 | 生成物，且基于旧 pin | **禁止迁移**；如需新 operation 再按当前快照重新生成 | 仓规：`ContractModels.kt` 只能由 `scripts/ci/generate-contract-kotlin.sh` 生成 |
| `ApiService.kt`：新增 `cancelNoteMaterialUpload`（+3 行），并把 `deleteEvent` 返回类型从 `OutlookWriteResultApiResponse` 改为 `StringApiResponse` | 工作区修改 | 取消端点在契约里是 `StringApiResponse`（200/409）；但 `DELETE /api/v1/calendar/events/{id}` 在 `337ca06` 与 `222ae27` 都是 `OutlookWriteResultApiResponse`，旧行的改法**违反契约** | 取消端点**留原工单**；`deleteEvent` 的返回类型**不采用**（当前 master 已是 `OutlookWriteResultApiResponse`，与契约一致） | 逐字节核对两份契约的该 operation 响应 |
| `NoteDocument.kt`：`createdAtMillis` 访问器 | 工作区修改 | 与本地文档模型兼容，可作为列表时间来源之一 | **拟采用（数据模型层）**；但 A02-02 的创建/最后编辑时间优先用服务端 `NativeNoteSummaryDto.createdAt/lastModifiedAt` | 当前契约已有双时间字段 |
| `NoteFileStore.kt`：`NoteEntry` 增加 `createdAtMillis/updatedAtMillis`，按 `updatedAtMillis` 倒序 | 工作区修改 | A02 列表时间/排序的本地实现；本地时间不等于服务端语义 | **部分采用（模型/排序骨架）**；时间来源改为服务端字段；离线笔记保留本地回退并标明 | A02 L19/L96/L108 |
| `NoteRepository.kt`：`retryLoad()`；发布时写入 `createdAtMillis/updatedAtMillis` | 工作区修改 | A02-09/A10 首读失败就地重试 + 本地时间维护 | **拟采用（重试）**；时间赋值需与服务端同步语义对齐 | A10 L45–48/L124 |
| `NoteLibraryModel.kt`（未跟踪，326 行）：上传/转写/整理三态聚合、`latestLibraryMaterial/latestLibraryUpload`、`noteLibraryRecordingStats`（按 `id` 去重 + `noteId` 过滤 + 分片去重）、`NoteLibraryInputState` 三态提示 | 工作区新增 | 正对 A02-03/04/05/06 的核心聚合逻辑 | **拟采用为参考实现**（按复审通过的断言改写，不整文件搬运） | A02 L21/L22/L112/L116/L118/L130/L136–140 |
| `NoteLibraryStatusUi.kt`（未跟踪，97 行）：`note-library-status-<id>` + 上传/转写/整理三行 + 无障碍摘要 | 工作区新增 | 覆盖状态标签，但**没有**“同步行在上、状态行在下”的两行结构与右对齐断言 | **部分采用（状态文本/颜色）**；同步行/状态行结构需按 RED 新增 | A02 L24/L26/L146 |
| `NoteLibraryScreen.kt`（+260 行）：`notes-load-retry`、`notes-loading`、`notes-empty`、`notes-no-results`、逐篇状态、处理重试、上传修复/取消入口 | 工作区修改 | RED 需要 `notes-load-retry` 已具备；但缺 `notes-sort-recent-edited/created`、`note-duration-<id>`、`note-sync-line-<id>`/`note-status-line-<id>`；上传取消/冲突提升属 A03/E02 | **部分采用**：加载/空态/重试 + 逐篇状态骨架；排序控件、时长标签、同步/状态两行按 RED 新写；上传取消/冲突动作留原工单 | RED 6 例；A03/E02 L11/L43–46/L132 |
| `NoteStatusPresentation.kt`：新增 `Cancelled` 排序位/文案 | 工作区修改 | 上传取消域 | **留原工单**（A03/E02） | 同上传取消 |
| `NoteUploadStore.kt` / `NoteUploadSheets.kt` / `NoteUploadRepository.kt`：新增 `Cancelled` 阶段、取消按钮、`cancel(id)` 与 409/404 处理 | 工作区修改 | 上传取消域（服务器 DELETE 版本） | **留原工单**（#115/#111） | 不属 A02 列表交集 |

已在基线、无需迁入：`dea4aab` 及其 10 个已提交提交（含 A03 页面清理 `89bf3b5`、契约/日程对齐、录音续接等）均已是当前 master 的祖先。

## 2. A04-ANDROID 行

来源：`/home/coder/.t3/worktrees/pim-android/a04-cross-platform-search`（只读），快照 `原始材料/行快照/A04-ANDROID`。
该行 `dea4aab..7195fb1` 有 6 个提交：`df65715` 搜索接入、`5d3d795` 编译修复、`ed46397` 契约刷新到 `337ca06`、`a51554f` 日程删除对齐、`aaec8e5` 鉴权导入修复、`7195fb1` 迟到响应隔离；其后再叠 15 个工作区文件。

| 差量（行内文件/内容） | 行内 HEAD/工作区 | 相对当前基线的判定 | 去向 | 依据 |
| --- | --- | --- | --- | --- |
| `contract/` 刷新到 `337ca06`、`provenance` | 提交 `ed46397` | 旧 pin；但 `GlobalSearchResult`/`SearchGroup`/`SearchResult`/`SearchFieldLocation` 在 `337ca06` 与 `222ae27` **完全相同** | **不采用快照文件**；搜索业务按当前 `222ae27` 契约消费 | 契约 schema 逐字段比对相同 |
| `ApiService.search(q, scope, match, sort, page, pageSize, type, limit)` | 提交 `df65715` | 参数集合与当前契约 8 个 query 参数一致 | **拟采用** | 当前契约 `/api/v1/search` |
| `NoteSearchModels.kt`：`match=all/any`、`sort=relevance/recent_edited/recent_created`、命中字段/短摘录/失败信息、同篇 `distinctBy(noteId)`、账号绑定解析 | 提交 + 工作区（工作区 +160 行） | 正对 A04-02/03/04/06/10 的模型层 | **拟采用**（以工作区最新版为准） | A04 L308–310/L216/L256/L269/L365/L427/L534 |
| `NoteSearchRepository.kt`：`scope="note"`、分页、响应回显校验、账号/服务器切换检查、失败与诊断日志、迟到响应丢弃 | 提交 + 工作区（工作区 +128 行） | 正对 A04-10/11 与身份隔离 | **拟采用**（以工作区最新版为准） | A04 L534/L713–715/L579–585；Q08 L160 |
| `NoteFullTextSearchSection.kt`：输入、全部/任一、三种排序、来源短摘录、失败详情折叠、重试、加载更多 | 提交 + 工作区（工作区 +72 行） | 正对 A04-02/03/04/05/10 | **拟采用** | A04 L254–262/L306–312/L385/L561 |
| `NoteSearchBindingStore.kt`（未跟踪）：跨登录/服务器绑定解析 | 工作区新增 | 身份隔离与本地可打开性判定 | **拟采用** | A04-06 交叉 Q08 L160 |
| `NotesViewModel.kt` / `NativeNotesScreen.kt` / `NativeNotesActivity.kt` / `NotesHomeScreen.kt` / `NoteAsrScreen.kt` / `CloudNoteRepository.kt`：搜索状态接线、打开命中、返回保留 | 提交 + 工作区 | A04 入口/导航/返回路径 | **拟采用 A04 交集**；非搜索改动（日程删除等）不采用 | A04 L257–259/L741–752 |
| `NoteLibraryScreen.kt`（+23 行）：列表页“服务器全文搜索”按钮，testTag=`note-fulltext-search-open` | 提交 | 与冻结 RED 的 `notes-fulltext-open` **不一致** | **采用行为，改标签**：以冻结 RED 的 tag 为准（或同时提供两者），需在复审裁决后确定 | RED 断言 `notes-fulltext-open` |
| `NoteSearchModelsTest/NoteSearchRepositoryTest/NoteSearchUiTest/NoteSearchBindingStoreTest` | 提交 + 工作区 | 覆盖响应校验、账号切换、迟到响应、诊断、字段定位 | **拟采用为行为参考**；实际 RED/转绿以本仓 `A02A04AcceptanceRedTest` 为准 | A04 L713–715/L579–585 |

不采用的部分：`a51554f` 日程删除对齐（其把 `deleteEvent` 对齐到 `StringApiResponse`，但 `337ca06` 与 `222ae27` 的该 operation 均为 `OutlookWriteResultApiResponse`；当前 master 已是正确类型，不需改动）、`ed46397` 旧契约快照、`aaec8e5` 属编译适配（若当前基线已无同类错误则不需要）。

## 3. 其余 PR 与附件清单

| PR / 对象 | head | 本单结论 | 依据 |
| --- | --- | --- | --- |
| #115 | `ec9085fb…` | A02 状态与恢复的较完整版本；只吸收 A02 交集（状态聚合、空/加载/失败重试、录音时长口径）。上传取消、冲突提升、`client-operations` 增量留原 PR；契约刷新不采用 | 派工与上文逐文件判定 |
| #109 | `56b910a1…` | #115 的较早版本（A02 逐篇状态），已被 #115 覆盖；保留原 PR，不重复迁入 | 提交内容比对 |
| #111 | `4e6165f8…` | A03/E02 读取恢复 + 上传状态；仅取“单篇失败恢复/隐藏上传记录入口”交集，其余留原 PR | A03/E02 L11/L43–46/L132 |
| #113 | `7195fb11…` | A04 全文搜索；采用范围见 §2；其契约 pin `337ca06` 不采用 | 见 §2 |
| #104 | `88c6d00b…`（base `dea4aab`） | 连续文档/编辑页为主（B01 域）；列表交集仅“可重试加载/列表状态”，可作为 A02-09 的参考；其余留原 PR | PR 文件清单与提交 |
| #106 | `98434d35…` | A03/E02 页面清理与上传历史；交集为“上传记录收起、单篇失败重试”；其余留原 PR。当前 CI 因契约 freshness 红，不以其绿/红作为本单证据 | PR 描述与检查 |
| #93 | `c315e623…` | `contract/openapi.json` blob 与当前 master **完全相同**（`2cd4149b…`），已是基线内容；不重复纳入 | `git rev-parse` 比对 |
| #110 | `81e6b758…` | 快照 pin `337ca06`（`6fed0a41…`），落后当前基线；不纳入 | provenance 与字节比对 |
| 附件索引 `index.csv` | — | 用于定位附件；未从中迁入业务代码 | 派工说明 |

### 3.1 O16 与 R10 的来源回填

编号取自保全附件 17 行索引 `batch-05-补正/原始留档/index-17rows.csv`：**R10 在第 11 行，O16 在第 17 行**（CSV 文件实际行号，含表头；即第 10、16 条数据记录）。快照定位见 `共享索引/总索引.md` 的 `#### R10`、`#### O16` 两节。

| 编号 | 工作树 / 分支 | 采集 HEAD | PR | 接手计划 `reqs` | 原文与工单 |
| --- | --- | --- | --- | --- | --- |
| O16 | `/home/coder/T3/pim-android-a10-b04`，`agent-linux/a10-b04-android` | `6f7c1a666e2a52a5cd0a626c9fff9a6a6799ef55` | #104，固定 `88c6d00bdb8872e3b934cd14b00a4bdbc2807d82`，OPEN | `reqs[9]` A10 → **WO-A10-ACCEPT**，并列 #104/#106/#115 | 原包 A10 确认汇总 L119–129：首读紧凑占位、失败给具体原因与就地重试、已有列表在更新失败时保留内容与位置、每次失败记日志且重试成功后保留原失败记录 |
| R10 | `/home/coder/T3/pim-android`，`codex-linux/android-today-status-20261123` | `9387ae9af0c58dd85eb75a6d43e030ba2b22202a` | 索引 PR 字段为空（本行无 PR） | `reqs[113]` L03 → **WO-L03-DEVICE-TODAY** | 原包 L03 确认汇总 L189–204：从今日进入本机状态，返回今日时保留原查看状态 |

**O16 的本批交集**（WO-A02-LIBRARY / A02-09 与 A10）：

- 保全实测：本地独有 0 个、PR 比现场多 1 个提交；现场另有 2 个未暂存测试文件，补丁 4,552 B，SHA-256 `187453db164b2864ab870afa9a9f31e1749336d9bfac536a47d7b73c877c1d4e`。
- 逐行保全回执已交付：`PIM-工作树保全-20261201/日志/replay-log.json` 中 O16 的 11 项回放检查全部通过，两个文件与补丁见 `共享索引/总索引.md` 第 766 行起。已从 GitHub 读回 #104 固定提交 `88c6d00b…` 的两个完整文件并与 O16 保全副本逐字节对应：`NativeNotesRichEditorTest.kt` SHA-256 `952788731f1f4b90d7c57e1a034ee518066e2e60c218bc9e6a49ecb45fc0610f`（第 241 行验证 Activity 重建后保留整篇源码模式并可连续编辑），`NoteDocumentTest.kt` SHA-256 `b61c0bc0a05a43a8240d7103265bf276d1e7d4dc2e05a4acf90b047de9b55a80`（第 58 行验证正文往返时照片与手写块身份保留）。
- 本切片只取“列表反馈 + 可重试加载”：首读失败的具体原因与就地重试、已有列表在更新失败时保留内容与浏览位置、失败日志与重试后保留旧失败记录。这些正对应 `A02A04AcceptanceRedTest` 的 `libraryLoadFailureOffersInPlaceRetry` 及后续“更新失败保留内容”取证项。
- **不取**：#104 的主体是 B01 连续正文与编辑页 chrome（30 个文件），其余留原 PR #104；两项测试改动**已保全且已收入 #104，随编辑器原工作保留**，本切片不迁入。
- 原工单去向：#104 留在 **WO-A10-ACCEPT** 名下，本切片只回填交集，不关闭原工单；A02-09/A10 的列表失败、位置保留与失败日志按本单自身用例取证。

**R10 的本批交集**：本轮无。R10 的 `9387ae9a` 领先基线 2 个提交、落后 55，差量属 L03 今日原生页的本机状态导航（`WO-L03-DEVICE-TODAY`），与笔记列表/全文搜索入口无交集；索引未记 PR，本表不纳入，原工单去向为 WO-L03-DEVICE-TODAY。

## 4. 契约消费核对与缺口

| 面 | 当前契约 | Android 现状 | 结论/影响 |
| --- | --- | --- | --- |
| 列表 DTO | `NativeNoteSummaryDto` 含 `createdAt`、`lastModifiedAt`、`audio.totalDurationMilliseconds`、`processing.{state,transcriptionState,organizationState,uploadPhase,uploadCreatedAt,transcriptionUpdatedAt,organizationUpdatedAt}`、`hasConflict` | `ApiService.listNativeNotes(offset, limit)` 已存在；`NoteLibraryScreen` 仍用本地 `NoteEntry`，未读这些字段 | 可直接支撑 A02-01/02/03/04 的显示与排序；需新增映射 |
| 列表排序 | `GET /api/v1/native-notes` 只有 `offset/limit`，无 `sort` 参数 | 无服务端排序 | A02-01 的“可切换排序”在客户端对已加载列表排序；分页语义需在验收中说明（本切片只要求列表内排序） |
| 正文同步 | 契约无“保存正文/正文同步状态”端点或字段；`hasConflict` 只是冲突标志 | 列表无同步行实现 | A02-07“正文已同步/同步需重试由真实同步结果驱动”**缺契约支撑**；影响 A02-07 与 A03-07，需上游确认，当前只能做到本机/材料层状态，不能宣称服务器已同步 |
| 搜索 | `GET /api/v1/search` 含 `q/type/limit/scope/match/sort/page/pageSize`；`GlobalSearchResult` 含 `groups/items/totalCount/totalPages`；`SearchResult` 含 `matchedFields/fieldLocations/snippet/sourceState/updatedAt/createdAt/score/sortKey` | `ApiService.search` 只发 `q/type`；无调用点 | A04 需补 `scope/match/sort/page/pageSize` 的 `@Query`；DTO 已生成齐全，禁止手改 |
| 搜索排序/相关度 | 契约为字符串参数，无枚举约束；`score` 可空 | 无消费 | 默认 `relevance` + 两种时间排序按原文；服务端具体评分不在本单硬断言 |
| 身份隔离 | 契约无账号维度的搜索隔离字段；由服务端鉴权与 Q08 规则约束 | 旧行有绑定校验模型 | 以隔离账号实测为准；不得把账号凭据写入日志/工件 |

## 5. 当前可执行断言与证据

- RED：`app/src/androidTest/java/com/pim/app/notes/A02A04AcceptanceRedTest.kt` 6 例，head `f47b78cc16fa0fabd23a5447a52e7bf6be9c32cb`，run `46486735173`，job `142088275469`。
- XML 计数：`tests=193 / failures=6 / errors=0 / skipped=14`（173 通过）；runner 汇总 `Finished 207 tests`。
- 失败用例：`libraryShowsCreatedAndEditedTimesAndBothSortChoices`、`libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause`、`libraryKeepsNoRecordingDistinctFromUnreadableNote`、`libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible`、`libraryLoadFailureOffersInPlaceRetry`、`libraryOpensFullTextSearchFromTheNoteList`。
- 工件：`15410903256`，1,459,926 B，`sha256:b41ca221bbb74b8fa186d786d5019b2b164eba2f60a634699e58a398c7bcbaeb`。
- `3ad40bb`（仅文档）是独立 head；其 Instrumented run `46489183960` skipped，不得与本 RED 混写。

## 6. 待办

1. 等独立复审对 6 例 RED 的逐例裁决；只按被支持的用例转绿。
2. 转绿时按 §1/§2 的“拟采用”范围迁入，并保留来源文件、旧 PR head、采用提交与 PR/Actions 回溯。
3. A02-07 的“真实同步结果”契约缺口需上游确认；在确认前，该子项只能标记为 BLOCKED/NOT-VERIFIED，不得以本地状态冒充已同步。
4. 真实隔离甲/乙、材料/图片/手写命中、分页失败与迟到响应等行为，按原文与 Q08 原工单在后续切片取证。
