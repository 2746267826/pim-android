# A02 / A04 首批 Android：列表与全文搜索入口

工单：`WO-A02-LIBRARY`、`WO-A04-CLIENTS`（首批 Android 集成切片）。
基线：`de8ad403750a83d0f511b82e5c2d993d69c02d6b`（`origin/master`）。
分支：`codex-linux/a02-a04-android-first-wave`；PR #118。

## 基线取证

- 契约快照 `contract/openapi.json` 与上游 `pim-api@222ae27bead4f1758ecd5a32564a0ac1c272906a` 逐字节一致：1,375,175 B，sha256 `ac6a77a8c343a29ee5df93f197c1ba5f2c4753c361259043cd4c459a8a4b1d27`。
- `scripts/ci/check-contract-kotlin.sh` 逐字节通过（生成物与快照一致）。
- 契约已有字段可直接支撑 A02 列表：`NativeNoteSummaryDto` 含 `createdAt`、`lastModifiedAt`、`audio.totalDurationMilliseconds`、`processing.{state,transcriptionState,organizationState,uploadPhase,uploadCreatedAt}`。
- 契约已有 A04 检索面：`GET /api/v1/search`（`q`/`scope`/`match`/`sort`/`page`/`pageSize`），笔记域经 `groups[domain=note]` 返回，`SearchResult` 含 `matchedFields`、`fieldLocations{field,label,index}`、`snippet`、`sourceState`、`updatedAt`、`createdAt`。
- 当前 Android 消费缺口：`ApiService.search` 只发 `q`/`type`；笔记域结果未映射到列表；`NativeNoteSummaryDto` 新字段未被 `NoteLibraryScreen` 读取（列表仍用本地 `NoteEntry`）。

## RED（先失败的业务断言）

测试：`app/src/androidTest/java/com/pim/app/notes/A02A04AcceptanceRedTest.kt`（6 例）。
执行：GitHub Actions run `46486735173`，job `Connected tests (stable) / Connected tests (API 34)` = `142088275469`，head `f47b78cc16fa0fabd23a5447a52e7bf6be9c32cb`。
环境：ubuntu-26.04 runner，AVD `emulator-5554 - API 34`（google_apis x86_64），`notAnnotation=com.pim.app.RequiresDevice`（stable 通道）。
结果：app 测试 XML（`TEST-emulator-5554 - 14-_app-.xml`）为 `tests=193 / failures=6 / errors=0 / skipped=14`，即 173 通过、6 失败、14 跳过、0 errors；runner 汇总的 `Finished 207 tests` 是「193 执行 + 14 跳过」的 runner 口径，不能替代 XML 用例清单计数。失败全部来自本组 6 例，属业务断言失败，不是编译、缺依赖或环境错误（同 job 已进入 `> Task :app:connectedDebugAndroidTest` 并跑完整套）。
工件：`instrumented-test-reports-46486735173`，artifact id `15410903256`，GitHub 记录大小 1,459,926 B，`digest sha256:b41ca221bbb74b8fa186d786d5019b2b164eba2f60a634699e58a398c7bcbaeb`。

| 测试名 | 预期（原文） | 实际失败原因 |
|---|---|---|
| `libraryShowsCreatedAndEditedTimesAndBothSortChoices` | 双时间 + 排序可选（A02 L19/L96） | 找不到 `notes-sort-recent-edited` |
| `libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause` | 45+20=1:05:00 且暂停保持（A02 L21/L112） | 找不到 `note-duration-<id>` |
| `libraryKeepsNoRecordingDistinctFromUnreadableNote` | 无录音≠损坏（A02 L22/L130） | 找不到 `note-duration-<id>` |
| `libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible` | 同步行在上、状态行在下（A02 L24/L26/L146） | 找不到 `note-sync-line-<id>` |
| `libraryLoadFailureOffersInPlaceRetry` | 首读失败就地重试（A10 L43–51） | 找不到 `notes-load-retry` |
| `libraryOpensFullTextSearchFromTheNoteList` | 列表→全文搜索（A04 L761） | 找不到 `notes-fulltext-open`（XML 中的第 6 个失败用例名即此名，不是 `fileProviderShareAndStorageFailureAreNonDestructive`） |

原始输出（节选）：

```
com.pim.app.notes.A02A04AcceptanceRedTest > libraryOpensFullTextSearchFromTheNoteList[emulator-5554 - 14] FAILED
	java.lang.AssertionError: Failed to perform isDisplayed check.
	Reason: Expected exactly '1' node but could not find any node that satisfies: (TestTag = 'notes-fulltext-open')
...
emulator-5554 - 14 Tests 191/193 completed. (14 skipped) (6 failed)
Finished 207 tests on emulator-5554 - 14
Tests on emulator-5554 - 14 failed: There was 6 failure(s).
```

同一 head 的 `Contract freshness`（job `142088274845`）与 `Contract codegen freshness`（job `142088274739`）均 success；`build-android / build` 在本记录落盘时仍在运行，不能据此记构建通过。

`3ad40bbf23a597954d29494154d9aa90caecf5e0` 是仅改本文档的提交，对它的 Android Instrumented Tests run `46489183960` 为 skipped；CI run `46489184298` 是另一条运行，不能把 `f47b78c` 的 RED 结果写成 `3ad40bb` 的结果。

## 待独立裁决 / 未覆盖

- 六条断言需独立复审（`ctx_c7e80c5795e8`，v2 口径）通过后，才按支持的用例转绿。
- 数据条件：RedTest 用的是合成笔记与合成录音会话，不代表真实隔离 API 的双账号样例；真实甲乙隔离样例、来源定位、分页失败重试等归后续切片与 Q08 原工单。
- A04 六类内容、图片/手写定位、失败日志关联均尚未在 Android 侧取证。
