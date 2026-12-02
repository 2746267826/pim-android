# B05–B07 正文照片隔离读回与返修报告

本报告对应 PR #126 的非草稿基线
`a45c775000e619c45da2b1a3914c58587481c79c`，在独立取证分支
`codex-linux/b05-b07-photo-forensics` 上完成。固定隔离 API 为
`20edae19b56d86711a135655faf4f89dcfe9ed13`；Android 与 harness 使用同一
Android 分支提交。所有数据来自隔离 Test API 的合成账号 `notes-qa-alice` 与合成
PNG，不接触 `pim_prod`。

## 状态

首轮 `320eaa5` 的两例 180 秒超时已定位为固定 API 拒绝同源多块材料，而不是正式入口
未提交或上传未完成。取证用例已拆为单照片正例（插入、编辑、上传、读回、云端重建）与
同源复制负例（本地身份成立、正式上传被固定契约拒绝）；最终同 SHA 的 Actions run、
job、artifact、XML 与原件摘要记入独立交付报告，仓库不提交生成产物。

## 覆盖

- 正式笔记编辑页的导入回调插入合成图片，正式照片编辑（裁剪 + 圈画），单照片结束与上传。
- 正式结束与上传入口，`/current`、固定材料包、服务原图下载、文档包与材料包导出。
- 正式云端读回入口恢复同篇，核正文块、原图、配方与本地派生图重建。
- 同源复制保留独立块 ID、同一 `assetId`、`sha256` 与 edit 配方；固定 API 的正式上传
  以 HTTP 400 / code 40001 拒绝该材料版本，负例保留请求状态与服务端原因。
- 固定 API 的 AI 处理输入快照与覆盖计划；当前实际输入是原图，未应用 edit 配方。
- B07 返修：复制/剪切后的显式正文落点、撤销历史与原材料身份；裁剪四角、整框移动、
  最小裁剪、保存失败草稿保留与重试。

## B07 返修

### 粘贴落点

- `PhotoClipboardEntry` 的复制/剪切入口会清除旧选区；粘贴只接受复制后重新选择的
  Markdown 落点。无新选区、旧选区、失焦与文末回落均不改变正文，也不删除剪切源。
- 有效落点才执行同源复制或剪切移动；新块分配独立 `id`，`assetId`、`sha256` 与
  edit 配方保持不变。用例同时检查撤销历史恢复到操作前。

### 裁剪边界与保存失败

- 控件在四角/整框拖动后统一执行最小尺寸保护，修掉 `1f - (1f - 0.02f)` 的单精度
  结果 `0.01999998` 无法通过 `PhotoCrop.validate` 的边界。
- 保存前先在编辑层校验配方；渲染或持久化失败时不关闭编辑层，保留裁剪、圈画和
  原图。恢复原文件后可重试，成功后读回原图摘要、派生配方与派生图。

## B05/B06 持久边界

`NoteRepository.insertPhoto` 在返回前调用 `checkpoint`，确保正文照片块先落盘，
相机/相册回调随后才清理锚点令牌和临时原文件。具名用例检查导入返回时
`savedRevisions` 已等于当前 revision。真实进程在系统取图回调前被结束、授权与跨进程
恢复仍为 `NOT-VERIFIED`，需获准真机原件。

## 固定 API 缺口（B07 L113）

### 云端列表 `lastModifiedAt` 空值

固定 API `20edae19` 的 `NativeNoteSummaryDto.LastModifiedAt` 是
`DateTimeOffset?`，其快照契约也未把该字段列入 `required`；隔离列表响应因此会返回
`lastModifiedAt:null`。Android 仓的已发布契约（`11bbd7bc`）与生成的
`NativeNoteSummaryDto.lastModifiedAt: String` 要求非空，`CloudNoteRepository.refresh()`
在反序列化时会抛异常并显示“云端笔记暂时无法读取”，即使宿主已返回 HTTP 200。

本轮不修改生产 DTO 或已发布契约。隔离宿主在转发列表响应前保留原始 body 到
`nativeNoteReads[].rawBody`，并把 `lastModifiedAt` 补齐为 `createdAt`，同时为缺失的
`audio` / `processing` 必填字段提供合成默认值。具名用例
`fixedApiListNullLastModifiedAtIsRejectedByGeneratedDto` 直接反序列化原始 body，
断言生成的 DTO 拒绝 `null`，再验证补齐后的列表可被生产 `ApiService` 读回；真实 API
`20edae19` 的该空值仍为 `BLOCKED`，需 API 侧按已发布契约发布非空字段。

### 同源多块材料

固定 API `20edae19` 的 `NoteMaterialManifestValidator` 以
`assets/<assetId>.<ext>` 作为材料路径主键。第二个使用同一 `assetId` 的 photo 块会触发
“原稿包含重复附件路径”（HTTP 400，code 40001），整个 `POST /api/v1/native-notes/versions`
在分片上传前被拒绝。因而“同源复制到第二个正文位置后一次上传并读回两个块”在当前正式
契约下为 `BLOCKED`；客户端没有伪造第二个 `assetId`，也没有改正式契约。隔离宿主记录
`begin-upload-rejected` 状态与响应体，负例断言 `receivedParts=0`、`completedCalls=0`。

### AI 派生图输入

固定 API `20edae19` 的 `NoteDerivedSnapshotBuilder` 对 `photo` 块只按
`assets/<assetId>.<ext>` 生成一个图片来源，不读取照片 `edit` 配方；同一 `assetId`
的两个正文块在 `imageBlocks` 字典中只保留一个 `blockId`。因此 AI 实际处理输入是
原图，不是正文当前显示的派生图，也不能按块区分两份同源照片。该行为由隔离宿主
`/__qa/derived-input` 实跑留证；客户端未伪造派生图来源字段。需要后端权威发布
派生图/块级图片来源契约后才能改接。

## 未验证范围

- 系统相机 `TakePicture`、系统相册 `PickVisualMedia`、运行时授权与真实取消。
- 获准真机上的触控、中文 IME、触笔与跨应用系统剪贴板。
- 真实进程在 B05/B06 checkpoint 前结束后的跨进程恢复。
- #122 连续正文编辑器上的照片选区与落点，需两条差量集成后复跑。
- B07 L113 派生图供 AI、A04 图片搜索与材料 `placement` 的服务规则。

## 原件

- 首轮行为失败 run `46781330686`（`885d3af`）：8 例中 4 例失败，集中在照片复制粘贴及
  撤销等待；XML 为 `TEST-emulator-5554 - 14-_app-.xml`，SHA-256
  `6a12b8d53778feb6e9fa072afd0cdc4a06180ae36e8e529aa2ab511cbfb948bb`。
- 首失败 run `46787556453`（`320eaa5`）：8 例中 2 例在
  `uploadEditedCopiedPhoto` 的 `Uploaded` 等待处 180 秒超时；XML 为
  `TEST-emulator-5554 - 14-_app-.xml`，SHA-256
  `9742e8f91f3d6c717e607b1f628ac1a95bc335adb5094ba88b7b2a5923b00491`。
  该轮宿主没有请求事件日志，根因由固定 API 校验器源码与后续负例实跑确认。
- 首失败 run `46777269119`（`5e8b898`）：`qaEvent` 使用已废弃的
  `response.code()`，AndroidTest 编译失败，产物无 XML；失败日志 SHA-256
  `e20ec21ab787aa08949cfe23d7001112b6ee1ea04c60783e23e28113e70fcd27`。
- 更早失败 run `46771185452`、`46774081888` 仅记录 Retrofit 响应属性/方法调用
  编译错误，不作为行为证据。
