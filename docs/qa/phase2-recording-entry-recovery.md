# 第 2 期 Android 首条流程：A01、C01、C02、C22

日期：2026-12-01（Asia/Shanghai）
工作树：`/home/coder/orca/workspaces/pim-android/phase2-recording-entry-recovery`
分支：`2746267826/phase2-recording-entry-recovery`
基线：`origin/master` = `de8ad403750a83d0f511b82e5c2d993d69c02d6b`

本切片只处理 Android 现有笔记入口、录音权限反馈、同一篇笔记内的开始/暂停/继续/停止、
App 重启后的本机录音恢复，以及本机稿/录音会话身份读回。快捷入口、锁屏/后台通知、压缩格式、
上传、转写和跨端协同仍归各自工单，不在本切片冒充通过。

## 1. 原文编号与正式入口

| 编号 | 原文行 | 正式入口 | 本切片采用的行为 |
| --- | --- | --- | --- |
| A01 | `A01-开始笔记与录音.md` 第 256 行（第九轮反馈与确认状态）及上方验收清单 | 笔记库“新建记录” → 编辑页 → 录音按钮 | 新建后进入编辑页，不自动开录；麦克风与通知条件不满足时不开录、笔记仍可编辑并提供授权/设置入口；另一篇录音中时显示标题和返回/继续选择，原归属不变 |
| C01 | `C01-手动开始与结束录音.md` 第 66 行（用户确认） | 编辑页录音 dock、录音面板、右上角“结束” | 同一篇手动开始、继续编辑正文、暂停/继续、停止当前段、结束整篇时停止并固定材料 |
| C02 | `C02-暂停与继续录音.md` 第 59 行（用户确认） | 录音 dock、录音面板、系统通知 | 暂停停止采集并冻结已写样本时长；继续回到同一用户录音段；停止当前段后再次开始另起一段；结束整篇停止录音或暂停状态 |
| C22 | `C22-应用重启后恢复录音.md` 第 47 行（用户确认） | 笔记列表行 → 原笔记“本篇录音” | 冷启动扫描本机录音目录，修复可读 WAV 头，保持原笔记归属和会话 id；列表显示“录音已中断”，点按回到原笔记查看、回放或手动继续 |

原文同时确认：列表中的中断标识由 Android 和 Windows 共同补齐；C22 的自动续接边界沿用 C13。
本切片只证明 Android 本机部分。

## 2. #96、#114 与当前主线比较

### #96 / X-AND-A01 `665b0df71251`（MERGED）

- 这是 A01 Android 切片的历史基线，已通过合并进入当前 `master`（`git merge-base --is-ancestor 665b0df71251 master` 为真）。
- 独有行为：`RecordingStartPolicy` / `RecordingRestorePolicy` / `RecordingRequestGate` 的权限与异步文档状态机；
  `RecordingPermissionsInspector` 对麦克风、通知权限、通知总开关和录音渠道的统一门禁；
  `NativeNotesActivity` 的设置返回重查与进程重建恢复；另一篇笔记录音时的标题/返回/继续选择；
  `NoteLibraryLaunchGate` 防重复新建；对应 JVM 与 stable connected 用例。
- 本切片把这些视为**现有实现**，不重复实现；只补 C22 在共享笔记列表上的缺口。

### #114 `e0ca33e5625d6ed8ea11decf10ab18b8b4c29069`（OPEN）

`#114` 是从 `1ee2fe2` 分出的混合分支，和当前主线相比包含三类内容：

| 内容 | 代表文件 | 归属/处理 |
| --- | --- | --- |
| L10 快捷入口录音：桌面小组件、快捷方式、QS Tile、快捷入口权限反馈 | `QuickNoteEntryActivity.kt`、`QuickRecordingGate.kt`、`ExternalNoteCreationStore.kt`、`RecordingPermissionFeedback.kt` | 归 L10 工单；**不收入**本切片。它证明的是“系统快捷入口 → 新建笔记 → 请求录音”，不是本切片的现有笔记入口 |
| L11 深色模式 | `AppearancePreference.kt`、`PimAppearance.kt`、`PimColorTokens.kt`、`PimTheme.kt` | 归 L11 工单；不收入 |
| L12 应用内更新改为浏览器跳转 | `ReleaseBrowser.kt`、`UpdateCheckClient.kt`、`UpdateState.kt` | 归 L12 工单；不收入 |
| 编辑器/手写纸面主题差量 | `note-editor/src/*`、`InkCardD04Test.kt` 等 | 归对应编辑器/视觉工单；不收入 |

`#114` 没有 C01、C02、C22 的本机录音恢复差量；它的 `RecordingPermissionFeedback` 只服务 L10
快捷入口，不能代替本切片的现有笔记入口。`#114` 的 `QuickRecordingGate` 证明“快捷入口必须等待目标笔记
保存完成再开录”的状态机思路，但本切片不复制其入口或代码。

### 当前主线 `de8ad403`

