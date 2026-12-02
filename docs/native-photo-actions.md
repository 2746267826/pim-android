# 正文照片取证与操作（B05–B07）

本片对应确认包 `B07-图片块操作.md` 第 105 行起的用户最终确认，以及
`WO-B05-B06-MEDIA`、`WO-B07-IMAGE`。基线为 `master`
`de8ad403750a83d0f511b82e5c2d993d69c02d6b`。

## 拍照与相册（B05/B06）

- 正式原生笔记页的“插入”菜单保留“拍照”和“从相册选择”；相册入口改用
  `PickVisualMedia`（API 33+ 系统照片选择器，旧系统回退到系统文档选择器），不申请
  存储权限。系统相机继续使用一次性 `cache/note-camera/` 输出 URI。
- 启动采集前把正文插入锚点写入 `noBackupFilesDir/notes/.insertions/`，同时把笔记
  ID 和相机临时令牌放进 `SavedStateHandle`；照片选择器或相机返回时按保存的锚点拆分
  原 Markdown 块，不追加到另一篇或另一个光标位置。
- 取消（系统返回或空 URI）会清理锚点与相机暂存，不写占位图片。拍摄成功但导入失败时
  保留相机原件和失败暂存，不发布假图片块。
- 导入先限制 32 MB 并校验 JPEG/PNG/WebP 头、像素可解码，再原字节落盘并计算
  SHA-256；正文块使用新的块 ID，并保存 `assetId`、`mimeType`、`sha256`。重开笔记
  走同一 `note.json` 与同一原图文件，不以预览图替代原稿。
- 导入返回前先把正文块 checkpoint 到本机，再清理插入锚点和相机临时文件；系统相机/
  相册回调不会在正文尚未落盘时释放原件。真实进程终止后的回调恢复仍需真机证据。

## 图片操作（B07）

图片在正文中默认没有常驻操作栏。长按照片打开菜单：

- 查看大图：临时全屏层，可缩放；关闭后仍在原正文位置。
- 编辑图片：一次性编辑层，提供可整体移动、可拖四角的裁剪框和自由笔迹圈画。保存后
  正文显示派生图；原图文件和块上的原图 `assetId`/`sha256` 不变。
  裁剪四角与整框移动统一执行最小尺寸保护；保存校验或持久化失败时编辑层保持打开，
  保留当前裁剪、圈画和原图，恢复后可重试。
- 复制图片/剪切图片：先存入应用内照片剪贴板；在正文选定位置后，从“插入”菜单选择
  “粘贴照片”。粘贴生成新的正文块 ID，默认复用同一原图材料；剪切粘贴同时移除源块，
  一次更新内完成，因此可由整篇撤销历史一步退回。复制/剪切后必须重新选择正文位置：
  旧选区、失焦和文末回落只给提示，不执行粘贴，也不删除剪切源。
- 复制到剪贴板：把当前正文显示图（有编辑时为派生图）复制到系统剪贴板；系统未授权或
  剪贴板服务不可用时只报告状态，不改正文。
- 删除图片：先显示确认浮窗；确认后从正文移除块并保留原图文件，正文顶部提供“撤销删除”，
  仅在删除后没有其他正文修订时可用。
- 不做图片移动；需要换位置时使用复制、剪切和粘贴。

## 派生图数据与边界

`note.json` 的照片块可带可选 `edit`（schema-v1 增量，缺省即原图）：

```json
{
  "schemaVersion": 1,
  "crop": { "left": 0.0, "top": 0.0, "right": 1.0, "bottom": 1.0 },
  "strokes": [
    { "width": 0.008, "color": "#b8373c",
      "points": [ { "x": 0.2, "y": 0.3, "pressure": 1.0 } ] }
  ]
}
```

- 裁剪和圈画坐标相对 EXIF 转向后的原图归一化；未知字段原样保留。
- 派生 JPEG 写入 `notes/<noteId>/.derived/`，文件名包含编辑配方摘要，是可删除、可重建的
  显示缓存；原始 `assets/<assetId>.*` 从不改写。
