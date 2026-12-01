# A02/A04 已知 RED 报告 — PASS

> 本报告由 `scripts/qa/known-red-report.py` 依据实际执行的 app XML 与仓内清单生成；清单内 `known-red` 只按全限定类名 + 方法名 + 登记锚点豁免，其余一律按正式回归判定。

| 项 | 值 |
| --- | --- |
| 判定 | **PASS** |
| 判定范围 | 清单内用例（报告通道） |
| 清单 | `src/client-android/qa/known-red/a02-a04-known-red.json`（sha256 `8505ac137a8ea843c1f77d1b2b5d8551dd6c4442c6f34be6f26d363b1caab27f`） |
| 基线（清单登记） | `b19c37d3c4c991bdb52d3d51e889dcc9ca4f441d`（检出 `debde81efd71b1648003b1a421a681e952b51dd2`，树 `1c21a3f7ae0b80b00c7047d6a09b0095ed8aa4ad`） |
| 基线作业 | run `46557328134` / job `142335672421` / artifact `15444476797` |
| 集成基线（#118） | `2038d7395e3fe48392049bc97c5de897f11d9bb4`（检出 `82ff0f3932557344aff59fb7ba8341a8fbe6314e`，树 `174c818c9cf7f6b79532e2af78ec4b135a7b2080`） |
| 集成基线作业 | run `46581463082` / job `142418626711` / artifact `15456270814` |
| 本轮提交 | `b402cf58e89776f7e6152cabb57172257a9038d6` |
| 本轮树 | `4a5e50c565110921eb7496f5060625e3b3d1552c` |
| 本轮 run | `46590477612` |
| 本轮 job | `known-red-report` |
| 本轮 artifact | `known-red-report-46590477612` |
| 本轮 ref | `codex-linux/a02-red-report` |
| 本轮事件 | `workflow_dispatch` |
| 设备与过滤 | `emulator-5554 - API 34 (google_apis x86_64)`；`notAnnotation=com.pim.app.RequiresDevice`；报告通道使用 `class=` 逐条执行清单内 8 条用例 |
| XML | `TEST-emulator-5554 - 14-_app-.xml`（sha256 `062dbcbd755ed48906c190c7c996035ad01514ad6394551d253289bf771f5cda`） |
| gradle rc | `1` |

| 分类 | 数量 |
| --- | --- |
| 正式回归通过 | 3 |
| 预期业务失败（清单内） | 5 / 8 |
| 意外失败 / 装配故障 | 0 |
| 跳过 | 0 |
| 未执行（清单内缺失） | 0 |
| 实际用例总数 | 8（应执行清单 8，stable 基线 196） |

## 意外失败

无。

## 预期业务失败

| 编号 | 用例 | 工单 / 验收 | 预期 | 实际（首差） |
| --- | --- | --- | --- | --- |
| A02-04-recording-tri-state | `com.pim.app.notes.A02A04AcceptanceRedTest#libraryKeepsNoRecordingDistinctFromUnreadableNote` | WO-A02-LIBRARY / A02-04 | 确认没有录音的笔记保留“无录音”提示，并与录音读取失败、已有实际时长、笔记文件损坏四种状态可区分。 | java.lang.AssertionError: 已有录音的笔记应显示实际时长 90 秒：[] |
| A02-05-06-row-status | `com.pim.app.notes.A02A04AcceptanceRedTest#libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible` | WO-A02-LIBRARY / A02-05 / A02-06（A02-07 同步来源仍 BLOCKED） | 同一行右侧两行：同步信息/异常在上、状态标签在下，两者右对齐并位于左侧时间区右侧；录音中与异常并存。 | java.lang.AssertionError: 该笔记行内应显示异常原因（本机文件写入失败），实际可见文本：[同步异常的录音笔记, 保存失败后的正文。, 创建 11月16日 08:00, 最后编辑 12月1日 06:34, 正在录音 00:00:02] |
| A10-01-02-in-place-retry | `com.pim.app.notes.A02A04AcceptanceRedTest#libraryLoadFailureOffersInPlaceRetry` | WO-A02-LIBRARY / A10-01 / A10-02（A10 L45–51、L123–127） | 读取失败显示具体原因并提供就地“重试”，成功重读与失败态可区分；不得只提示“重新打开页面”。 | java.lang.AssertionError: 读取失败应提供就地“重试”入口，页面级“重新打开页面”不算；实际可点击文本：[] |
| A04-fulltext-entry | `com.pim.app.notes.A02A04AcceptanceRedTest#libraryOpensFullTextSearchFromTheNoteList` | WO-A04-CLIENTS / A04-04 / A04-12a（列表进入全文搜索的入口切片） | 笔记列表提供“全文搜索”入口，进入真实搜索面并可切换“全部包含/任一包含”。 | java.lang.AssertionError: 笔记列表应提供“全文搜索”入口；实际可点击文本：[] |
| A02-01-e139-unknown-edit-time | `com.pim.app.notes.A02A04EditTimeAcceptanceRedTest#libraryShowsUnknownEditTimeForLegacyNotesAndSortsByCreation` | WO-A02-LIBRARY / A02-01 / A04-03（e139 旧记录未知与混排） | 编辑时间不可知的旧笔记显示“编辑时间未知”；最近编辑排序按创建时间回落，最近创建仍按创建时间；读回与重开保持。 | java.lang.AssertionError: 最近编辑：甲二（按创建时间回落）应在甲三上方（上=272.0 下=158.0） |

## 通过（正式回归）

- 本报告通道按 `class=` 逐条执行清单，通过 3 例（仅 `promoted` 项在此计为正式回归通过）。

## 跳过

无。

## 未执行

无。清单内用例全部在本轮实际执行。

## 口径

- 清单内未交付场景仍真实执行并留具名 XML；豁免范围是“类名 + 方法名 + 登记锚点”，不是类、包或注解。
- 清单外任何 failure/error、未登记跳过、清单内锚点漂移、清单内用例缺失或提前通过，都会让判定为 FAIL，`CI Gate` 随之变红。
- 已知项修好后须把该条的 `status` 改为 `promoted`：过滤不再豁免，该用例回到正式必过回归。