- 已包含 #96 的 A01 权限/归属切片，以及后续 C03/C04/C15 的录音中断恢复和通知门禁。
- 本机录音恢复内核已存在：`RecordingRepository.initialize()` 冷启动扫描、`RecordingFileStore.recover()`
  修复 WAV 头并标 `ProcessEnded`、`RecordingEngine` 保持 `noteId` 和会话 id、编辑页已有中断提示和
  “继续本次录音”。
- **确认缺口**：共享笔记列表 `NoteLibraryScreen` 只显示活跃录音卡片，不显示已恢复的 `Interrupted` 会话；
  用户冷启动后能在编辑器内看到恢复材料，但列表没有“录音已中断”入口，无法按 C22 从原笔记进入。
  本次修复在列表行显示中断标识；标识来自本机 `RecordingSession.noteId` 与会话 id，不新增服务端字段。

## 3. 实现位置

| 编号 | 实现 | 验证 |
| --- | --- | --- |
| A01-AND-01 新建进入编辑页、不自动开录、库页防重复 | `NotesHomeScreen.kt`、`NoteLibraryScreen.kt`、`NotesViewModel.create/createForLibraryLaunch`、`NoteLibraryLaunchGate.kt` | `NativeNotesA01BehaviorTest.repeatedCreateOpensOneEditorAndNeverStartsRecording`、`libraryLaunchCreatesAtMostOneNoteUntilTheScreenReturns` |
| A01-AND-02…05 麦克风/通知/总开关/渠道开录门禁 | `RecordingPermissions.kt`、`RecordingController.start`、`RecordingService.onStartCommand`、`RecordingPermissionNotice` | `RecordingBoundaryTest`、`RecordingServiceGateTest`、`RecordingPermissionSettingsTest` |
| A01-AND-06 设置返回重查与恢复入口 | `NativeNotesActivity.onResume/refreshRecordingPermissions/openRecordingSettings`、`RecordingPermissionSetting` | `RecordingPermissionSettingsTest`、`RecordingPermissionUiTest` |
| A01-AND-07/08 另一篇录音标题与返回/继续选择 | `NativeNotesScreen.kt`、`NoteEditorChrome.kt`、`NoteLibraryScreen.kt` | `NativeNotesA01BehaviorTest.anotherActiveNoteOffersChoiceAndKeepsItsSessionOwnership` |
| A01-AND-09/11 权限等待/异步初始化/恢复状态机 | `RecordingRequestGate.kt`、`RecordingStartPolicy.kt`、`RecordingRestorePolicy.kt`、`NativeNotesActivity` saved state | `RecordingRequestGateTest`、`RecordingStartPolicyTest`、`RecordingRestorePolicyTest` |
| C01/C02 同篇开始、暂停、继续、停止 | `NoteEditorDock`/`PimRecordingPill`、`NoteRecordingsSheet`、`RecordingController`、`RecordingService`、`RecordingEngine` | `RecordingServiceRecoveryTest`、`RecordingRepositoryContinuationTest`、`NoteInterruptedRecordingUiTest`；真机实际采集另列 |
| C22 冷启动文件恢复、WAV 头修复、原笔记/会话身份 | `RecordingRepository.initialize`、`RecordingFileStore.recover`、`PcmWavFile.recover`、`RecordingEngine` | `RecordingEngineTest.recoveryRepairsStaleWavHeaderFromActualPayloadAndDoesNotRestartCapture`、`NoteRecordingColdStartRecoveryTest` |
| C22 列表“录音已中断”标识并点按回原笔记 | `NoteRecordingRecovery.kt`、`NoteLibraryScreen.kt` | `NoteRecordingRecoveryTest`、`NativeNotesRecordingRecoveryUiTest` |

## 4. 失败对照与修复

先交正常入口的可执行 RED：

1. 在笔记库点“新建记录”，进入编辑页。
2. 通过真实 `RecordingRepository` 写一条本机录音（本用例不使用麦克风，只构造中断状态）。
3. 结束该录音并返回列表。
4. 断言列表行出现“录音已中断”，点按后回到同一篇笔记、同一录音会话，并能从“本篇录音”继续。

RED 运行：

- run `46682633784`，head `b60fdf7ae6af84c3e5390f11f045ea2ff38ac1ff`（仅新增 RED 用例）。
- job `Connected tests (API 34)` / `142767937158`，stable 模式（排除 `@RequiresDevice`）。
- XML：`outputs/androidTest-results/connected/debug/TEST-emulator-5554 - 14-_app-.xml`。
- 统计：188 项、1 failure、0 error、14 skipped；唯一失败为
  `NativeNotesRecordingRecoveryUiTest.interruptedRecordingShowsOnNormalLibraryRowAndReopensTheSameNoteAndSession`，
  断言为找不到 `note-interrupted-recording-<noteId>`（`Failed to perform isDisplayed check`），
  是行为 RED，不是编译失败。

修复后同一用例 GREEN：