- 材料版本、上传和文档导出仍按原图路径与 SHA-256 固定；完整导出保留原图，跨端恢复后
  由 `edit` 配方重建派生图。
- 图片 OCR、独立材料 `placement` 和“AI 使用派生图”的服务规则属于处理任务交付线，
  需要正式契约和服务实跑证据。本片只证明正文显示、原图保全和本机重开，不把派生图
  说成已经进入上传或 AI 处理。

## 与 #122 的重叠

本片审阅 #122 连续正文材料接线的基线为
`67f14251e54e2e4045695b47b2fe0e5c2f6e6c0a`。2026-12-02 该 PR 已前进到
`5a181d9ff789213880e96e08ef1b43a5aed7e4ac`；该 SHA 的 API 34 run `46740616155`
仍为 177 过、3 败、14 跳过，失败含
`NativeNotesDocumentTest.imageResultImportsRealBytesAtSavedAnchorAndFailedImageDoesNotAddBlock`
与 `crossMaterialReplacementUndoAndPersistedReadBackKeepBodyAndMaterialIdentity`。
因此合并顺序应为：先由 #122 修绿并合入，再 rebase 本片并复跑；本片不把当前逐块正文的
通过结果当作 #122 连续正文的验证。

只读试合（`git merge-tree --write-tree HEAD refs/remotes/origin/pr122`，未写入工作树）
在 `NativeNotesScreen.kt`、`NoteDocument.kt`、`NoteFileStore.kt` 有内容冲突；
`NativeNotesActivity.kt`、`NoteDocumentBlocks.kt`、`NoteEditorChrome.kt`、
`NoteRepository.kt`、`NoteFileStoreTest.kt` 可自动合并。合并时要重放：

- `NativeNotesScreen.kt` 的正文循环、插入 Dock 与照片撤销提示。
- 正文照片在 #122 中由 `engine.mjs` 的 `pimMaterial` 原子节点渲染，`main.mjs` 目前只有
  click → `post({type:'material', id})`；`pimMaterial` 为 `selectable:false`，需补
  `contextmenu`/长按事件，并在 Android 侧区分查看、编辑、复制、剪切、粘贴、删除。
- `NoteDocumentEditor.kt` 的两处 `PhotoBlockView`（源码回退与材料 sheet）目前只读；
  合并后按场景复用本片的 `PhotoBlockItem`/`photoDisplayFile`，材料 sheet 至少要能进入
  大图与编辑。
- `engine.mjs` 的 `pimMaterial` 只保留 `materialId/kind/label/issue`，不携带编辑配方；
  派生图仍由 Android 按原图 + `edit` 重建，不写入文档协议。

## 验证边界

- 确认包原件：`PIM功能确认-最终交付-20261122.zip` 的 SHA-256 为
  `b488a01e6f317a2735f387a918787204791fb32a38ad9ce064a07166f4b8a864`；
  B07 演示原图 `03-Demo/线程可视化/b07-photo.jpg` 的 SHA-256 为
  `11731cc6c1e39fc2c9b93d9dd4605ba95a067325c9e239d39b583d6600f9e633`。
  该原图只作为确认材料，不进入生产数据或测试上传；Android 测试使用合成 PNG，
  不把演示图当作相机或相册实拍证据。
- API 34 隔离模拟器：合成 PNG 的接收、原字节、块身份、保存重开、派生图重建、失败保留，
  以及长按菜单、大图关闭、裁剪/圈画、删除撤销、复制/剪切/粘贴的 Compose 连接测试。
- 真机：系统相机、系统照片选择器、真实相册授权与厂商行为仍需获准设备补证；本机不启动
  模拟器、不跑 Gradle、不接触生产数据。
- 隔离 Test API：契约固定包与原件摘要比对在服务可用时另行执行；本片不修改契约。
