# Q07 / F03 / F09 Android 留存与冲突取证

## 基线与范围

- 基线：`f67666c7e6af0a476619111353ad08c1d309e429`（#118 上传链路）。
- 本分支只改 Android；不修改契约快照、生成契约 Kotlin、工作流或门禁。
- e377 裁决优先：完整 `Conflict` 保留本机原件；只有权威回执确认某候选已解析且满足
  `Uploaded` 完整性与引用保护时，才清理该候选副本。

## 基线缺口（普通完整 Uploaded）

- `NoteUploadEngine.runLocked` 在收到完整 `Uploaded` 回执后只保存任务，
  `NoteUploadWorker` 直接返回成功；`NoteUploadReconciler` 刷新/`promote` 也不删除本机副本。
- 本机持久位置仍是 `notes/<noteId>`、`recordings/<sessionId>`、
  `note-material-versions/<versionId>`、`note-material-versions/blobs/<sha256>`、
  `notes/.edit-history/<noteId>.json`；`note-uploads/<jobId>.json` 是回执与云端读回入口。
- 因此基线存在“服务器确认完整、本机固定材料仍长期留存”的业务缺口；实现见
  `NoteRetentionEngine`、`NoteRetentionRepository`、`NoteRetentionStaging` 与
  `NoteUploadWorker` 的完成后触发点。

## 安全清理条件

`NoteRetentionEngine.tryClean` 只在以下条件同时成立时进入删除：

- 任务 `phase=Uploaded`，服务器回执 `phase=Uploaded`、无冲突、逐文件完整；
- 回执与任务版本、笔记、修订、总字节一致，且服务器重新读回仍为 `Uploaded/current`；
- 同一笔记没有未解决冲突、没有活动上传、没有未完成的固定版本；
- 当前账号和服务器的持久绑定与任务一致；
- 固定清单 `input.json`/`manifest.json` 的 SHA-256 与任务一致；
- 本机正文仍是该修订且与冻结稿逐字一致，照片、手写预览、录音清单与音频分块逐项摘要一致；
- 录音未活动、没有编辑/播放/导出/上传占用，共享录音/Blob 仍被其他版本引用时不删除。

任何不满足项都写 `Protected` 或 `Failed` 及具体原因。删除先把版本、录音、正文目录
原子改名到 `.retention-staging`，改名后重新核对占用/冲突/账号，再逐项删除；正文放在
最后删除。部分删除失败时已删除项不回滚、失败项恢复，记录 `versionCopyReleased` 与
`pendingRecordingIds`，下次检查继续清理剩余副本。成功/失败日志只包含任务、版本、笔记、
字节、原因和失败项，不含正文、音频、令牌或私有标识。

### 并发与失败边界

- **Blob 引用复核与删除同一临界区**：`NoteMaterialStore.deleteUnreferencedBlobsForVersion`
  在 `diskLock` 内重新扫描所有其他固定版本的 `manifest.json`/`files.json` 后再删除候选。
  准备任务在旧候选集合确定后复用同一 SHA-256 并登记新引用时，旧候选不会删掉新版仍需的
  Blob。`NoteRetentionEngine` 不再分开调用引用扫描与删除。
- **占用退出闸门**：最终云端复核通过后，`NoteMaterialUsage.beginRetirement` 在同一把锁内
  复核 `note:`/`version:`/`recording:` 键并把它们标为正在退出。此后新的编辑、播放、导出
  登记会收到 `NoteMaterialBusyException`，不能在删除提交窗口拿到即将删除的原件；复核
  失败或清理回滚时关闭 `Retiring` 恢复登记。编辑页/播放入口会提示稍后重试，导出失败
  保留原件和固定材料。
- **部分失败可续清**：只有全部副本、Blob 与编辑历史都成功才写 `Cleaned`。Blob 删除失败
  进入 `Failed` 并持久化 `pendingBlobHashes`；编辑历史失败进入 `Failed` 并持久化
  `pendingHistoryDelete`。固定版本目录已释放时仍可由“检查当前保留项”重试剩余项。
  `releasedBytes` 只累计实际删除的暂存文件字节与成功删除的 Blob 字节；仍被其他版本
  引用或删除失败的 Blob 不计入。

## 保护矩阵

