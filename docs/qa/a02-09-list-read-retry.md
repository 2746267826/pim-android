# A02-09 列表读取失败与原位重试

任务：WO-A02-LIBRARY / #118 子岗「列表更新失败保留内容及就地重试」。本分支只持有读取/重试
状态、故障用例与验证；`NoteLibraryScreen.kt`、`NoteRepository.kt` 等共享文件的具体差量见
文末「集成差量」，由 #118 原岗 `ctx_14764689da61` 统一接入。

## 三条用户路径

| 路径 | 故障输入（真实磁盘） | 页面可见 | 恢复动作 | 恢复后核对 |
| --- | --- | --- | --- | --- |
| 已有单篇读取失败 | 仅损坏其中一篇 `note.json`，其余可读 | 失败留在该行（行标题、具体原因），不出现整页失败条 | 行内「重试读取此篇」 | 同一 `noteId`、同一行序；修复后正文读回，无重复行 |
| 整份列表首读失败 | `notes` 根目录整体移走，原位置放普通文件；清空内存快照后按启动入口 `initialize()` | 本页顶部「本机记录读取失败」+「重试读取」；不显示“从一页空白开始” | 本页「重试读取」 | `loadFailure` 清除、失败记录保留；恢复完整列表，每篇一次 |
| 已显示列表刷新失败 | 列表已显示后同样破坏根目录，经刷新入口 `NotesViewModel.refreshLibrary()`（菜单「刷新本机记录」的同一实现） | 「更新失败」+「重试更新」；已有行、正文与首个可见行（浏览位置）不变 | 本页「重试更新」 | 按 `noteId` 与磁盘完整行序一致；新增笔记出现；每篇一次；旧记录保留 |

失败状态在 `NotesState` 中分开保存：`loadFailure`（首读）、`refreshFailure`（刷新）、
`readFailures`（全部实际失败记录，成功重试后仍保留，便于追溯）。单篇失败使用
`NoteEntry.damaged/readProblem`，不进列表级失败。

## 测试

JVM（Robolectric，`build-android` 作业执行）：

- `NoteLibraryReadRecoveryTest.missingRootIsAnEmptyLibraryNotAReadFailure`
- `NoteLibraryReadRecoveryTest.firstReadFailureIsNotAnEmptyLibraryAndRetryRecoversEveryNoteOnce`
- `NoteLibraryReadRecoveryTest.refreshFailureKeepsRowsAndRetryRereadsTheCompleteListOnce`
- `NoteLibraryReadRecoveryTest.damagedRowRetryKeepsItsIndexOfIdentityAndNeverDuplicates`

API 34 仪器（`connected-android` / `android-instrumented.yml`）：

- `A02ListReadRetryAcceptanceTest.singleDamagedRowRetriesInPlaceKeepingIdentityAndOrder`
- `A02ListReadRetryAcceptanceTest.firstListReadFailureIsNotAnEmptyLibraryAndRetryRecoversTheListInPlace`
- `A02ListReadRetryAcceptanceTest.refreshFailureKeepsVisibleRowsAndPositionThenRetryRestoresCompleteOrderOnce`

原有 `A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` 保持不动（单篇损坏的首个
失败基线），本文件的三条用例补充恢复后行序、浏览位置与无重复。

## 集成差量（交 #118 原岗）

共享文件改动位置（相对 `src/client-android/app/src/main/java/com/pim/app/notes/`）：

- `NoteFileStore.kt`：`NoteEntry.readProblem` 字段；`entries()` 改为
  `dedupeNoteEntries(readableFolders()…)`；新增 `readableFolders()`：根目录缺失=空库，
  存在但不可列=抛错（首读失败与成功空集合区分）。
- `NoteRepository.kt`：`NotesState.loadFailure/refreshFailure/readFailures`；`initialize()`
  失败记录 FirstRead 并保留已有行；`reload()` 失败只记录 Refresh、不替换 entries/documents，
  并向调用方重新抛出；新增 `retryLoad()`（按失败域回到 `initialize()`/`reload()`）、
  `retryReadNote(id)`（按 id 原位替换）、`recordReadFailure()`、
  `resetInMemoryStateForTest()`（internal，仅测试接缝）。
- `NotesViewModel.kt`：`retryLibraryLoad()`、`retryReadNote(id)`、`refreshLibrary()`。
- `NotesHomeScreen.kt`：把上述三个动作接到 `NoteLibraryScreen` 的 `onRetryLoad`、
  `onRetryReadNote`、`onRefreshNotes`。
- `NativeNotesScreen.kt` / `NativeNotesActivity.kt`：编辑页内嵌的同一列表也接上三个动作，
  避免从编辑页进入列表时重试按钮变成空实现。
- `NoteLibraryScreen.kt`：失败条渲染在 `LazyColumn` 之外（不插入行索引、不改变滚动偏移）；
  顶部「更多」新增「刷新本机记录」；损坏行渲染 `NoteRowReadProblem` 行内重试。
- 新文件 `NoteLibraryLoadState.kt`（失败域、记录、文案、按 id 替换/去重）、
  `NoteLibraryLoadFeedback.kt`（首读/刷新/行内三类可见控件）。

