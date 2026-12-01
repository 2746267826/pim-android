# A02 / A04 已知 RED 清单与双通道报告

工单：`WO-A02-LIBRARY`、`WO-A04-CLIENTS`（公共事项 5，首批 Android 集成切片）。
清单：`src/client-android/qa/known-red/a02-a04-known-red.json`。
基线：`b19c37d3c4c991bdb52d3d51e889dcc9ca4f441d`（检出 `debde81efd71b1648003b1a421a681e952b51dd2`，树 `1c21a3f7ae0b80b00c7047d6a09b0095ed8aa4ad`），API 34 run `46557328134` / job `142335672421` / artifact `15444476797`。

## 为什么需要它

八条 A02/A04 断言对应尚未交付的用户可见行为，必须在 API 34 上继续真实执行并留下具名
XML；但它们的失败不能让 174 条已通过回归的判定失效，也不能反过来把新回归、装配故障
或提前通过吞掉。两个要求同时成立的唯一做法是：**按全限定类名 + 方法名逐条登记**，
稳定通道只排除清单内 `status=known-red` 的精确用例，报告通道只执行清单内用例，并由
判定器逐条对照「预期 / 实际首差 / 原工单」。

禁止的捷径：整类 / 整包排除、按注解排除、`continue-on-error`、中止套件、把失败改成
跳过、或用 `--tests` 之外的宽泛过滤。`scripts/ci/test-known-red-report.sh` 会解析真实
workflow 并拒绝这些形态。

## 基线证据（196 例）

| 项 | 值 |
| --- | --- |
| 受测提交 / 树 | `b19c37d3c4c991bdb52d3d51e889dcc9ca4f441d` / `1c21a3f7ae0b80b00c7047d6a09b0095ed8aa4ad`（CI 检出 `debde81e…`，同树） |
| Actions | run `46557328134`，API 34 job `142335672421`，artifact `15444476797` |
| 设备 | `emulator-5554 - API 34`（google_apis x86_64），`notAnnotation=com.pim.app.RequiresDevice` |
| 原始 XML | `docs/qa/evidence/a02-a04-known-red/TEST-api34-app-b19c37d3.xml`，sha256 `36359d08ad85a86a4b84e086e6f27d0c523bd6ff0972fccf43878564341d639a` |
| 计数 | 196 例：174 通过、8 失败、0 errors、14 跳过 |
| artifact digest | `sha256:4c3ee06769832c132f185c6e3bae636ba9e4b7e13a8f3a2d8c6441f2507000b9` |

旧稳定通道 `61a637db`（run `46516564677` / job `142193753342` / artifact `15425078218`）
的 app XML 为 193 例：173 通过、6 失败、0 errors、14 跳过。逐例比对结果：

- 六条 `A02A04AcceptanceRedTest` 失败的类名、方法名与首差消息**逐字一致**，
  没有新增或消失的旧用例状态；
- 196 − 193 = 3 恰好是 e139 新增的两条 `A02A04EditTimeAcceptanceRedTest` 失败
  和一例 `A02A04TimeFieldSerializationTest` 通过；
- 14 条 `assumeTrue` 跳过在两次运行中保持不变。

## 八条具名失败

| 编号 | 用例 | 工单 / 验收 | 预期 | 实际首差（测试实际到达的用户可见结果） |
| --- | --- | --- | --- | --- |
| A02-01-02-dual-time | `com.pim.app.notes.A02A04AcceptanceRedTest#libraryShowsCreatedAndEditedTimesAndBothSortChoices` | WO-A02-LIBRARY / A02-01、A02-02 | 行内同时标出创建与最后编辑时间，可切换两种排序 | 只有 `11月1日 09:00`，没有“创建/最后编辑”标签与排序入口 |
| A02-03-recording-duration | `…#libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause` | WO-A02-LIBRARY / A02-03 | 本篇累计 65 秒，暂停保持、恢复继续、同身份不重复 | 行内没有任何时长文本 |
| A02-04-recording-tri-state | `…#libraryKeepsNoRecordingDistinctFromUnreadableNote` | WO-A02-LIBRARY / A02-04 | “无录音”与读取失败、有时长、损坏四态可区分 | 纯文字笔记行没有“无录音”提示 |
| A02-05-06-row-status | `…#libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible` | WO-A02-LIBRARY / A02-05、A02-06 | 同步/异常在上、状态在下，录音中与异常并存 | 行内没有“本机文件写入失败”原因 |
| A10-01-02-in-place-retry | `…#libraryLoadFailureOffersInPlaceRetry` | WO-A02-LIBRARY / A10-01、A10-02 | 读取失败给出原因与就地“重试” | 只有“无法读取”，可点击文本为空 |
| A04-fulltext-entry | `…#libraryOpensFullTextSearchFromTheNoteList` | WO-A04-CLIENTS / A04-04、A04-12a | 列表提供“全文搜索”入口并进入真实搜索面 | 列表没有任何入口文字 |
| A02-02-e139-first-material-save | `com.pim.app.notes.A02A04EditTimeAcceptanceRedTest#libraryMarksFirstNoteMaterialSaveAsLastEditWithoutChangingCreation` | WO-A02-LIBRARY / A02-02（e139） | 首次材料保存推进“最后编辑”，创建时间不变 | 行内缺少“最后编辑”及其时间值 |
| A02-01-e139-unknown-edit-time | `…#libraryShowsUnknownEditTimeForLegacyNotesAndSortsByCreation` | WO-A02-LIBRARY / A02-01、A04-03（e139） | 未知编辑时间显示“编辑时间未知”，排序按创建时间回落 | 行内缺少“最后编辑”及“编辑时间未知” |

