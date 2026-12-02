# A04-04 Android 全文搜索命中定位

工单：`WO-A04-CLIENTS` 的 A04-04 接续切片。
基线：`2b827ab13e5c11934d7d1458f9364b9647f31363`。
契约快照：`contract/provenance.json` 固定的 `pim-api@11bbd7bc2456769891575ecc64ceb454189a8af9`。

## 契约口径

本仓生成类型只消费契约实际提供的字段：

- `SearchFieldLocation` 在本快照中只有 `field`、`label`、可空 `index`。客户端不读取或猜测未进入生成类型的新增字段。
- `body.index` 是完整块列表上的 1-based 序号，只有 `kind=markdown` 的块可以作为正文落点；照片、手写等中间块仍占序号。
- `summary`、`overview`、`tags` 来自当前材料快照 `note` JSON 的根字段；`tags` 同时兼容字符串数组和单个字符串。
- `transcript.index` 是 1-based ASR 片段序号；本机生成类型 `NoteAsrSegmentDto.index` 是 0-based，因此本机比对时减一。
- `image`、`handwriting` 的图片/手写材料身份、`record`/`analysis` 的派生版本身份以及当前版本身份，均不在本快照的 `SearchFieldLocation` 中，客户端不伪造。

以上正文序号与整理产物读取规则和现有服务端 `NoteSearchProvider`、Web `note-result-target` 的稳定消费一致。

## 已实现行为

- 搜索结果主定位字段优先 `title`，其次 `body`；`tags` 不再抢在正文前。其他字段保持既有稳定顺序，未知字段仍回退到首个服务端位置。
- 本机已有正文的结果直接按 `noteId + query + field + index` 打开编辑页。
- 仅存在于服务器的结果先走现有 `native-notes` 列表/当前版本/材料下载校验并恢复本机正文；恢复失败时提示错误，不打开空白编辑器。
- 标题命中选中总结页签并高亮头部标题节点；正文命中保持原文页签，滚动到服务端声明的块，显示边框、命中横幅和高亮词摘录。
- 原生阅读页提供真实的原文、总结、概览页签。`summary` 命中默认选中总结页签并高亮当前版本总结节点；`overview` 命中默认选中概览页签并高亮当前版本概览节点；`tags` 命中默认选中总结页签并只高亮头部命中的标签。页签切换走正式页面状态，不使用测试专用导航。
- 总结、概览、标签页面继续显示当前版本的实际摘录和来源提示；不伪造不存在的整理产物。
- 正文序号指向照片/手写/非 markdown 块，或当前正文已不含查询词时，显示“未找到/可能过期”，不把其他块当成命中。
- `transcript` 自动进入现有逐段转写入口。只选择本机同一笔记、同账号绑定的已有 ASR 任务；优先有服务器任务快照的记录，再取最近更新。不会自动创建收费任务，也不会在片段不含查询词时伪造高亮。
- 返回搜索面沿用现有搜索会话状态，保留关键词、笔记范围、匹配方式、排序、已加载页、结果行序和刚点击的命中；结果刷新变化时由返回焦点把原命中重新带回可视区域。

## 测试

- JVM：`app/src/test/java/com/pim/app/notes/NoteSearchLandingTest.kt`
  - 完整块序号与 markdown 限定；照片序号不误定位。
  - 标题、总结、概览、标签命中；非编辑区来源保持 `elsewhere`。
  - 多关键词、大小写不敏感、只高亮实际词、过期正文不给假高亮。
  - 转写任务按同篇、服务器快照、最近更新确定性选择。
- 仪器：`app/src/androidTest/java/com/pim/app/notes/A02A04AcceptanceRedTest.kt`
  - 从正式列表搜索入口打开混合块笔记的 `body.index=3`，核对第三块可见、命中词可见、第一块和标题无错误高亮。
  - 仅服务器结果先恢复正文，再打开 `body.index=2`；核对正文非空、命中块与摘录，并返回搜索面核对条件、结果和行位置。
- 仪器：`app/src/androidTest/java/com/pim/app/notes/A04SearchSourcesIsolatedAcceptanceTest.kt`
  - `summarySourceOpensSummaryTabAndRestoresSearchContext`：真实服务来源打开总结页签，使用长总结把命中放在末行，核对 `note-reading-summary-hit`、可见的 `note-search-excerpt-summary` 高亮和当前版本全文；返回后核对查询、范围、匹配、排序、已加载行序和结果再打开。
  - `overviewSourceOpensOverviewTabAndRestoresSearchContext`：真实服务来源打开概览页签，使用长概览把命中放在末行，核对 `note-reading-overview-hit`、可见的 `note-search-excerpt-overview` 高亮和当前版本全文；返回断言与总结页一致。
  - `tagsSourceOpensSummaryTabHighlightsHeaderTagsAndRestoresSearchContext`：标签来源选中总结页签，核对 `note-search-hit-tags` 包裹被命中标签；返回断言与总结页一致。
  - `titleSourceOpensSummaryTabHighlightsHeaderTitleAndRestoresSearchContext`：标题来源选中总结页签，核对 `note-search-hit-title` 实际显示命中标题；返回断言与总结页一致。
- 仪器：`app/src/androidTest/java/com/pim/app/notes/NoteAsrSourceSemanticsTest.kt`
  - 转写命中自动选中绑定任务，展示真实片段摘录。

按仓库规则，Android JVM/仪器测试不在本机执行，结果以 PR 的 GitHub Actions 为准。

## 剩余缺口

- 图片/手写识别文字的稳定材料卡片身份：等待上游工单 01 的权威导出与契约，不在本轮猜测字段。
- `record`/`analysis`：当前快照没有派生版本或任务定位字段，Android 只提示去现有整理入口，不自动打开或创建处理任务。
- 概览的正式图形呈现（H02）仍 `NOT-VERIFIED`；当前概览页签渲染当前版本 `overview` 文本与命中高亮。
- 转写定位只覆盖本机已有绑定任务；有效转写来源选取规则仍未由上游确定，且不会自动拉取或创建 ASR 任务。
- 冲突来源、待确认改动和当前版本身份不在本快照的命中位置中；内容已变化时按 `missing` 处理。
- 离线缓存与本地待同步搜索路径由另岗处理，本切片未改其业务路径。
