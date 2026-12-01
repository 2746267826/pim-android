# A02 逐篇录音时长与异常状态（子岗交接）

工单：`WO-A02-LIBRARY`（A02-03 / A02-04）。子任务：`ctx_75ddc3f8b425` 的「逐篇录音」。
基线：#118 首批草稿 `b19c37d3c4c991bdb52d3d51e889dcc9ca4f441d`
（`codex-linux/a02-a04-android-first-wave`），`origin/master` 起点 `de8ad403`。

## 1. 交付范围

| 文件 | 内容 |
| --- | --- |
| `app/src/main/java/com/pim/app/notes/NoteRecordingSummary.kt` | 逐篇录音摘要模型、身份聚合与列表行组件 `NoteRecordingLine`。 |
| `app/src/test/java/com/pim/app/notes/NoteRecordingSummaryTest.kt` | JVM 单测 7 例：身份聚合、45+20=65、暂停冻结、恢复增长、三态、重读、部分失败、未归属清单。 |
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

受测提交：`6e0601b7f020927b11a3b3bdb6296f32f8177f7d`
（`codex-linux/a02-row-recording-duration` 的 HEAD，两个作业均检出该 SHA）。

### 6.1 API 34 仪器（stable）

| 项 | 值 |
| --- | --- |
| 作业 | `Android Instrumented Tests` run `46569863846`，job `Connected tests (API 34)` = `142378038186` |
| 结论 | job failure；XML 中失败仍只有基线 8 条已知 RED（`A02A04AcceptanceRedTest` 6 条 + `A02A04EditTimeAcceptanceRedTest` 2 条），本子岗 4 条全部 PASSED，0 errors |
| 设备/通道 | `emulator-5554 - 14`，AVD API 34 `google_apis x86_64`，stable `notAnnotation=com.pim.app.RequiresDevice` |
| artifact | `instrumented-test-reports-46569863846`，id `15450567453`，1,519,282 B |
| app XML | `TEST-emulator-5554 - 14-_app-.xml`，`tests=200 / failures=8 / errors=0 / skipped=14 / time=205.954`，sha256 `2f2c24004f3fbdf0aae2f8619463dafe642966674dd04ff1579a19f092e8b1a0` |

本组实测：

| 用例 | 结果 | time |
| --- | --- | --- |
| `libraryRowSumsThisNotesSessionsAt65SecondsAndIgnoresOtherNotesAfterReopen` | PASSED | 0.705 s |
| `libraryRowGrowsWhileRecordingFreezesOnPauseAndContinuesAfterResume` | PASSED | 3.314 s |
| `libraryRowDistinguishesNoRecordingFromUnreadableAndMeasured` | PASSED | 1.284 s |
| `libraryRowKeepsTheSameSummaryAfterScrollingAwayAndBack` | PASSED | 1.334 s |

基线对照：交接记录 `b19c37d3` 的 XML 为 196 条、同 8 条已知 RED；本分支 200 条 =
196 + 本组 4 条，失败集合未变。`A02A04AcceptanceRedTest#libraryAccumulates...` 与
`#libraryKeepsNoRecording...` 仍失败，原因仍是生产 `NoteLibraryScreen.kt` 未接线（本子岗按约定不接）。

### 6.2 构建与单测

| 项 | 值 |
| --- | --- |
| 作业 | `Build Android APK` run `46569864563`，job `build` = `142378038424`，conclusion success |
| 编译 | `Assemble Android instrumentation APK`：`BUILD SUCCESSFUL in 7m 15s`（主源码 + androidTest） |
| 单测 | `:app:testDebugUnitTest --no-daemon`：`BUILD SUCCESSFUL in 8m 59s`（含 `NoteRecordingSummaryTest` 7 例） |
| artifact | `pim-android-v26.12.1001-dev-6e0601b-vc101001`，id `15449854184`，14,667,942 B |

### 6.3 PR

- [PR #119](https://github.com/2746267826/pim-android/pull/119)，base `codex-linux/a02-a04-android-first-wave`。
- 该 base 不是 `master`；`ci.yml` / `android-instrumented.yml` 的 `pull_request` 只监听 `master`，
  故 PR 上没有自动触发的 check，以上两个作业是对本分支 `workflow_dispatch` 的实跑。
- 未修改 `.github/workflows/*`、契约、生成物或共享列表文件。

### 6.4 与生产列表 RED 的逐条对照（同一次 API 34 作业）

同一份 app XML 里，本子岗 4 例通过，而 #118 生产列表的两条录音用例仍失败，差异只在列表接线：

| 用例 | 本分支实际到达处 | 原始 XML 首失败 |
| --- | --- | --- |
| `A02A04AcceptanceRedTest#libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause` | 组件级：65 秒、85 秒、暂停保持、90 秒、结束不重复均已断言通过（`A02RowRecordingDurationTest`） | 生产行文本 `[课堂录音, 本篇有两段录音。, 11月18日 08:00]`，无 65 秒（`kt:171`） |
| `A02A04AcceptanceRedTest#libraryKeepsNoRecordingDistinctFromUnreadableNote` | 组件级：「无录音」/「录音读取失败，原始文件保留」/90 秒已是可区分文本 | 生产行文本 `[纯文字笔记, 第一段文字。, 11月17日 08:00]`，无「无录音」（`kt:219`） |

两条 RED 与 `b19c37d3` 基线同因：`NoteLibraryScreen.kt` 行内尚未渲染 `NoteRecordingLine`。

### 6.5 取证文件

按类切分的同源 XML（逐字节取自 6.1 的完整 app XML，仅筛选 `<testcase>`，suite 计数按筛选结果重写）：

| 文件 | 内容 |
| --- | --- |
| `TEST-api34-app-6e0601b-full.xml` | 完整 app XML，未改动，sha256 `2f2c2400…e8b1a0` |
| `TEST-api34-app-6e0601b-A02RowRecordingDurationTest.xml` | 本子岗 4 例，`tests=4 failures=0` |
| `TEST-api34-app-6e0601b-A02A04AcceptanceRedTest.xml` | 生产列表 6 例，`tests=6 failures=6` |
