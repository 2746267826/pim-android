# A04-06 Android 联网 / 离线缓存 / 待同步正文

工单：`WO-A04-CLIENTS`，PR #118 的 A04-06 补缺。
基线：`2b827ab13e5c11934d7d1458f9364b9647f31363`（独立工作树 `a04-search-cache-offline`）。
验收依据：`acceptance-v2.md` §5 A04-06、A04 原文 L365、L427、L754；Q08 L177、L199。

## 1. 盘上数据能证明什么

| 位置 | 内容 | owner/server 证明 |
| --- | --- | --- |
| `noBackupFilesDir/notes/<noteId>/note.json` | 标题、正文块、创建/最后编辑时间、修订号 | **没有** owner/server 字段；仅凭 `noteId` 不能判断归属 |
| `noBackupFilesDir/note-uploads/<jobId>.json` | `NoteUploadJob`：`serverIdentity`、`ownerId`、`noteId`、`versionId`、`revision`、`phase`、输入/清单摘要 | 有；同一 `noteId` 出现多个不同绑定则视为歧义，失败关闭 |
| `noBackupFilesDir/note-material-versions/<versionId>/input.json` | 冻结正文快照 | 自身没有 owner/server；通过 `NoteUploadJob.versionId` 关联后才可信任 |
| `noBackupFilesDir/note-search-bindings/<noteId>.json`（本轮新增） | 仅 `serverIdentity`、`ownerId`、`syncedRevision` | 有；云端恢复和登录态新建时写入，不含正文/令牌 |
| `noBackupFilesDir/cloud-recording-archives/<noteId>/` | 录音归档 | 不参与正文搜索 |

结论：离线搜索不能直接遍历 `notes/`。本轮只接纳以下两类缓存：

1. 显式绑定标记匹配当前规范化服务器地址和账号；
2. 没有标记时，该 `noteId` 的所有上传任务恰好只有一个不同的 owner/server 绑定，且等于当前目标。

未绑定、损坏标记、同一 `noteId` 多账号任务、以及显式标记与上传任务互相矛盾的数据都不会进入任何账号的结果。这样不会因为本机 `noteId` 相同而把甲账号正文带进乙账号。

**升级边界**：本功能之前已经存在于本机的副本没有 owner/server 证明，离线搜索不会展示，直到重新从云端恢复或产生带绑定的上传任务。导入的文档包和未绑定旧稿同理；它们不会因为当前登录了某个账号就被猜测归属。

## 2. 行为

- **联网**：保留既有 `GET /api/v1/search` 笔记域查询；每页返回后叠加当前设备待同步的标题/正文，本机补录只进第一页。
- **断网**：不请求服务器，只从当前账号/服务器的已证明缓存中匹配标题与正文，并显示固定提示 `已断网 · 仅搜索本机缓存`。
- **服务器不可达但系统仍报联网**：请求失败为网络类错误时回落到本机缓存，提示 `无法连接服务器 · 仅搜索本机缓存`，不把 503/业务错误伪装成离线。
- **待同步正文**：以 `NoteRepository` 当前文档为准；若正文文件缺失，才使用最新可读冻结快照。被改写掉的旧词不再命中，新词参与匹配；结果标记 `正在同步`。
- **同步完成**：只有当前修订确有服务器版本确认（上传回执或恢复标记）时，命中才从 `正在同步` 改为 `已同步`；旧失败任务不会覆盖更新版本的已上传状态。是否立即由服务器索引到新文字仍属 API 侧契约/索引刷新范围。
- **冲突身份**：`Conflict` 上传任务单独标为 `冲突待确认`，不进入 `正在同步`，也不会被改成 `已同步`；旧修订的冲突不覆盖设备上更新后的当前稿。冲突处理、归组和直达流程仍属 A04-07。
- **分页界限**：本地待同步叠加不重算服务端 `totalPages`。首屏剔除旧正文命中后仍保留服务端续页；加载续页时同样过滤被本机当前稿替换的旧正文命中，并按 `noteId` 去重。
- **字段范围**：本机标题/正文匹配接受 `localFields` 选择；`noteFields` 尚未进入仓内契约，默认只匹配标题和正文，接入后调用点只需传入选中的 title/body，未选字段不参与本机匹配。
- **身份切换**：沿用 `TokenManager.sessionIdentityChanges` 和 `NotesViewModel` 的查询代次；切换时取消任务、清空结果、丢弃迟到响应。缓存读取前后再次校验目标，防止旧结果落到新账号。
- **排序**：本机结果复用三种排序语义；`最近编辑` 使用 `lastEditedAtMillis`，缺失时回落到创建时间；`最近创建` 使用创建时间。

## 3. 代码落点

