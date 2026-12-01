# A02/A04 已知 RED 报告 — FAIL

> 本报告由 `scripts/qa/known-red-report.py` 依据实际执行的 app XML 与仓内清单生成；清单内 `known-red` 只按全限定类名 + 方法名 + 登记锚点豁免，其余一律按正式回归判定。

| 项 | 值 |
| --- | --- |
| 判定 | **FAIL** |
| 判定范围 | stable 通道（已知 RED 已按清单逐条排除） |
| 清单 | `src/client-android/qa/known-red/a02-a04-known-red.json`（sha256 `8505ac137a8ea843c1f77d1b2b5d8551dd6c4442c6f34be6f26d363b1caab27f`） |
| 基线（清单登记） | `b19c37d3c4c991bdb52d3d51e889dcc9ca4f441d`（检出 `debde81efd71b1648003b1a421a681e952b51dd2`，树 `1c21a3f7ae0b80b00c7047d6a09b0095ed8aa4ad`） |
| 基线作业 | run `46557328134` / job `142335672421` / artifact `15444476797` |
| 集成基线（#118） | `2038d7395e3fe48392049bc97c5de897f11d9bb4`（检出 `82ff0f3932557344aff59fb7ba8341a8fbe6314e`，树 `174c818c9cf7f6b79532e2af78ec4b135a7b2080`） |
| 集成基线作业 | run `46581463082` / job `142418626711` / artifact `15456270814` |
| 本轮提交 | `b402cf58e89776f7e6152cabb57172257a9038d6` |
| 本轮树 | `4a5e50c565110921eb7496f5060625e3b3d1552c` |
| 本轮 run | `46590477612` |
| 本轮 job | `connected` |
| 本轮 artifact | `instrumented-test-reports-46590477612` |
| 本轮 ref | `codex-linux/a02-red-report` |
| 本轮事件 | `workflow_dispatch` |
| 设备与过滤 | `emulator-5554 - API 34 (google_apis x86_64)`；`notAnnotation=com.pim.app.RequiresDevice`；stable 通道使用 `notClass=` 逐条排除清单内 `known-red` 用例（不含 `promoted`） |
| XML | `TEST-emulator-5554 - 14-_app-.xml`（sha256 `e2641916fc98fedfde2f61e3f3d8a47036271706ea0a3e00488f027b4e68982f`） |
| gradle rc | `1` |

| 分类 | 数量 |
| --- | --- |
| 正式回归通过 | 180 |
| 预期业务失败（清单内） | 0 / 8 |
| 意外失败 / 装配故障 | 1 |
| 跳过 | 14 |
| 未执行（清单内缺失） | 0 |
| 实际用例总数 | 195（stable 应执行 195 = 集成基线 200 − 清单内 known-red） |

## 门禁阻塞项

- `com.pim.app.notes.A02A04TimeFieldSerializationTest#bodyEditAndRecordingUploadKeepSeparateClocksInObservedFields` — 清单外用例 failure，不得按忽略/整类排除吞掉

## 意外失败

| 用例 | 类别 | 实际首行 |
| --- | --- | --- |
| `com.pim.app.notes.A02A04TimeFieldSerializationTest#bodyEditAndRecordingUploadKeepSeparateClocksInObservedFields` | 新增意外失败（清单外用例） | java.lang.AssertionError: 编辑后 note.json 仍不应出现新的时间字段 expected:<[createdAtMillis]> but was:<[createdAtMillis, lastEditedAtMillis]> |

## 预期业务失败

无（清单内用例没有一条以登记锚点失败，需确认清单是否过期）。

## 通过（正式回归）

- stable 通道通过 180 例、跳过 14 例；清单内 5 条 known-red 按 `notClass=` 精确排除，不计入本通道。

## 跳过

