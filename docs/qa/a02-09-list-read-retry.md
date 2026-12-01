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

（运行后回填：受测 SHA、API 34 run/job、artifact、原始 XML、实际到达的断言）