- `NoteSearchBindingStore.kt`：显式 owner/server + `syncedRevision` 标记，原子写入，损坏时失败关闭。
- `NoteLocalSearchRepository.kt`：扫描当前身份的已证明正文缓存和冻结快照，计算待同步状态。
- `NoteLocalSearch.kt`：纯标题/正文分词、全部/任一包含、短摘录、字段位置、三种排序，以及联网结果的待同步叠加规则。
- `NotesViewModel.kt`：联网/离线分流、网络失败回落、待同步叠加、同步完成状态更新、身份切换隔离。
- `CloudNoteRepository.kt`：恢复云端笔记后写入归属标记。
- `NoteFullTextSearchSection.kt`：离线固定提示、缓存范围说明、`正在同步` / `已同步` 标记。

## 4. 验证

不运行本机 Gradle/AVD；全部 Android 测试走既有 GitHub Actions。

已新增：

- `NoteSearchOfflineCacheTest`：当前身份缓存、未绑定/歧义/标记冲突排除、待同步正文替换、旧失败任务不误标、冻结快照、联网叠加、同步后状态更新、冲突身份、分页界限与续页过滤去重、字段范围。
- `NoteSearchBindingStoreTest`：绑定/同步修订持久化、跨账号拒绝、损坏失败关闭。
- `NoteSearchLateResponseTest`：账号切换后迟到响应丢弃、目标代次变化。
- `A04OfflineSearchUiTest`：`已断网 · 仅搜索本机缓存` 与 `正在同步` 的用户可见文案。

### 实际运行

- 2026-12-01 CI run `46665245279`（head `1e0ceea8ef747d6beffcf1bfb72026f903fc2c1f`）：`resolve-version`、`Contract freshness`、`Contract codegen freshness`、`build-android`、`build-shell-android`、`connected-android` 和 `CI Gate` 均为 success；`release` 非本次范围，状态 skipped。
- `build-android` job `142705428727`：`:app:testDebugUnitTest` task success。该 job 不上传逐例 XML，业务对照以测试源码和 task 结果为准。
- `connected-android` job `142705430241`：artifact `instrumented-test-reports-46665245279`（id `15498775457`，ZIP SHA-256 `a5d5905cb2b81bc6501139f9675777c504b7d61ee343c2e88fa16b8db8ea8a5d`）。原始 XML `TEST-emulator-5554 - 14-_app-.xml`（SHA-256 `2acc5a671cb1f66d0c019bf3ccbee784cd1f0c119cd34512b46f389f3f0ed81a`）为 `tests=206 / failures=0 / errors=0 / skipped=14 / time=242.085`。
- XML 具名通过：`A04OfflineSearchUiTest.offlineStateShowsExactBannerAndPendingSyncBadge`（0.59 s）、`A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList`（5.788 s）、`A02A04AcceptanceRedTest.libraryClearsSearchResultsWhenTheAccountChanges`（2.95 s）、`A02A04AcceptanceRedTest.libraryFullTextSearchKeepsWordAcrossSortsPagesAndBack`（5.013 s）。
- 失败对照：`46659641694`（`400af41`）中 `NoteSearchLateResponseTest.lateResponseAfterOwnerSwitchIsDiscardedInsteadOfReturnedForTheNewOwner` 因测试子协程把预期异常抛到父作用域而失败；`A02A04AcceptanceRedTest.libraryOpensFullTextSearchFromTheNoteList` 因身份切换关闭搜索面板找不到查询框而失败。两处在 `1e0ceea` 分别改为 SupervisorJob 隔离和“清空结果但保留面板”，并在上表绿色 run 中复验。

## 5. 边界与依赖

- 本机缓存目前只有标题和 markdown 正文；转写、总结、概览、标签、图片/手写识别文字没有本机持久缓存，离线不参与。其检索范围/分类契约仍依赖 A04-01/A04-02 的上游契约与 QA。
- 本地叠加只改显示行与状态，不改服务端分页边界；续页旧正文过滤和按 `noteId` 去重已覆盖，稳定排序键与偏移漂移仍归 A04-10。
- `正在同步` 只覆盖客户端可证明的待同步稿；冲突身份已单列，但冲突归组、复制/稍后/确认云端等完整流程仍按 A04-07。
- 同步完成后的服务器索引即时性仍依赖 API 搜索索引刷新；客户端先保留命中并更新状态，避免短暂消失。
- `noteFields` 尚未在 `contract/openapi.json` 导出，本轮未新增或消费该 API 参数；本机匹配已按字段范围参数化，联调时由调用点传入选中的 title/body。
- 本功能不新增 API 参数、不修改契约、不修改工作流或 CI 门禁；未消费尚未导出的 API 工单 01 参数。