| 用例 | 登记 | 原因 |
| --- | --- | --- |
| `com.pim.app.location.liveupdate.LocationLiveUpdatePlatformTest#liveUpdateNotificationHasPromotableCharacteristics` | 基线 | assumeTrue：LocationLiveUpdateCapability 在当前模拟器不满足 |
| `com.pim.app.notes.NativeNoteAsrTest#failureRecoverySelectsOnlyFailedSegmentAndKeepsSuccessfulTranscripts` | 基线 | assumeTrue：未提供隔离 ASR QA 服务 |
| `com.pim.app.notes.NativeNoteAsrTest#syntheticUnknownSliceStaysNeedsAttentionAcrossRefreshAndRunUntilExplicitRecovery` | 基线 | assumeTrue：未提供隔离 ASR QA 服务 |
| `com.pim.app.notes.NativeNoteAsrTest#localEditorHandoffFromFrozenAEditsBAndReturnsWithoutLosingOriginal` | 基线 | assumeTrue：未提供隔离 ASR QA 服务 |
| `com.pim.app.notes.NativeNoteAsrTest#lostCreateAcknowledgementKeepsOneServerTaskAndNeverAutoResendsOrCreatesAnother` | 基线 | assumeTrue：未提供隔离 ASR QA 服务 |
| `com.pim.app.notes.NativeNoteAsrTest#ordinaryAccountUsesPinnedOlderVersionForThreeSegmentsAndTaskSurvivesRebuildAndAccountSwitch` | 基线 | assumeTrue：未提供隔离 ASR QA 服务 |
| `com.pim.app.notes.NativeNoteAsrTest#stopDuringSecondSyntheticCallKeepsCompletedTextAndDoesNotSendThirdSlice` | 基线 | assumeTrue：未提供隔离 ASR QA 服务 |
| `com.pim.app.notes.NativeNoteDerivedE2ETest#ordinaryAccountGeneratesBothKindsSavesHumanAndRegeneratesWithoutLosingHuman` | 基线 | assumeTrue：未提供隔离派生 QA 服务 |
| `com.pim.app.notes.NativeNoteDerivedE2ETest#concurrentServerWriteKeepsBothVersionsAndTheLocalDraft` | 基线 | assumeTrue：未提供隔离派生 QA 服务 |
| `com.pim.app.notes.NativeNoteDerivedE2ETest#lostCreateReceiptRequiresExplicitSameTaskRecoveryAndNeverAutoResends` | 基线 | assumeTrue：未提供隔离派生 QA 服务 |
| `com.pim.app.notes.NativeNoteUploadTest#ordinaryAccountUploadsAllMixedMaterialBeyondFourMiBWhileEditingNewDraft` | 基线 | assumeTrue：未提供隔离上传 QA 服务 |
| `com.pim.app.notes.NativeNoteUploadTest#accountSwitchPausesOldIntentThenOriginalOwnerCanExplicitlyResumeSameVersion` | 基线 | assumeTrue：未提供隔离上传 QA 服务 |
| `com.pim.app.notes.NativeNoteUploadTest#recreatedConsentRequiresNewApprovalAndDoesNotEnqueueByItself` | 基线 | assumeTrue：未提供隔离上传 QA 服务 |
| `com.pim.app.notes.NativeNoteUploadTest#lostCompletionAcknowledgementReconcilesAfterLeavingEditorWithoutDuplicateCompletion` | 基线 | assumeTrue：未提供隔离上传 QA 服务 |

## 未执行

无。清单内用例全部在本轮实际执行。

## 口径

- 清单内未交付场景仍真实执行并留具名 XML；豁免范围是“类名 + 方法名 + 登记锚点”，不是类、包或注解。
- 清单外任何 failure/error、未登记跳过、清单内锚点漂移、清单内用例缺失或提前通过，都会让判定为 FAIL，`CI Gate` 随之变红。
- 已知项修好后须把该条的 `status` 改为 `promoted`：过滤不再豁免，该用例回到正式必过回归。