| 场景 | 状态 | 行为 |
| --- | --- | --- |
| 普通完整 `Uploaded` 且无占用/共享引用 | `Cleaned` | 删除本版本固定副本、正文、专属录音、编辑历史；保留任务回执和云端版本 |
| 完整 `Conflict` | `Protected` | 保留正文、固定版本、录音；不按服务器 current 推断远端已解决 |
| 只看到另一个 current / 回执过期 | `Protected` | 保留本机原件，等待重新读回 |
| 本机修订已更新或正文摘要不一致 | `Protected` | 不删除可能包含新编辑的正文 |
| 编辑、播放、导出、上传重试占用 | `Protected` | 进程内占用消失后可再次检查 |
| 最终复核后才登记占用 | `Protected`/拒绝登记 | 闸门内已登记的占用保留原件；闸门后的新登记快速失败并提示重试 |
| 共享 Blob/录音仍被其他版本引用 | 保留共享项 | 只回收无引用的 Blob/录音 |
| Blob 引用在旧候选确定后才登记 | 保留共享项 | 原子复核与删除在同一临界区完成 |
| 账号或服务器切换 | `Protected` | 回到原目标后重试 |
| 暂存/删除失败 | `Failed` | 保留仍存在的原件，记录原因并支持再次检查 |
| Blob 或编辑历史部分失败 | `Failed` | 固定版本已释放时仍保留待删 Blob/历史标记，手动入口继续清理 |
| 全局解决回执缺失 | `BLOCKED` | 已发布 OpenAPI 无解决回执字段；不得用本机 `resolutionVersionId` 推断远端解析 |

## Q07 设置入口

- 入口：设置 → 存储与缓存（`NoteRetentionSettingsSection`，tag `settings-retention`）。
- 显示本机固定材料数量/实际占用、已上传材料、已清理、受保护、待上传/待处理及
  “检查当前保留项”；逐项显示服务器版本、回执冲突/当前态、大小、状态与保留原因。
- 未覆盖：播放器缓存、图片缩略图、页面恢复缓存尚未单独统计/清理；当前只保留系统临时缓存，
  页面明确说明。手动逐项删除入口也未提供，当前只有自动清理与“检查当前保留项”重试。
- 本地笔记索引没有单独的持久索引文件；清理正文后本地列表行消失，云端列表与
  `CloudNoteRepository.restore` 仍是读回入口。按需分段读取尚未实现，当前恢复会下载整份
  正文和材料。

## F09 交互与跨设备解决

- 现有实现：`NoteUploadConflictPanel` 显示冲突双方摘要，允许“保留服务器版本”或
  “保留本机固定版本”；`NoteUploadReconciler.promoteLocked` 用
  `expectedCurrentVersionId` 做显式选版 CAS，并保留另一完整版本。
- 未覆盖：Android 没有双版差异比较、逐段合并、复制离线文字或跨设备合并页面；现有
  交互只选择整版 current。冲突候选和本机原件在 `Conflict` 下始终保留。
- `BLOCKED`：已发布 `NoteMaterialUploadDto`、`NoteMaterialVersionDto`、
  `PromoteNoteMaterialVersionRequest` 没有 resolution receipt（resolvedBy/resolutionId/
  mergedFrom/resolvedAt 等）字段；服务端 `DescribeAsync` 只返回 phase/current/冲突。
  因此本端只能确认“本机显式 promote”的选版回执；另一设备完成选边/合并后，本端无法
  证明该候选的解决事实，`everConflicted && localResolutionEvidence == null` 永久保护。
  需要 API/Web 增加权威解决回执并刷新契约后再接入跨设备清理。

## 验证计划

- 单元/隔离：`NoteRetentionTest`（Robolectric）覆盖普通清理、完整冲突保护、另一个 current、
  过期摘要、修订变化、共享 Blob/录音、编辑/导出/账号切换占用、暂存失败重试、
  远端 current 无本机解决回执保护、旧候选之后登记 Blob 引用、最终闸门晚到占用、
  Blob 删除失败续清与编辑历史删除失败续清；`NoteRetentionStagingTest` 覆盖暂存回滚、
  已提交删除不恢复、同名双留和恢复与清理串行。
- 仪器：`NativeNoteUploadTest#uploadedVersionCleansLocalCopiesAndCloudVersionRemainsReadable`
  与 `NativeNoteUploadTest#completeConflictKeepsBothCopiesAndExplicitLocalResolutionCleansOnlyResolvedCandidate`；
  新增 `#lateBlobReferenceAtCleanupGateKeepsSharedMaterial`（真实隔离服务上传后，在旧候选
  之后登记共享 Blob 引用并逐块读回）、`#lateEditorHoldAtCleanupGateProtectsUntilManualRetry`
  （最终闸门登记占用后保留原件并由正式手动入口完成清理）与
  `#partialBlobDeletionStaysFailedAndManualEntryFinishes`（Blob 删除失败后保持 `Failed`
  与待删清单，手动入口只追加实际删除字节并完成），
  只在隔离 loopback Test API 作业运行；固定账号 `notes-qa-alice`，固定 API SHA
  `20edae19b56d86711a135655faf4f89dcfe9ed13`。
- 所有 Android 构建/测试只走 GitHub Actions；本机不运行 Gradle、AVD 或真机。