`NoteRepository` 的读取/重试路径同时供 e139 磁盘读回用例使用：刷新失败期间保留
`entries/documents`，`readFailures` 记录保留；重试成功后 `documents` 来自磁盘实际读回
（测试通过在故障窗口后新写一篇笔记并在重试后核对其正文证明）。

## 受测提交与 Actions

受测提交：`d064eb413e1782c2ad51c6a3dff96776f98ff910`（分支 `2746267826/a02-list-inline-retry`
顶端，两次运行都按该树 checkout，无本地未提交改动）。两次运行同 SHA 同输入，可直接复用。

### API 34 仪器（stable，`@RequiresDevice` 不计）

- run `46585718423` —— Android Instrumented Tests（`workflow_dispatch`, mode=stable）
- job `142431017998` —— Connected tests (API 34)
- artifact `15456893841` —— `instrumented-test-reports-46585718423`
- 原始 XML `outputs/androidTest-results/connected/debug/TEST-emulator-5554 - 14-_app-.xml`
  （tests=199, failures=8, errors=0, skipped=14）

本岗三条用例全部通过（同一次运行、同一台 API 34 模拟器）：

| 用例 | 结果 | 实际到达的断言 |
| --- | --- | --- |
| `singleDamagedRowRetriesInPlaceKeepingIdentityAndOrder` | PASS（1.108s） | 只损坏中间一篇后行序不变、无整页失败条；文件仍损坏时就地重试仍是同一行同一位置；修复后从同一行动内重试正文读回，`noteId` 唯一 |
| `firstListReadFailureIsNotAnEmptyLibraryAndRetryRecoversTheListInPlace` | PASS（1.056s） | 根目录整体移走后 `loadFailure.scope=FirstRead`、`loaded=false`、行集为空且不显示“从一页空白开始”；本页「重试读取」后 `loadFailure` 清除、三篇按磁盘行序各出现一次 |
| `refreshFailureKeepsVisibleRowsAndPositionThenRetryRestoresCompleteOrderOnce` | PASS（2.416s） | 先经「更多 → 刷新本机记录」入口、滚到底部取首个可见行为锚点；刷新故障后行序、正文与首可见行完全不变；恢复后新增笔记读回，`noteId` 行序与磁盘独立读回一致、每篇一次 |

恢复后的 `noteId` 行序（用例写入 logcat，随 artifact 归档）：

- 单篇：target `21b4f373-fab1-4751-a9c4-503913d21043`，indexBefore=1，
  orderBefore=`46460963…, 21b4f373…, 9c384702…`，recoveredOrder 同序，documents 三篇齐全。
- 首读：恢复行序 `095bab5e…, 681f70ad…, 8a8ccef…`（三篇各一次），
  `loadFailure=null`，`readFailures` 保留 `FirstRead reason=文件损坏或存储不可用 attempt=1`。
- 刷新：anchor `0286bc3b…`，visibleBefore 与 visibleAfter 完全相同（5 行），
  orderAfter 为 orderBefore 前缀 + 新写入 `6102744e…`，与 `NoteFileStore(notesRoot).entries()`
  的独立读回顺序逐项相同（10 篇各一次）。

### JVM 单元（Robolectric）

- run `46585714112` —— Build Android APK，job `142431005421` 成功
- 同作业执行 `:app:testDebugUnitTest` 全模块，`BUILD SUCCESSFUL`；`NoteLibraryReadRecoveryTest`
  四例在其中，作业未单列每类输出，故按“模块全绿且用例已编译进该任务”记为通过。

### 与基线 61a637db 的对照

基线 run `46516564677` / job `142193753342` / artifact `15425078218`（tests=193, failures=6）：

- `A02A04AcceptanceRedTest.libraryLoadFailureOffersInPlaceRetry` 当时首个失败是
  「读取失败应提供就地“重试”入口；实际可点击文本：[]」。
- 本树同用例首个失败推进到尾部「成功重读后不得残留该笔记的失败行」
  （`A02A04AcceptanceRedTest.kt:320`）：此时已删掉该笔记并 `reload()`，失败原因不再出现，
  断言读到的是重读后尚未重组完成的旧行节点。判定为用例缺少重组等待（`rowTexts` 前未
  `waitForIdle`/`waitUntil`），不是功能差量；本岗不改基线用例，转交 #118 原岗确认。

当前 8 红均非本岗用例：6 条来自基线 `61a637db` 已声明的 RED
（`libraryOpensFullTextSearchFromTheNoteList`、`libraryKeepsNoRecordingDistinctFromUnreadableNote`、
`libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause`、
`libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible`、
`libraryShowsCreatedAndEditedTimesAndBothSortChoices`、`libraryLoadFailureOffersInPlaceRetry`），
另 2 条是 `b19c37d` 为 A02-04 e139 新增的 RED 锚点
（`A02A04EditTimeAcceptanceRedTest.libraryMarksFirstNoteMaterialSaveAsLastEditWithoutChangingCreation`、
`libraryShowsUnknownEditTimeForLegacyNotesAndSortsByCreation`，均因行内缺“最后编辑”）。
因此该 run 结论为 **failure**，但本岗路径全部到达并通过。

作废的运行（不作为证据）：`46580657656`、`46580692743`、`46581283374`（`1e0bf8e`，两条本岗用例
受未合并语义树取文案影响而假失败）、`46584248441`、`46584273172`、`46585250911`、`46585285494`（均为
旧 SHA 或已被取消）。
