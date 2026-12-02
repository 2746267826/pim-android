# A02 逐篇录音时长与异常状态（子岗交接）

工单：`WO-A02-LIBRARY`（A02-03 / A02-04）。子任务：`ctx_75ddc3f8b425` 的「逐篇录音」。
基线：#118 首批草稿 `b19c37d3c4c991bdb52d3d51e889dcc9ca4f441d`
（`codex-linux/a02-a04-android-first-wave`），`origin/master` 起点 `de8ad403`。

## 1. 交付范围

| 文件 | 内容 |
| --- | --- |
| `app/src/main/java/com/pim/app/notes/NoteRecordingSummary.kt` | 逐篇录音摘要模型、身份聚合与列表行组件 `NoteRecordingLine`。 |
| `app/src/test/java/com/pim/app/notes/NoteRecordingSummaryTest.kt` | JVM 单测：身份聚合、45+20=65、暂停冻结、恢复增长、三态、重读。 |
| `app/src/androidTest/java/com/pim/app/notes/A02RowRecordingDurationTest.kt` | 具名仪器断言：真实仓库/真实 WAV 下的 65 秒、不串篇、滚动/重开、暂停、三态。 |

表中 `app/` 以 `src/client-android/` 为根。

**不包含**：`NoteLibraryScreen.kt`、`NotesViewModel.kt`、`NoteRepository.kt` 的接线。
共享列表行接线按交接约定由 #118 原岗（`ctx_14764689da61`）落地。

## 2. 实现口径

- **身份**：只用本机 `RecordingSession.id`（录音会话身份）与 `RecordingSession.noteId`（所属笔记）。
  时长取 `chunks` 已写入样本数；不读文件 mtime、不看材料版本，也不新增服务端字段。
- **本篇过滤**：`noteId == entry.id` 才计入；另一篇的录音绝不出现在本行。
- **身份去重**：实时会话 `RecordingState.session` 与归档 `RecordingState.archives` 可能同时含有同一
  `id`（刚结束/录制中），按 id 去重并以实时样本为准；结束后不会把当前会话与归档重复相加。
- **暂停/恢复**：暂停不写新样本，摘要从样本推导，所以暂停期间显示值停止；恢复继续累加。
- **三态**：
  - 已确认没有录音 → `无录音`；
  - 有实际时长 → `录音 HH:MM:SS`（有损坏分片时追加 `· 部分录音读取失败`）；
  - 只有读取失败 → `录音读取失败，原始文件保留`（不显示 0 秒，不冒充「无录音」）；
  - `RecordingState.initialized == false` → `录音信息读取中`（尚未读取 ≠ 无录音）。
- **无法归属的 manifest**（JSON 解析失败、没有 noteId）：不强行归属到任何一篇；
  `unattributedRecordingArchives(recording)` 供列表整体提示使用。
- **笔记本体读不到**（`NoteEntry.damaged`）：接线时传 `noteReadable = false`，不渲染录音摘要，
  保留列表原有的「无法读取，原材料保留」。

## 3. #118 原岗接线（一行）

在 `NoteLibraryScreen.kt` 的 `items(entries, key = { it.id })` 行内，已有左侧时间行的下方加入：

```kotlin
NoteRecordingLine(entry.id, recording, noteReadable = !entry.damaged)
```

- 该组件已带 `testTag("note-duration-${entry.id}")`；文本为上面的三态/时长。
- 同一 `RecordingState` 已在 `NoteLibraryScreen(recording = ...)` 参数中，无需新增仓库依赖。
- 尚未读取（`!recording.initialized`）时组件显示「录音信息读取中」，不会先写「无录音」。

## 4. 具名用例

仪器（API 34 stable 通道）：

| 用例 | 断言 |
| --- | --- |
| `libraryRowSumsThisNotesSessionsAt65SecondsAndIgnoresOtherNotesAfterReopen` | 45 s + 20 s = 65 s；另一篇 10 s 不串入（不得 75 s）；新仓库实例只读本机归档，65 s 不变。 |
| `libraryRowGrowsWhileRecordingFreezesOnPauseAndContinuesAfterResume` | 65 s → 录制中 85 s → 暂停 2.5 s 保持 85 s → 恢复 90 s → 结束 90 s（不得 115 s）。 |
| `libraryRowDistinguishesNoRecordingFromUnreadableAndMeasured` | 「无录音」/「录音读取失败，原始文件保留」/90 s/部分失败 45 s 四态可区分；未初始化显示「录音信息读取中」。 |
| `libraryRowKeepsTheSameSummaryAfterScrollingAwayAndBack` | 滚动离开再滚回后同一篇仍为 65 s；宿主为测试内 LazyColumn，生产列表接线归原岗。 |

JVM（`build-android` 的 `:app:testDebugUnitTest`）：

| 用例 | 断言 |
| --- | --- |
| `sumsOneNotesSessionsByIdentityAt45Plus20SecondsAndKeepsOtherNotesOut` | 65 s、2 次、另一篇 10 s。 |
| `liveSessionGrowsThenPauseHoldsAndResumeContinues` | 暂停 2 s 不增长；恢复 90 s；同身份只计一次。 |
| `reopenedArchiveReadKeepsTheSamePerNoteDuration` | 重新从本机归档读回仍是 65 s。 |
| `distinguishesNoRecordingFromUnreadableAndMeasured` | 三态文本与 0 秒反例。 |
| `readingStateIsNotReportedAsNoRecording` | 未初始化 ≠ 无录音。 |
| `unparsableArchiveStaysUnattributedInsteadOfClaimingNoRecordingForEveryNote` | 无法解析的 manifest 计入整体未归属数。 |
| `goodSessionsRemainMeasuredAndFlagThePartialReadFailure` | 45 s 可用 + 30 s 损坏 → 45 s 并标注部分失败。 |

## 5. 数据与量纲声明

- 65 秒是原文「45 分钟 + 20 分钟 = 1 小时 5 分」的同比例缩小，不是 65 分钟。
- 录音由真实 `RecordingEngine` 写入 16 kHz PCM WAV + `manifest.json`；没有真实麦克风输入，
  也没有网络或服务端数据。`RecordingPhase.Paused` 的归档在 `archives(recover = true)` 时会被
  生产恢复为 `Interrupted/ProcessEnded`（样本保留 20 s）；活暂停由真实 `pause()/resume()` 覆盖。
- 覆盖设备：GitHub Actions `emulator-5554 - API 34`（google_apis x86_64），stable 通道
  `notAnnotation=com.pim.app.RequiresDevice`。

## 6. 验证记录

（Actions 作业与原始 XML 在本分支推送后回填。）