清单里每条还登记了 `failure_anchor`（失败消息必须包含的断言文本）和
`first_failure_line`。锚点是区分「预期业务失败」与「断言漂移 / 装配变化」的唯一依据；
缺锚点的失败一律按意外失败处理。

## 两个通道

### stable（正式回归，必须有牙）

`scripts/qa/known-red-filter.py --selector known-red --argument notClass` 生成
`类#方法,...`，workflow 把它作为
`-Pandroid.testInstrumentationRunnerArguments.notClass=` 传给 AndroidJUnitRunner。
runner 的 `RunnerArgs` 以 `#` 分隔类与方法，`removeTestMethod` 只移除该条用例；
清单外的 188 条仍按原样执行（174 通过 + 14 跳过）。`promoted` 不再出现在排除列表，
自动回到正式必过回归。

stable 的 Gradle 步骤保留真实退出码：任何未排除用例失败都会让步骤红。随后
`known-red-report.py --scope stable` 再核一次 XML：

- 清单内 `known-red` 缺席是预期；若出现在 stable XML 里，说明 `notClass` 没生效，
  立即判红（防止整类/宽泛过滤把别的用例也吞掉后仍然“变绿”）；
- 实际用例数必须等于「基线 196 − 清单内 known-red 数」；
- 清单外 failure/error、未登记跳过、`promoted` 未通过都判红。

### known-red-report（报告通道，仍真实执行）

独立 job 用 `--selector all --argument class` 生成 `class=类#方法,...`，在 API 34
模拟器上逐条执行清单内全部用例（含 `promoted`）。Gradle 预期返回非零（八条业务失败），
所以该步骤只记录 rc，不在这里判红；判定器按以下规则决定 job 成败：

| 实际结果 | 判定 |
| --- | --- |
| 清单内 `known-red` 失败且消息含登记锚点 | 预期业务失败（允许） |
| 清单内 `known-red` 失败但锚点不符 | 意外失败（断言漂移或装配变化），红 |
| 清单内 `known-red` 报 error | 装配故障，红 |
| 清单内 `known-red` 提前通过 | 已达标，必须改 `status=promoted` 迁回正式回归，红 |
| 清单内 `known-red` 跳过 / 未出现在 XML | 证据丢失，红 |
| 清单内 `promoted` 未通过 | 正式回归红灯 |
| 清单外 failure / error | 新增意外失败，红 |
| 清单外未登记跳过 | 静默放弃回归，红 |
| 实际条数少于应执行条数 | 覆盖率缩水，红 |
| 无 XML / 无 gradle rc / rc 与 XML 矛盾 | 判定不可信，fail-closed |

报告按「通过（正式回归）/ 预期业务失败 / 意外失败 / 跳过 / 未执行」分节列出，并保留
每条的原工单、验收编号、预期和实际首差。artifact
`known-red-report-<run_id>` 保存具名 XML、Markdown、JSON、gradle 日志和 rc。

## 迁回正式回归的步骤

1. 功能岗在原分支修好产品行为，让对应精确用例真实通过；
2. 把该条 `status` 从 `known-red` 改为 `promoted`，删除 `failure_anchor`，
   保留预期/首差作为历史说明；
3. stable 通道的下一次运行不再排除该条：它必须通过，否则 CI Gate 红；
4. 报告通道继续执行它，作为「已迁回」的交叉证据。

不允许直接删条目、改类名或把方法名改成通配；`test-known-red-report.sh` 会拒绝
只有类没有方法的登记。

## 与现有门禁的关系

- `CI Gate` 的必需 job 集合不变；`connected-android`（stable）仍由 `ci.yml` 调用，
  `android-instrumented.yml` 新增的 `known-red-report` 失败会通过 reusable workflow
  的结果让 `connected-android` 红，因此报告通道同样有牙。
- full / `run-instrumented` 报告通道保持原样（全部用例，`continue-on-error` 只在
  该 full 步骤上），不受本机制影响。
- 分支保护、ruleset、`master` 均未改动；本机制只落在非 `master` 分支的测试与报告。

## 本地如何核对（不跑 Gradle / 不启动 AVD）

Android 测试只允许在 CI 执行（见仓库 `AGENTS.md`）。本地可以离线验证判定器本身：

```sh
bash scripts/ci/test-known-red-report.sh
python3 scripts/qa/known-red-report.py \
  --inventory src/client-android/qa/known-red/a02-a04-known-red.json \
  --results docs/qa/evidence/a02-a04-known-red \
  --gradle-rc-file <写有 1 的 rc 文件> --scope suite --out /tmp/a02-a04-known-red.md
```

第二条命令对仓内基线 XML 重放判定，应得到 174 通过 / 8 预期业务失败 / 14 跳过 /
0 意外 / 0 未执行。

## 限制

- 本机制只组织测试与报告，不修产品断言；八条失败的产品修复仍归原岗与对应功能岗。
- 报告只证明「测试实际到达的用户可见结果」；首失败之后的路径（排序、读回、重开、
  真实路由与查询等）仍由各自工单继续取证。
- 八条 e139/A02 行为没有真实 API、真实旧版 APK 或受控 ASR 的执行证据；本清单不把
  合成夹具的结果外推成这些环境的结论。