- 快速对照 run `46690882975`，head `61da414b2b8c5e817cf083e25d71680fbb8345f5`，stable 模式。
- job `Connected tests (API 34)` / `142797699295`；XML 路径同上；统计 188 项、0 failure、0 error、
  14 skipped，`NativeNotesRecordingRecoveryUiTest` 目标用例 PASS。
- 同一 head 的完整 `CI` run `46694550387`：`resolve-version`、`build-android`、`build-shell-android`、
  `Contract freshness`、`Contract codegen freshness`、`Connected tests (stable)` 与 `CI Gate` 全绿；
  `release` 因非 `master` 事件 skipped。完整 CI 的 connected XML 仍为 188 项、0 failure、0 error、
  14 skipped，同一目标用例 PASS。

该用例不调用调试录音页、不启动 AVD、不访问真实麦克风；`RecordingRepository` 的真实 manifest/WAV
与 `noteId` 是本机生产路径。

## 5. 证据边界

### API 34 x86_64 模拟器

- 作业：GitHub Actions `Android Instrumented Tests` → `Connected tests (API 34)`，stable 模式
  （`notAnnotation=com.pim.app.RequiresDevice`）。
- 设备：仓库既有 `reactivecircus/android-emulator-runner` 的 API 34 `google_apis` x86_64 AVD。
- 结果与 XML：`Android Instrumented Tests` stable run `46690882975`（job `142797699295`）和完整
  `CI` run `46694550387`（job `142810932755`）均为 188 项、0 failure、0 error、14 skipped；
  XML 位于 `outputs/androidTest-results/connected/debug/TEST-emulator-5554 - 14-_app-.xml` 的
  `instrumented-test-reports-46690882975` / `instrumented-test-reports-46694550387` artifact。
- 模拟器只证明 Compose/状态/本机文件路径，不是真机录音证据。

### 固定隔离 Test API

- 本切片不调用 API：A01 的离线新建/重连发布、C22 的固定材料上传、C12 的 Ogg/Opus 处理均不在本切片；
  笔记和录音只写 `noBackupFilesDir`。
- 因此本切片没有固定隔离 Test API 的请求证据，也没有用真实生产 API 替代。
- 需要 API 才能证明的 A01-FULL 离线新篇发布、F 项上传、G/H 项转写/整理保持 `NOT-VERIFIED`。

### 获准真机

- 本机不启动本地 AVD、不跑 Gradle、不接真实设备；本切片没有真机操作证据。
- 真机麦克风输出、硬件路由、锁屏/切应用、真实进程被杀或设备重启均为 `NOT-VERIFIED`。

## 6. 剩余矩阵

| 条目 | 状态 | 说明 |
| --- | --- | --- |
| A01 现有笔记入口、权限反馈、另一篇录音归属 | `PASS`（stable run `46690882975`） | 当前主线 #96 实现 + 本切片回归 |
| A01-FULL 完全断网新篇、重连自动发布、多端协同 | `NOT-VERIFIED` | 超出本切片；不得从本切片推断 |
| C01 手动开始/结束、录音中继续编辑 | `PASS`（JVM/stable 状态） | 真实麦克风与真实 UI 长时行为另列 |
| C02 暂停/继续/停止当前段/结束整篇 | `PASS`（JVM 服务/仓库） | 真机锁屏、通知操作 `NOT-VERIFIED` |
| C22 冷启动文件发现、WAV 头修复、原笔记/会话身份 | `PASS`（JVM/模拟器） | 真实进程杀灭/设备重启 `NOT-VERIFIED` |
| C22 列表中断标识与点按回原笔记 | `PASS`（runs `46690882975` / `46694550387`） | RED/GREEN 见第 4 节 |
| C22 Ogg/Opus 与 C12 时间轴 | `NOT-VERIFIED` / 另单 | 当前 Android 本机录音是 16 kHz PCM WAV；C12 压缩格式不在本切片 |
| C01 宽屏右上/窄屏左下、5 秒自动收起 | 不收入 | 视觉布局工单；本切片只收功能状态 |
| L10 快捷入口录音 | 不收入 | #114 / L10 工单 |
| L11 深色模式、L12 更新下载 | 不收入 | #114 / L11、L12 工单 |

## 7. 实际执行命令与结果

- `git diff --check`：PASS（当前工作树）。
- `bash scripts/ci/check-contract-kotlin.sh`：PASS，生成物与 `contract/openapi.json` 逐字节一致。
- `bash scripts/ci/check-contract-freshness.sh`：PASS（快照与上游不可变 commit 逐字节一致）。
- Android build/unit/connected：**不在本机执行**；只使用 GitHub Actions 结果。完整 `CI`
  run `46694550387` 在 head `61da414b2b8c5e817cf083e25d71680fbb8345f5` 上全绿。

## 8. 禁止项确认

- 未修改 `.github/workflows/*`、门禁、分支保护或契约生成物。
- 未新增/手写 API 端点、DTO 或生成文件；未接触生产数据库、生产日志或生产数据。
- 未直推 `master`，未写 #118；候选分支只用于 Actions 与负责人后续 PR/QA。
