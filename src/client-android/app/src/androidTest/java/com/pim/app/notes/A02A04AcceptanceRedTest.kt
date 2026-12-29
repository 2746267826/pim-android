package com.pim.app.notes

import android.content.Context
import android.util.Log
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.ComposeTimeoutException
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isFocused
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextReplacement
import com.pim.app.MainActivity
import com.pim.app.mobile.sync.SyncDepsEntryPoint
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingRepository
import com.pim.core.contract.NativeNotePageDto
import com.pim.core.contract.NativeNotePageDtoApiResponse
import com.pim.core.contract.NativeNoteProcessingSummaryDto
import com.pim.core.contract.NativeNoteRecordingSummaryDto
import com.pim.core.contract.NativeNoteSummaryDto
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.contract.NoteProcessingChainState
import com.pim.core.contract.NoteProcessingState
import androidx.test.espresso.Espresso
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.core.auth.AuthSessionSnapshot
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONArray
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * A02/A04 首批业务断言（生产入口 + 真实仓库 + 真实数据路径）。
 *
 * 入口：MainActivity → 底部“笔记”导航 → PimRootScreen → NotesHomeScreen → NoteLibraryScreen；
 * 数据来自该入口自身 Hilt 单例 [NotesViewModel] 使用的 [NoteRepository] / [RecordingRepository]。
 * 笔记写在 `noBackupFilesDir/notes`，录音由真实 [RecordingEngine] 写成 `noBackupFilesDir/recordings`
 * 下的真实 WAV/manifest，读取一律经过生产仓库。
 *
 * 测试装配只用于可重复输入与故障：合成 PCM、受控创建时间、只读笔记目录、损坏 note.json。
 * 每条断言的首判据都落在用户可见文本、行序、数值或行内布局上，不依赖测试专用 testTag 的存在性。
 *
 * 已知装配边界（不影响 RED 成立，但限制“已实现”侧的结论强度）：
 * 1. `NotesState.loadFailed` 只由 `NoteRepository.initialize()` 异常置位，当前没有可注入的
 *    故障点（根目录不可读时 `listFiles()` 返回 null，entries 退化为空而不是异常）。因此本条
 *    “读取失败”驱动的是可达的单篇读取失败（损坏 note.json），在同一行核具体原因与就地重试，
 *    并另作成功重读（库为空时）的对照。
 * 2. 同步状态目前没有契约字段（只有上传任务），A02-07 的真实“正文已同步/同步需重试”来源
 *    由 API 岗取证；此处的行内异常用可追溯的本机保存失败驱动。
 */
class A02A04AcceptanceRedTest {
    @get:Rule val compose = createAndroidComposeRule<MainActivity>()

    private val context: Context get() = compose.activity.applicationContext
    private val notesRoot get() = File(context.noBackupFilesDir, "notes")
    private val recordingsRoot get() = File(context.noBackupFilesDir, "recordings")
    private lateinit var notes: NoteRepository
    private lateinit var recordings: RecordingRepository
    private lateinit var uploads: NoteUploadRepository
    private val seededNotes = mutableListOf<String>()
    private val seededRecordings = mutableListOf<String>()
    private val restoredWritable = mutableListOf<File>()
    private val searchRequests = Collections.synchronizedList(mutableListOf<RecordedRequest>())
    private var searchMock: MockWebServer? = null
    private var searchSettings: ServerSettingsStore? = null
    private var searchTokens: TokenManager? = null
    private var oldBaseUrl: String? = null
    private var oldSearchSession: AuthSessionSnapshot? = null

    @Before
    fun openProductionNoteLibrary() {
        logLibraryEntryStage("setup-start")
        val deps = EntryPointAccessors.fromApplication(context, NotesDepsEntryPoint::class.java)
        notes = deps.notes()
        recordings = deps.recordings()
        uploads = deps.uploads()
        logLibraryEntryStage("setup-dependencies-ready")
        compose.waitForIdle()
        logLibraryEntryStage("setup-activity-idle")
        val noteNavigation = compose.onAllNodes(hasTestTag("pim-nav-notes") and hasClickAction())
        val navigationNodes = noteNavigation.fetchSemanticsNodes()
        logLibraryEntryStage("setup-note-navigation-count=${navigationNodes.size}")
        compose.onAllNodes(hasTestTag("pim-nav-notes"))[0].performClick()
        logLibraryEntryStage("setup-note-navigation-clicked")
        compose.waitUntil(30_000) {
            notes.state.value.loaded && recordings.state.value.initialized && uploads.state.value.loaded
        }
        logLibraryEntryStage("setup-repositories-loaded")
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("notes-library")).fetchSemanticsNodes().isNotEmpty()
        }
        logLibraryEntryStage("setup-library-visible")
    }

    @After
    fun cleanUp() {
        logSearchReturnStage("cleanup-start")
        runCatching {
            compose.runOnUiThread { if (recordings.state.value.active) recordings.finish() }
            compose.waitUntil(10_000) { !recordings.state.value.active }
        }
        logSearchReturnStage("cleanup-recording-state-settled")
        finishNoteEditorActivities()
        logSearchReturnStage("cleanup-note-editor-activities-finished")
        closeFullTextSearchPanel()
        logSearchReturnStage("cleanup-search-panel-closed")
        restoreSyntheticSearchSession()
        logSearchReturnStage("cleanup-search-session-restored")
        restoredWritable.forEach { it.setWritable(true, true); it.setReadable(true, false) }
        restoredWritable.clear()
        logSearchReturnStage("cleanup-file-permissions-restored")
        seededRecordings.forEach { File(recordingsRoot, it).deleteRecursively() }
        seededRecordings.clear()
        logSearchReturnStage("cleanup-recordings-removed")
        seededNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(File(notesRoot, ".edit-history"), "$id.json").delete()
        }
        seededNotes.clear()
        logSearchReturnStage("cleanup-notes-removed")
        runCatching { runBlocking { notes.reload() } }
        logSearchReturnStage("cleanup-notes-reloaded")
    }

    private fun finishNoteEditorActivities() {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.runOnMainSync {
            val lifecycleMonitor = ActivityLifecycleMonitorRegistry.getInstance()
            Stage.values()
                .filterNot { stage -> stage == Stage.DESTROYED }
                .flatMap { stage -> lifecycleMonitor.getActivitiesInStage(stage) }
                .filterIsInstance<NativeNotesActivity>()
                .distinct()
                .forEach { activity -> activity.finish() }
        }
        instrumentation.waitForIdleSync()
    }

    private fun closeFullTextSearchPanel() {
        val closeButton = hasTestTag("note-fulltext-search-close") and hasClickAction()
        val closeButtons = compose.onAllNodes(closeButton)
        if (closeButtons.fetchSemanticsNodes().isNotEmpty()) {
            closeButtons[0].performClick()
            compose.waitForIdle()
        }
    }

    // --- A02-01 / A02-02 双时间与两种排序 -----------------------------------------------------

    @Test
    fun libraryShowsCreatedAndEditedTimesAndBothSortChoices() {
        // 甲：创建很早、之后编辑过；乙：创建较晚、之后没有再编辑。
        val earlyCreatedLateEdited = createNote(
            "梯度推导练习", createdMillis = AT_2026_11_01_09_00, body = "早先写下的推导草稿。",
        )
        val lateCreatedUntouched = createNote(
            "梯度实验记录", createdMillis = AT_2026_11_20_09_00, body = "较晚补做的实验记录。",
        )
        // 真实编辑路径：甲在乙创建之后再次修改正文，最后编辑时间因此晚于乙。
        editNote(earlyCreatedLateEdited, "梯度推导练习", "补写一段推导过程。")
        scrollToRow(earlyCreatedLateEdited)
        scrollToRow(lateCreatedUntouched)

        val earlyTexts = rowTexts(earlyCreatedLateEdited)
        val lateTexts = rowTexts(lateCreatedUntouched)
        assertTrue("甲行应同时标出创建与最后编辑，实际可见文本：$earlyTexts", earlyTexts.any { it.contains("创建") })
        assertTrue("甲行应同时标出创建与最后编辑，实际可见文本：$earlyTexts", earlyTexts.any { it.contains("最后编辑") })
        assertTrue("乙行应同时标出创建与最后编辑，实际可见文本：$lateTexts", lateTexts.any { it.contains("创建") })
        assertTrue("乙行应同时标出创建与最后编辑，实际可见文本：$lateTexts", lateTexts.any { it.contains("最后编辑") })

        val (earlyCreated, earlyEdited) = bothTimes(earlyTexts, "甲")
        val (lateCreated, lateEdited) = bothTimes(lateTexts, "乙")
        assertNotEquals(
            "甲创建早、编辑晚，两个时间值必须不同：创建=$earlyCreated 最后编辑=$earlyEdited",
            earlyCreated, earlyEdited,
        )
        assertEquals(
            "乙创建后未编辑，创建与最后编辑应指向同一时刻：创建=$lateCreated 最后编辑=$lateEdited",
            lateCreated, lateEdited,
        )

        // 实际切换两种排序：最近编辑在前 → 甲在前；最近创建在前 → 乙在前；时间值不随排序改变。
        selectSort("最近编辑")
        assertRowAbove("按最近编辑排序时甲应在乙上方", earlyCreatedLateEdited, lateCreatedUntouched)
        selectSort("最近创建")
        assertRowAbove("按最近创建排序时乙应在甲上方", lateCreatedUntouched, earlyCreatedLateEdited)
        assertEquals(
            "切换排序不得改变甲的时间值",
            earlyCreated to earlyEdited,
            bothTimes(rowTexts(earlyCreatedLateEdited), "甲"),
        )
        assertEquals(
            "切换排序不得改变乙的时间值",
            lateCreated to lateEdited,
            bothTimes(rowTexts(lateCreatedUntouched), "乙"),
        )
    }

    // --- A02-03 本篇累计录音时长（真实录音引擎与仓库，跨会话、暂停、恢复、身份去重） -----------

    @Test
    fun libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause() {
        val target = createNote("课堂录音", createdMillis = AT_2026_11_18_08_00, body = "本篇有两段录音。")
        val other = createNote("纯文字对照", createdMillis = AT_2026_11_19_08_00, body = "另一篇自己的录音。")

        // 合成 PCM：45 秒归档 + 20 秒暂停快照，均由真实 RecordingEngine 写成真实 WAV；
        // 另一篇 10 秒归档用于证明 noteId 过滤。
        seedRecording(target, seconds = 45, phase = RecordingPhase.Completed)
        seedRecording(target, seconds = 20, phase = RecordingPhase.Paused)
        seedRecording(other, seconds = 10, phase = RecordingPhase.Completed)
        reloadArchivesThroughProductionPath(probeNoteId = target)

        scrollToRow(target)
        assertTrue("目标笔记行应显示本篇累计录音时长 65 秒：${rowTexts(target)}", rowShowsSeconds(target, 65))
        assertFalse("另一篇的录音不得计入目标行：${rowTexts(target)}", rowShowsSeconds(target, 75))
        assertTrue("对照笔记行应显示自己的 10 秒录音：${rowTexts(other)}", rowShowsSeconds(other, 10))

        // 真实录制状态机：录制中增长 → 暂停保持 → 恢复继续增长 → 结束后同一身份只计一次。
        startLiveRecording(target)
        appendSeconds(20)
        assertTrue("录制中：45 + 20 归档加本次 20 秒应为 85 秒：${rowTexts(target)}", rowShowsSeconds(target, 85))
        compose.runOnUiThread { recordings.pause() }
        compose.waitUntil(10_000) { recordings.state.value.session?.phase == RecordingPhase.Paused }
        val pausedSeconds = durationValues(rowTexts(target).joinToString("\n"))
        Thread.sleep(700)
        assertEquals(
            "暂停期间累计时长必须保持同一值",
            pausedSeconds,
            durationValues(rowTexts(target).joinToString("\n")),
        )
        assertTrue("暂停时仍应显示 85 秒：${rowTexts(target)}", rowShowsSeconds(target, 85))
        compose.runOnUiThread { recordings.resume() }
        compose.waitUntil(10_000) { recordings.state.value.session?.phase == RecordingPhase.Recording }
        appendSeconds(5)
        assertTrue("恢复后继续增加：85 + 5 应为 90 秒：${rowTexts(target)}", rowShowsSeconds(target, 90))
        compose.runOnUiThread { recordings.finish() }
        compose.waitUntil(10_000) { !recordings.state.value.active }
        val finished = rowTexts(target)
        assertTrue("结束后同一录音身份只计一次，仍为 90 秒：$finished", rowShowsSeconds(target, 90))
        assertFalse("结束后不得把当前会话与归档重复累加为 115 秒：$finished", rowShowsSeconds(target, 115))
    }

    // --- A02-04 录音三态：确认无音频 / 读取失败 / 已有实际时长 -------------------------------

    @Test
    fun libraryKeepsNoRecordingDistinctFromUnreadableNote() {
        val silent = createNote("纯文字笔记", createdMillis = AT_2026_11_17_08_00, body = "第一段文字。")
        val unreadable = createNote("录音损坏笔记", createdMillis = AT_2026_11_17_09_00, body = "第二段文字。")
        val measured = createNote("已有录音笔记", createdMillis = AT_2026_11_17_10_00, body = "第三段文字。")
        val damagedNote = createNote("损坏记录", createdMillis = AT_2026_11_17_11_00, body = "第四段文字。")

        seedRecording(unreadable, seconds = 30, phase = RecordingPhase.Completed, damaged = true)
        seedRecording(measured, seconds = 90, phase = RecordingPhase.Completed)
        reloadArchivesThroughProductionPath(probeNoteId = measured)

        // 笔记文件损坏有自己的来源与行为（与录音三态互不相同）。
        File(File(notesRoot, damagedNote), "note.json").writeText("{ 这不是合法笔记 }")
        runBlocking { notes.reload() }
        mountRow(silent)

        val silentTexts = rowTexts(silent)
        assertTrue("确认没有录音的笔记应保留“无录音”提示：$silentTexts", silentTexts.any { it.contains("无录音") })

        mountRow(measured)
        assertTrue("已有录音的笔记应显示实际时长 90 秒：${rowTexts(measured)}", rowShowsSeconds(measured, 90))

        mountRow(unreadable)
        val unreadableTexts = rowTexts(unreadable)
        assertFalse("录音读取失败不得显示为“无录音”：$unreadableTexts", unreadableTexts.any { it.contains("无录音") })
        assertTrue(
            "录音读取失败应有可见的录音状态说明（不是零时长、也不是“无录音”）：$unreadableTexts",
            unreadableTexts.any { it.contains("录音") },
        )
        assertFalse("读取失败不得显示零时长：$unreadableTexts", rowShowsSeconds(unreadable, 0))

        mountRow(damagedNote)
        val damagedTexts = rowTexts(damagedNote)
        assertTrue("笔记文件损坏应保留自己的提示：$damagedTexts", damagedTexts.any { it.contains("无法读取") })
        assertFalse("笔记文件损坏不得写成“无录音”：$damagedTexts", damagedTexts.any { it.contains("无录音") })
    }

    // --- A02-05 / A02-06 同一行右侧：异常在上、状态在下、右对齐、录音保持可见 ------------------

    @Test
    fun libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible() {
        val target = createNote("同步异常的录音笔记", createdMillis = AT_2026_11_16_08_00, body = "正文与录音同时异常。")
        startLiveRecording(target)
        appendSeconds(2)

        // 可追溯的本机保存失败：把本篇目录改为只读后经真实仓库保存，得到具体原因。
        val dir = File(notesRoot, target)
        dir.setWritable(false, false)
        restoredWritable += dir
        runNoteUpdate(target) { doc ->
            doc.copy(
                source = JsonObject(doc.source + ("blocks" to JsonArray(listOf(markdownBlock("保存失败后的正文。"))))),
            )
        }
        compose.waitUntil(30_000) { notes.state.value.saveProblems[target] != null }
        val reason = checkNotNull(notes.state.value.saveProblems[target])
        dir.setWritable(true, true)
        restoredWritable.remove(dir)
        scrollToRow(target)

        // 同一行内异常与录音状态必须并存，异常在上、状态在下，两行右对齐并位于左侧时间区右侧。
        val rowDump = rowTexts(target)
        val exception = inRow(target, reason)
        assertNotNull("该笔记行内应显示异常原因（$reason），实际可见文本：$rowDump", exception)
        val recording = inRow(target, "正在录音")
        assertNotNull("该笔记行内应保留正在录音的状态，实际可见文本：$rowDump", recording)
        val timeGroup = inRowContaining(target) { it.contains("创建") }
        assertNotNull("该笔记行内应有左侧时间区，实际可见文本：$rowDump", timeGroup)

        val exceptionBounds = exception!!.fetchSemanticsNode().boundsInRoot
        val recordingBounds = recording!!.fetchSemanticsNode().boundsInRoot
        val timeBounds = timeGroup!!.fetchSemanticsNode().boundsInRoot
        assertTrue("异常行应在录音状态行上方", exceptionBounds.top < recordingBounds.top)
        assertEquals("异常行与状态行应右对齐", exceptionBounds.right.toDouble(), recordingBounds.right.toDouble(), 2.0)
        assertTrue("右侧异常应在左侧时间区右侧", exceptionBounds.left > timeBounds.left)
        assertTrue("右侧录音状态应在左侧时间区右侧", recordingBounds.left > timeBounds.left)
    }

    // --- A10-01 / A10-02 单篇读取失败的具体原因、就地重试与成功重读对照 ------------------------

    @Test
    fun libraryLoadFailureOffersInPlaceRetry() {
        val title = "原位重试 ${newNoteId()}"
        val kept = createNote(title, createdMillis = AT_2026_11_15_08_00, body = "失败时必须保留。")
        val neighbor = createNote("相邻的笔记", createdMillis = AT_2026_11_14_08_00, body = "刷新后仍可读。")
        scrollToRow(kept)

        // 可追溯的本机读取失败：损坏一篇笔记文件，经真实仓库重新读取。
        File(File(notesRoot, kept), "note.json").writeText("{ 这不是合法笔记 }")
        runBlocking { notes.reload() }
        scrollToRow(kept)

        val damagedRow = rowTexts(kept)
        assertTrue("读取失败应显示具体原因：$damagedRow", damagedRow.any { it.contains("无法读取") })
        val retryNodes = compose.onAllNodes(hasText("重试", substring = true) and hasClickAction())
            .fetchSemanticsNodes()
        assertTrue(
            "读取失败应提供就地“重试”入口，页面级“重新打开页面”不算；实际可点击文本：${clickableTexts()}",
            retryNodes.isNotEmpty(),
        )
        // 修复损坏文件后点击重试：内容恢复，说明重试真的重新读取了本机数据。
        val repaired = NoteDocument.create().let { doc ->
            doc.copy(
                source = JsonObject(
                    doc.source + mapOf(
                        "id" to JsonPrimitive(kept),
                        "title" to JsonPrimitive(title),
                        "blocks" to JsonArray(listOf(markdownBlock("重试后恢复的正文。"))),
                    ),
                ),
            )
        }
        repaired.validate()
        File(File(notesRoot, kept), "note.json").delete()
        NoteFileStore(notesRoot).save(repaired)
        // 实测 run 46600063607：按文本取第一个“重试”可点节点会取到页面级动作，点击后磁盘
        // 并未重新读取。这里精确点到本篇行内的重试入口，并先核磁盘与仓库真实读回，再看行。
        compose.onAllNodes(hasTestTag("note-read-retry-$kept"))[0].performClick()
        compose.waitUntil(30_000) {
            notes.state.value.documents[kept]?.blocks?.any { it.string("text") == "重试后恢复的正文。" } == true
        }
        assertEquals(
            "重试后仓库应保留 repaired 的 revision",
            repaired.revision,
            notes.state.value.savedRevisions[kept],
        )
        mountRow(kept)
        compose.waitUntil(30_000) {
            rowTexts(kept).any { it.contains("重试后恢复的正文。") }
        }
        val retry = compose.onAllNodes(hasTestTag("note-read-retry-$kept"), useUnmergedTree = true)
        assertTrue("同一篇笔记恢复后应移除行内重试", retry.fetchSemanticsNodes().isEmpty())

        // 缩到只有目标笔记的本机搜索结果，再从正式列表刷新。
        val library = compose.onAllNodes(hasTestTag("notes-library"))[0]
        library.performScrollToNode(hasTestTag("notes-search"))
        compose.onNode(hasTestTag("notes-search") and hasSetTextAction()).performTextReplacement(title)
        mountRow(kept)
        compose.onNode(hasTestTag("note-open-$kept"), useUnmergedTree = true).assertIsDisplayed()
        deleteNote(kept)
        assertFalse("测试删除必须真实删掉磁盘目录，才可核读回", File(notesRoot, kept).exists())
        library.performScrollToNode(hasTestTag("notes-top-more"))
        compose.onAllNodes(hasTestTag("notes-top-more"))[0].performClick()
        compose.onAllNodes(hasTestTag("notes-refresh"))[0].performClick()
        compose.waitUntil(20_000) {
            val entries = notes.state.value.entries
            entries.none { it.id == kept } && entries.any { it.id == neighbor }
        }
        assertFalse("成功重读不得进入读取失败状态", notes.state.value.loadFailed)
        assertNull("成功重读不得留下刷新失败状态", notes.state.value.refreshFailure)
        assertNull("读回后仓库不得再有该笔记文档", notes.state.value.documents[kept])
        val emptyResults = hasText("没有匹配的笔记")
        compose.waitUntil(20_000) {
            compose.onAllNodes(emptyResults).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(emptyResults).assertIsDisplayed()
        compose.onNode(hasTestTag("note-open-$kept"), useUnmergedTree = true).assertIsNotDisplayed()
        library.performScrollToNode(hasTestTag("notes-search"))
        compose.onNode(hasTestTag("notes-search") and hasSetTextAction()).performTextReplacement("")
        mountRow(neighbor)
        compose.onNodeWithTag("note-open-$neighbor", useUnmergedTree = true).assertIsDisplayed()
        assertTrue(rowTexts(neighbor).any { it.contains("刷新后仍可读。") })
    }

    // --- A04 从列表进入全文搜索输入面 ---------------------------------------------------------

    @Test
    fun libraryOpensFullTextSearchFromTheNoteList() {
        logLibraryEntryStage("library-test-start")
        // 正文刻意不含“全文搜索”，避免点到的其实是笔记卡片而不是搜索入口。
        val note = createNote("梯度实验记录", createdMillis = AT_2026_11_14_08_00, body = "本机笔记正文。")
        val otherLocal = createNote("另一篇本机笔记", createdMillis = AT_2026_11_13_08_00, body = "另一篇正文。")
        logLibraryEntryStage("library-local-notes-created")
        // 先建立合成会话。切换账号或服务器时旧查询应被清空。
        val serverNoteId = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        startSyntheticSearchSession(note, serverNoteId, localHitIndex = 3)
        val firstBlock = markdownBlock("第一段没有命中词。")
        val materialBlock = inkBlock(320f)
        val hitBlock = markdownBlock("第三段包含梯度与学习率的本机正文。")
        editNoteRaw(note) { it.withBlocks(listOf(firstBlock, materialBlock, hitBlock)) }
        logLibraryEntryStage("library-note-blocks-saved")
        scrollToRow(note)
        scrollToRow(otherLocal)
        logLibraryEntryStage("library-rows-scrolled")

        // 1) 点击列表内的正式入口，并核对用户实际可见的标签。
        compose.onNodeWithTag("notes-library").performScrollToIndex(0)
        compose.onNodeWithTag("notes-fulltext-open")
            .assertTextContains("全文搜索", substring = true)
            .performScrollTo()
            .performClick()
        logLibraryEntryStage("library-search-entry-clicked")
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty()
        }
        logLibraryEntryStage("library-search-panel-visible")

        // 2) 进入真实搜索面：有独立于本地过滤框的查询输入面。
        assertTrue(
            "点击“全文搜索”后应进入服务器搜索面，实际可见：${visibleTexts()}",
            compose.onAllNodes(hasText("搜索服务器笔记", substring = true))
                .fetchSemanticsNodes().isNotEmpty(),
        )
        val localFilter = hasTestTag("notes-search") and hasSetTextAction()
        val serverQuery = hasTestTag("note-fulltext-search-query") and hasSetTextAction()
        val localFilters = compose.onAllNodes(localFilter, useUnmergedTree = true)
            .fetchSemanticsNodes()
        val queryFields = compose.onAllNodes(serverQuery, useUnmergedTree = true).fetchSemanticsNodes()
        assertEquals("本地过滤框应仍存在：${visibleTexts()}", 1, localFilters.size)
        assertEquals("全文搜索应有独立输入框：${visibleTexts()}", 1, queryFields.size)
        assertNotEquals(localFilters.single().id, queryFields.single().id)

        // 合成服务器只返回正文命中；本机有两篇笔记，结果身份必须来自服务器返回。
        compose.onNode(serverQuery).performScrollTo().performTextReplacement("梯度")
        assertEquals(
            "",
            compose.onNode(localFilter, useUnmergedTree = true)
                .fetchSemanticsNode().config[SemanticsProperties.EditableText].text,
        )
        assertTrue(
            "全文搜索面应能切换“全部包含/任一包含”，实际可见：${visibleTexts()}",
            compose.onAllNodes(hasText("任一包含", substring = true) or hasText("全部包含", substring = true))
                .fetchSemanticsNodes().isNotEmpty(),
        )

        // 3) 真实提交：发出笔记域查询。
        compose.onAllNodes(hasTestTag("note-fulltext-search-submit") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.waitUntil(30_000) { searchRequests.isNotEmpty() }
        compose.waitForIdle()
        val requests = searchRequests.toList()
        assertTrue(
            "单次提交只应发出一次笔记域搜索，实际：${requests.map { it.requestUrl }}",
            requests.size == 1,
        )
        val request = requests[0]
        assertEquals("全文搜索必须请求搜索接口", "GET", request.method)
        val url = checkNotNull(request.requestUrl) { "搜索请求缺少 URL" }
        assertEquals("搜索路径必须是契约中的笔记域搜索", "/api/v1/search", url.encodedPath)
        assertEquals("搜索词必须是用户输入的词", "梯度", url.queryParameter("q"))
        assertEquals("搜索范围必须限定笔记域", "note", url.queryParameter("scope"))
        assertEquals("默认匹配方式应为全部包含", "all", url.queryParameter("match"))
        assertEquals("默认排序应为相关程度", "relevance", url.queryParameter("sort"))
        assertEquals("首页页码", "1", url.queryParameter("page"))
        assertEquals("首页分页大小", "20", url.queryParameter("pageSize"))
        assertEquals(
            "默认应搜索全部已确认的笔记字段",
            "title,body,transcript,summary,overview,tags",
            url.queryParameter("noteFields"),
        )
        assertNull("首页不得携带结果集续页版本", url.queryParameter("resultSetRevision"))
        assertEquals(
            "搜索必须携带当前合成账号的令牌",
            "Bearer $SEARCH_TOKEN",
            request.getHeader("Authorization"),
        )

        // 4) 显示正确笔记身份：目标结果用本机笔记 UUID 与标题，另一条只存在于服务器结果。
        val targetTag = "note-fulltext-result-$note"
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag(targetTag), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        val targetTexts = resultTexts(note)
        assertTrue("目标结果应显示正确标题：$targetTexts", targetTexts.any { it.contains("梯度实验记录") })
        assertTrue(
            "目标结果应显示服务器返回的命中摘录，而不是本机过滤内容：$targetTexts",
            targetTexts.any { it.contains("服务器返回的正文命中片段。") },
        )
        val otherTexts = resultTexts(serverNoteId)
        assertTrue("另一条服务器结果应显示自己的标题：$otherTexts", otherTexts.any { it.contains("梯度对照笔记") })
        assertFalse(
            "仅存在于服务器的结果不得被写成目标笔记：$otherTexts",
            otherTexts.any { it.contains("梯度实验记录") },
        )

        // 5) 打开目标结果：按结果 noteId 进入编辑页，并携带搜索定位信息。
        compose.onAllNodes(hasTestTag(targetTag) and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        val editor = awaitResumedActivity(NativeNotesActivity::class.java)
        val intent = editor.intent
        assertEquals("结果必须打开被返回的笔记身份", note, intent.data?.lastPathSegment)
        assertEquals("导航必须携带当前查询词", "梯度", intent.getStringExtra("native_note_search_query"))
        assertEquals("导航必须携带命中字段", "body", intent.getStringExtra("native_note_search_field"))
        assertEquals("导航必须携带命中位置", 3, intent.getIntExtra("native_note_search_index", -1))
        val hitBlockId = hitBlock.string("id")
        compose.waitUntil(30_000) {
            editor.model.notes.state.value.documents[note]?.blocks?.getOrNull(2)?.string("id") == hitBlockId
        }
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("note-search-hit-block-$hitBlockId"), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-search-hit-block-$hitBlockId", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithTag("note-search-excerpt-$hitBlockId", useUnmergedTree = true)
            .assertTextContains("梯度", substring = true)
        compose.onAllNodes(
            hasTestTag("note-search-hit-block-${firstBlock.string("id")}"),
            useUnmergedTree = true,
        ).assertCountEquals(0)
        compose.onAllNodes(hasTestTag("note-search-hit-title"), useUnmergedTree = true)
            .assertCountEquals(0)

        // 6) 返回列表：保留搜索面、查询词和结果。
        Espresso.pressBack()
        awaitResumedActivity(MainActivity::class.java)
        assertTrue(
            "返回列表后应保留全文搜索面：${visibleTexts()}",
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回列表后应保留查询词",
            compose.onAllNodes(hasTestTag("note-fulltext-search-query") and hasText("梯度"))
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回列表后应保留结果与笔记身份",
            compose.onAllNodes(hasTestTag(targetTag)).fetchSemanticsNodes().isNotEmpty(),
        )
    }

    @Test
    fun readingUpdatesTheOriginalBodyHitAndKeepsItsContextAfterDeletion() {
        logSearchReturnStage("create-note")
        val note = createNote("阅读中更新", createdMillis = AT_2026_11_14_08_00, body = "开头段落。")
        val firstBlock = markdownBlock("开头段落。")
        val hitBlock = markdownBlock("原段落中的梯度。")
        val followingBlock = markdownBlock("下一段中的梯度。")
        val hitId = hitBlock.string("id")
        val followingId = followingBlock.string("id")
        editNoteRaw(note) { it.withBlocks(listOf(firstBlock, hitBlock, followingBlock)) }
        startSyntheticSearchSession(note, syntheticServerNoteId(93), localHitIndex = 2)
        logSearchReturnStage("open-search")

        compose.onNodeWithTag("notes-library").performScrollToIndex(0)
        compose.onNodeWithTag("notes-fulltext-open")
            .assertTextContains("全文搜索", substring = true)
            .performScrollTo()
            .performClick()
        val query = hasTestTag("note-fulltext-search-query") and hasSetTextAction()
        compose.waitUntil(20_000) {
            compose.onAllNodes(query, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNode(query, useUnmergedTree = true).performScrollTo().performTextReplacement("梯度")
        compose.onNode(hasTestTag("note-fulltext-search-submit") and hasClickAction())
            .performScrollTo().performClick()
        val row = hasTestTag("note-fulltext-result-$note") and hasClickAction()
        compose.waitUntil(20_000) { compose.onAllNodes(row).fetchSemanticsNodes().isNotEmpty() }
        logSearchReturnStage("open-result")
        compose.onNode(row).performScrollTo().performClick()
        logSearchReturnStage("result-click-returned")
        val editor = awaitResumedActivity(NativeNotesActivity::class.java)
        logSearchReturnStage("editor-resumed")
        assertEquals(note, editor.intent.data?.lastPathSegment)
        val hitExcerpt = hasTestTag("note-search-excerpt-$hitId")
        logSearchReturnStage("wait-for-initial-excerpt")
        compose.waitUntil(20_000) {
            compose.onAllNodes(hitExcerpt, useUnmergedTree = true).fetchSemanticsNodes().isNotEmpty()
        }
        logSearchReturnStage("initial-excerpt-visible")
        compose.onNode(hitExcerpt, useUnmergedTree = true).assertTextContains("原段落中的梯度", substring = true)
        logSearchReturnStage("toggle-preview")
        compose.onNodeWithTag("note-preview").performClick()
        val preview = hasContentDescription("编辑笔记")
        compose.waitUntil(20_000) { compose.onAllNodes(preview).fetchSemanticsNodes().isNotEmpty() }
        logSearchReturnStage("preview-visible")

        logSearchReturnStage("move-hit-and-save")
        val insertedBlock = markdownBlock("插入段落也包含梯度。")
        val updatedHit = JsonObject(hitBlock + ("text" to JsonPrimitive("更新后的原段落仍包含梯度。")))
        editNoteRaw(note) { it.withBlocks(listOf(firstBlock, insertedBlock, updatedHit, followingBlock)) }
        assertEquals(
            "移动后应高亮原段落的新正文。实际文案=${visibleTexts()}",
            1,
            compose.onAllNodes(hitExcerpt and hasText("更新后的原段落仍包含梯度", substring = true), useUnmergedTree = true)
                .fetchSemanticsNodes().size,
        )
        compose.onAllNodes(hasTestTag("note-search-excerpt-${insertedBlock.string("id")}"), useUnmergedTree = true)
            .assertCountEquals(0)
        compose.onNode(preview).assertIsDisplayed()

        logSearchReturnStage("replace-hit-text-and-save")
        editNoteRaw(note) { document ->
            document.replaceBlock(hitId) { JsonObject(it + ("text" to JsonPrimitive("原段落换成了新内容。"))) }
        }
        val updatedContext = hasTestTag("note-search-context-$hitId")
        logSearchReturnStage("scroll-to-updated-context")
        compose.onNodeWithTag("note-document").performScrollToNode(updatedContext)
        compose.onNode(updatedContext, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasText("该处已更新", substring = true) and hasAnyAncestor(updatedContext), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onAllNodes(hitExcerpt, useUnmergedTree = true).assertCountEquals(0)
        compose.onNode(preview).assertIsDisplayed()

        logSearchReturnStage("delete-hit-and-save")
        editNoteRaw(note) { it.withBlocks(listOf(firstBlock, insertedBlock, followingBlock)) }
        val deletedContext = hasTestTag("note-search-context-$followingId")
        logSearchReturnStage("scroll-to-deleted-context")
        compose.onNodeWithTag("note-document").performScrollToNode(deletedContext)
        compose.onNode(deletedContext, useUnmergedTree = true).assertIsDisplayed()
        compose.onNode(hasText("该段已删除", substring = true) and hasAnyAncestor(deletedContext), useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onAllNodes(hitExcerpt or hasTestTag("note-search-excerpt-$followingId"), useUnmergedTree = true)
            .assertCountEquals(0)
        compose.onNode(preview).assertIsDisplayed()
        logSearchReturnStage("complete")
    }

    @Test
    fun libraryRestoresServerOnlySearchHitBeforeOpeningTheDeclaredBodyBlock() {
        val local = createNote(
            "本机检索对照",
            createdMillis = AT_2026_11_14_08_00,
            body = "本机正文。",
        )
        val remoteId = syntheticServerNoteId(41)
        seededNotes += remoteId
        val firstBlock = markdownBlock("恢复后的第一段没有命中词。")
        val hitBlock = markdownBlock("恢复后的第二段包含梯度与学习率。")
        val remote = syntheticRemoteSearchNote(
            noteId = remoteId,
            title = "服务器恢复的梯度笔记",
            blocks = listOf(firstBlock, hitBlock),
        )
        startSyntheticSearchSession(local, remoteId, remoteNote = remote)

        compose.onNodeWithTag("notes-library").performScrollToIndex(0)
        compose.onNodeWithTag("notes-fulltext-open").performScrollTo().performClick()
        compose.onNode(hasTestTag("note-fulltext-search-query") and hasSetTextAction())
            .performScrollTo().performTextReplacement("梯度")
        compose.onNodeWithTag("note-fulltext-search-submit").performScrollTo().performClick()
        val remoteResult = hasTestTag("note-fulltext-result-$remoteId") and hasClickAction()
        compose.waitUntil(30_000) {
            searchRequests.size == 1 &&
                compose.onAllNodes(remoteResult).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(remoteResult)[0].performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        val topBeforeOpen = resultTop(remoteId)
        assertNotNull("打开前应能定位服务器命中卡片", topBeforeOpen)

        compose.onAllNodes(remoteResult)[0].performClick()
        val editor = awaitResumedActivity(NativeNotesActivity::class.java)
        assertEquals("恢复后必须打开搜索命中的服务器笔记身份", remoteId, editor.intent.data?.lastPathSegment)
        assertEquals("导航必须携带当前查询词", "梯度", editor.intent.getStringExtra("native_note_search_query"))
        assertEquals("导航必须携带命中字段", "body", editor.intent.getStringExtra("native_note_search_field"))
        assertEquals("导航必须携带命中位置", 2, editor.intent.getIntExtra("native_note_search_index", -1))
        compose.waitUntil(30_000) {
            editor.model.notes.state.value.documents[remoteId]?.title == "服务器恢复的梯度笔记"
        }
        assertEquals(
            "服务器笔记必须恢复到本机后才可编辑，不能显示空白正文",
            listOf(firstBlock.string("id"), hitBlock.string("id")),
            editor.model.notes.state.value.documents.getValue(remoteId).blocks.map { it.string("id") },
        )
        val hitBlockId = hitBlock.string("id")
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasTestTag("note-search-hit-block-$hitBlockId"), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("note-search-hit-block-$hitBlockId", useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithTag("note-search-excerpt-$hitBlockId", useUnmergedTree = true)
            .assertTextContains("梯度", substring = true)
        compose.onAllNodes(
            hasTestTag("note-search-hit-block-${firstBlock.string("id")}"),
            useUnmergedTree = true,
        ).assertCountEquals(0)

        Espresso.pressBack()
        awaitResumedActivity(MainActivity::class.java)
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "返回后应保留同一关键词",
            compose.onAllNodes(hasTestTag("note-fulltext-search-query") and hasText("梯度"))
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回来源后搜索输入框不应重新获得焦点",
            compose.onAllNodes(hasTestTag("note-fulltext-search-query") and isFocused())
                .fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "返回后应保留恢复过的服务器命中",
            compose.onAllNodes(hasTestTag("note-fulltext-result-$remoteId")).fetchSemanticsNodes().isNotEmpty(),
        )
        val topAfterBack = resultTop(remoteId)
        assertNotNull("返回后服务器命中应仍在结果中", topAfterBack)
        assertTrue(
            "返回后应保持命中行位置：before=$topBeforeOpen after=$topAfterBack",
            kotlin.math.abs(topAfterBack!! - topBeforeOpen!!) <= 24f,
        )
    }

    @Test
    fun libraryClearsSearchResultsWhenTheAccountChanges() {
        val local = createNote("梯度实验记录", createdMillis = AT_2026_11_14_08_00, body = "本机笔记正文。")
        val aliceResult = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
        val bobResult = "cccccccc-cccc-4ccc-8ccc-cccccccccccc"
        val bobToken = "synthetic-second-account-access-token"
        startSyntheticSearchSession(local, aliceResult, secondAccount = bobToken to bobResult)

        fun submit() {
            compose.onNode(hasTestTag("notes-fulltext-open")).performScrollTo().performClick()
            compose.onNode(hasTestTag("note-fulltext-search-query") and hasSetTextAction())
                .performScrollTo().performTextReplacement("梯度")
            compose.onNode(hasTestTag("note-fulltext-search-submit")).performScrollTo().performClick()
        }

        submit()
        val previousResult = hasTestTag("note-fulltext-result-$aliceResult")
        compose.waitUntil(20_000) { compose.onAllNodes(previousResult).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(previousResult).performScrollTo().assertIsDisplayed()
        assertEquals(1, searchRequests.size)

        check(checkNotNull(searchTokens).saveTokens(
            accessToken = bobToken,
            refreshToken = "synthetic-second-account-refresh-token",
            expiresAt = "2099-01-01T00:00:00Z",
            serverUrl = checkNotNull(searchSettings).getBaseUrl(),
            ownerId = "dddddddd-dddd-4ddd-8ddd-dddddddddddd",
            ownerName = "合成搜索账号乙",
        ))
        compose.waitForIdle()
        compose.onNode(previousResult).assertDoesNotExist()
        assertEquals("换账号后不得自动提交上一账号的查询", 1, searchRequests.size)

        submit()
        val nextResult = hasTestTag("note-fulltext-result-$bobResult")
        compose.waitUntil(20_000) { compose.onAllNodes(nextResult).fetchSemanticsNodes().isNotEmpty() }
        compose.onNode(nextResult).performScrollTo().assertIsDisplayed()
        compose.onNode(previousResult).assertDoesNotExist()
        assertEquals(2, searchRequests.size)
        assertEquals("Bearer $bobToken", searchRequests[1].getHeader("Authorization"))
    }

    // --- A04-03 同词三序、后页失败重试与命中返回现场 -------------------------------------------

    @Test
    fun libraryFullTextSearchKeepsWordAcrossSortsPagesAndBack() {
        logLibraryEntryStage("paged-search-start")
        val local = createNote("梯度实验记录", createdMillis = AT_2026_11_14_08_00, body = "本机笔记正文。")
        val pageOneServerIds = (1..19).map(::syntheticServerNoteId)
        val secondPageId = syntheticServerNoteId(20)
        // 第二页命中也是本机可打开的真实笔记，才能核“命中返回”而不是只核结果卡片。
        createNote("第二页梯度记录", createdMillis = AT_2026_11_13_08_00, body = "第二页正文。", id = secondPageId)
        startSyntheticPagedSearchSession(local, pageOneServerIds, secondPageId)
        logLibraryEntryStage("paged-search-session-ready")

        compose.onNodeWithTag("notes-library").performScrollToIndex(0)
        compose.onNodeWithTag("notes-fulltext-open")
            .assertTextContains("全文搜索", substring = true)
            .performScrollTo()
            .performClick()
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodes(hasTestTag("note-fulltext-search-query") and hasSetTextAction())[0]
            .performScrollTo()
            .performTextReplacement("梯度")
        compose.onAllNodes(hasTestTag("note-fulltext-search-submit") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.waitUntil(30_000) {
            searchRequests.size == 1 &&
                searchResultIds().size == 20
        }
        logLibraryEntryStage("paged-search-first-page-loaded")
        assertSearchRequest(searchRequests[0], expectedSort = "relevance", expectedPage = "1")
        assertEquals("默认相关度应使用响应行序", pageOneServerIds + local, searchResultIds())

        // 1) 最近编辑：同一关键词重查，服务器给出另一行序。
        compose.onAllNodes(hasTestTag("note-fulltext-sort-RecentEdited") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.onAllNodes(hasTestTag("note-fulltext-search-submit") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.waitUntil(30_000) {
            searchRequests.size == 2 &&
                searchResultIds().firstOrNull() == pageOneServerIds[0] &&
                searchResultIds().getOrNull(1) == local
        }
        logLibraryEntryStage("paged-search-recent-edited-loaded")
        assertSearchRequest(searchRequests[1], expectedSort = "recent_edited", expectedPage = "1")
        assertEquals("最近编辑应使用响应行序", listOf(pageOneServerIds[0], local) + pageOneServerIds.drop(1), searchResultIds())

        // 2) 最近创建：同一关键词再查，服务器给出第三种行序。
        compose.onAllNodes(hasTestTag("note-fulltext-sort-RecentCreated") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.onAllNodes(hasTestTag("note-fulltext-search-submit") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.waitUntil(30_000) {
            searchRequests.size == 3 &&
                searchResultIds().firstOrNull() == local
        }
        logLibraryEntryStage("paged-search-recent-created-loaded")
        assertSearchRequest(searchRequests[2], expectedSort = "recent_created", expectedPage = "1")
        val createdOrder = listOf(local) + pageOneServerIds
        assertEquals("最近创建应使用响应行序", createdOrder, searchResultIds())

        // 3) 后页首次失败：保留第一页，给出可重试错误，不得把失败伪装成空结果。
        compose.onAllNodes(hasTestTag("note-fulltext-search-more") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.waitUntil(30_000) { searchRequests.size == 4 }
        assertEquals("加载更多必须续第 2 页", "2", searchRequests[3].requestUrl?.queryParameter("page"))
        assertEquals("加载更多沿用最近创建排序", "recent_created", searchRequests[3].requestUrl?.queryParameter("sort"))
        compose.waitUntil(30_000) {
            compose.onAllNodes(hasText("服务暂不可用（503）", substring = true)).fetchSemanticsNodes().isNotEmpty()
        }
        logLibraryEntryStage("paged-search-second-page-failed")
        assertEquals("后页失败应保留第一页的所有身份及行序", createdOrder, searchResultIds())
        assertTrue(
            "后页失败不得丢掉已加载的第一页：${visibleTexts()}",
            compose.onAllNodes(hasText("已加载 20 / 21 篇", substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "后页失败不得凭空显示第二页结果",
            compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().isEmpty(),
        )
        compose.onNode(hasTestTag("note-fulltext-search-error-details")).performScrollTo().performClick()
        val reference = hasTestTag("note-fulltext-search-error-reference")
        val errorDetails = compose.onAllNodes(hasAnyAncestor(reference), useUnmergedTree = true)
            .fetchSemanticsNodes().flatMap { it.config.getOrNull(SemanticsProperties.Text).orEmpty() }
            .map { it.text }
        assertTrue(errorDetails.contains("HTTP 503"))
        assertTrue(errorDetails.contains("服务端关联编号 $PAGE_TWO_CORRELATION"))
        val diagnosticId = errorDetails.single { it.startsWith("本机诊断编号 ") }
            .removePrefix("本机诊断编号 ")

        // 4) 重试只补第 2 页：按身份追加，不重复第一页，也不重发首页。
        compose.onAllNodes(hasTestTag("note-fulltext-search-retry") and hasClickAction())[0]
            .performScrollTo()
            .performClick()
        compose.waitUntil(30_000) {
            searchRequests.size == 5 &&
                compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().isNotEmpty()
        }
        logLibraryEntryStage("paged-search-second-page-retried")
        assertEquals("重试仍续第 2 页", "2", searchRequests[4].requestUrl?.queryParameter("page"))
        assertEquals("重试沿用最近创建排序", "recent_created", searchRequests[4].requestUrl?.queryParameter("sort"))
        assertEquals("重试沿用同一关键词", "梯度", searchRequests[4].requestUrl?.queryParameter("q"))
        assertTrue(
            "重试成功后应显示已加载页与总数：${visibleTexts()}",
            compose.onAllNodes(hasText("已加载 21 / 21 篇", substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
        assertEquals(
            "同一笔记不得重复追加",
            1,
            compose.onAllNodes(hasTestTag("note-fulltext-result-$local")).fetchSemanticsNodes().size,
        )
        assertEquals(
            "第二页笔记不得重复追加",
            1,
            compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().size,
        )
        assertEquals("续页结果按身份追加至第一页之后", createdOrder + secondPageId, searchResultIds())
        val logDir = File(context.filesDir, "logs")
        val relatedLogs = logDir.listFiles().orEmpty()
            .filter { it.isFile && it.extension == "jsonl" }
            .flatMap { file -> file.useLines { rows -> rows.filter { diagnosticId in it }.toList() } }
            .map(::JSONObject)
        val failureLog = relatedLogs.single { it.getString("tag") == NoteSearchRepository.SEARCH_FAILURE_LOG }
            .getJSONObject("details")
        assertEquals(diagnosticId, failureLog.getString("diagnosticId"))
        assertEquals(2, failureLog.getInt("page"))
        assertEquals(503, failureLog.getInt("httpStatus"))
        assertEquals(PAGE_TWO_CORRELATION, failureLog.getString("correlationId"))
        val retryLog = relatedLogs.single { it.getString("tag") == NoteSearchRepository.SEARCH_RETRY_LOG }
            .getJSONObject("details")
        assertEquals(diagnosticId, retryLog.getString("retryOf"))
        assertEquals(2, retryLog.getInt("page"))
        assertFalse(relatedLogs.any { "梯度" in it.toString() })

        // 5) 打开第二页命中再返回：页码、排序、查询和滚动位置都要保留。
        val hit = compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId") and hasClickAction())[0]
        hit.performScrollTo().assertIsDisplayed()
        compose.waitForIdle()
        val topBeforeOpen = resultTop(secondPageId)
        assertNotNull("打开前应能定位第二页命中", topBeforeOpen)
        logLibraryEntryStage("paged-search-open-second-page-hit")
        hit.performClick()
        val editor = awaitResumedActivity(NativeNotesActivity::class.java)
        logLibraryEntryStage("paged-search-editor-resumed")
        assertEquals("结果必须打开被返回的笔记身份", secondPageId, editor.intent.data?.lastPathSegment)
        assertEquals("导航必须携带当前查询词", "梯度", editor.intent.getStringExtra("native_note_search_query"))
        assertEquals("导航必须携带命中字段", "body", editor.intent.getStringExtra("native_note_search_field"))
        assertEquals("导航必须携带命中位置", 1, editor.intent.getIntExtra("native_note_search_index", -1))

        Espresso.pressBack()
        awaitResumedActivity(MainActivity::class.java)
        logLibraryEntryStage("paged-search-returned-to-library")
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-fulltext-search-panel")).fetchSemanticsNodes().isNotEmpty()
        }
        assertTrue(
            "返回后应保留同一关键词",
            compose.onAllNodes(hasTestTag("note-fulltext-search-query") and hasText("梯度"))
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回来源后搜索输入框不应重新获得焦点",
            compose.onAllNodes(hasTestTag("note-fulltext-search-query") and isFocused())
                .fetchSemanticsNodes().isEmpty(),
        )
        assertTrue(
            "返回后应保留最近创建排序",
            compose.onAllNodes(hasTestTag("note-fulltext-sort-RecentCreated") and androidx.compose.ui.test.isSelected())
                .fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回后应保留已加载的第 2 页",
            compose.onAllNodes(hasTestTag("note-fulltext-result-$secondPageId")).fetchSemanticsNodes().isNotEmpty(),
        )
        assertTrue(
            "返回后应保留已加载总数",
            compose.onAllNodes(hasText("已加载 21 / 21 篇", substring = true)).fetchSemanticsNodes().isNotEmpty(),
        )
        val topAfterBack = resultTop(secondPageId)
        assertNotNull("返回后第二页命中应仍在结果中", topAfterBack)
        assertTrue(
            "返回后应保持命中行位置：before=$topBeforeOpen after=$topAfterBack",
            kotlin.math.abs(topAfterBack!! - topBeforeOpen!!) <= 24f,
        )
        logLibraryEntryStage("paged-search-acceptance-complete")
    }

    @Test
    fun noteSearchRefreshesLoadedPagesWhenAReadHitStopsMatching() {
        val hit = createNote("末页梯度笔记", createdMillis = AT_2026_11_14_08_00, body = "梯度段落。")
        val firstPage = (1..20).map(::syntheticServerNoteId)
        val newHit = syntheticServerNoteId(21)
        val newLastPage = syntheticServerNoteId(22)
        val changed = AtomicBoolean(false)
        installSyntheticSearchServer(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                if (url?.encodedPath != "/api/v1/search") {
                    return jsonMock("""{"code":0,"data":null,"message":"ok","timestamp":"2026-12-01T00:00:00Z"}""")
                }
                searchRequests += request
                val page = checkNotNull(url.queryParameter("page")).toInt()
                val revised = changed.get()
                val ids = when {
                    page == 2 -> listOf(if (revised) newLastPage else hit)
                    revised -> listOf(newHit) + firstPage.dropLast(1)
                    else -> firstPage
                }
                return jsonMock(pagedSearchResponse(
                    query = url.queryParameter("q").orEmpty(),
                    match = url.queryParameter("match").orEmpty(),
                    sort = url.queryParameter("sort").orEmpty(),
                    page = page,
                    pageSize = 20,
                    ids = ids,
                    totalCount = 21,
                ))
            }
        })

        fun click(tag: String) = compose.onNode(hasTestTag(tag) and hasClickAction()).performScrollTo().performClick()
        val query = hasTestTag("note-fulltext-search-query") and hasSetTextAction()
        click("notes-fulltext-open")
        compose.onNode(query).performScrollTo().performTextReplacement("梯度")
        click("note-fulltext-match-Any")
        click("note-fulltext-sort-RecentCreated")
        click("note-fulltext-search-submit")
        compose.waitUntil(20_000) { searchResultIds() == firstPage }
        click("note-fulltext-search-more")
        compose.waitUntil(20_000) { searchResultIds() == firstPage + hit }
        click("note-fulltext-result-$hit")
        assertEquals(hit, awaitResumedActivity(NativeNotesActivity::class.java).intent.data?.lastPathSegment)

        changed.set(true)
        Espresso.pressBack()
        awaitResumedActivity(MainActivity::class.java)
        val expected = listOf(newHit) + firstPage.dropLast(1) + newLastPage
        val focusedQuery = query and isFocused()
        try {
            compose.waitUntil(20_000) {
                searchResultIds() == expected && compose.onAllNodes(focusedQuery).fetchSemanticsNodes().isNotEmpty()
            }
        } catch (_: ComposeTimeoutException) {
            throw AssertionError(
                "返回应显示最新两页并使原命中退出。期望 $expected，实际 ${searchResultIds()}。" +
                    "搜索框是否聚焦 ${compose.onAllNodes(focusedQuery).fetchSemanticsNodes().isNotEmpty()}。" +
                    "实际请求条件 ${searchRequests.map { it.requestUrl?.query }}。",
            )
        }
        compose.onNode(query and hasText("梯度")).assertIsDisplayed()
        compose.onNode(hasTestTag("note-fulltext-result-$hit")).assertDoesNotExist()
        compose.onNode(hasTestTag("note-fulltext-sort-RecentCreated") and androidx.compose.ui.test.isSelected())
            .assertExists()
        compose.onNode(hasTestTag("note-fulltext-match-Any") and androidx.compose.ui.test.isSelected()).assertExists()
    }

    // --- 装配辅助 ---------------------------------------------------------------------------

    private fun assertSearchRequest(request: RecordedRequest, expectedSort: String, expectedPage: String) {
        val url = checkNotNull(request.requestUrl) { "搜索请求缺少 URL" }
        assertEquals("搜索路径必须是契约中的笔记域搜索", "/api/v1/search", url.encodedPath)
        assertEquals("搜索词必须是用户输入的词", "梯度", url.queryParameter("q"))
        assertEquals("搜索范围必须限定笔记域", "note", url.queryParameter("scope"))
        assertEquals("匹配方式必须是全部包含", "all", url.queryParameter("match"))
        assertEquals("排序必须发给服务端", expectedSort, url.queryParameter("sort"))
        assertEquals("页码", expectedPage, url.queryParameter("page"))
        assertEquals("分页大小", "20", url.queryParameter("pageSize"))
        assertEquals(
            "默认范围应在每页保持稳定",
            "title,body,transcript,summary,overview,tags",
            url.queryParameter("noteFields"),
        )
        if (expectedPage == "1") {
            assertNull("首页不得携带旧结果版本", url.queryParameter("resultSetRevision"))
        } else {
            assertEquals("续页必须携带首页的结果版本", SEARCH_REVISION, url.queryParameter("resultSetRevision"))
        }
    }

    private fun searchResultIds(): List<String> =
        compose.onAllNodes(SemanticsMatcher("全文搜索结果卡片") {
            it.config.getOrNull(SemanticsProperties.TestTag)?.startsWith("note-fulltext-result-") == true
        }).fetchSemanticsNodes().map { it.config[SemanticsProperties.TestTag].removePrefix("note-fulltext-result-") }

    private fun resultTop(noteId: String): Float? =
        compose.onAllNodes(hasTestTag("note-fulltext-result-$noteId"))
            .fetchSemanticsNodes().firstOrNull()?.boundsInRoot?.top

    private fun syntheticServerNoteId(index: Int): String =
        java.lang.String.format("%08x-1111-4111-8111-%012x", index, index)

    /**
     * 合成服务器搜索：只把 [note] 与一条仅存在于服务器的结果作为笔记域命中返回，
     * 让“本机过滤”或“按序号取第一篇”都无法冒充正确身份。
     */
    private fun startSyntheticSearchSession(
        hitNoteId: String,
        serverNoteId: String,
        secondAccount: Pair<String, String>? = null,
        localHitIndex: Int = 1,
        serverHitIndex: Int = 2,
        remoteNote: SyntheticRemoteSearchNote? = null,
    ) {
        installSyntheticSearchServer(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                if (url?.encodedPath == "/api/v1/search") {
                    searchRequests += request
                    val resultId = if (secondAccount != null &&
                        request.getHeader("Authorization") == "Bearer ${secondAccount.first}") secondAccount.second else serverNoteId
                    return jsonMock(
                        searchResponse(
                            query = url.queryParameter("q") ?: "",
                            localNoteId = hitNoteId,
                            serverNoteId = resultId,
                            localHitIndex = localHitIndex,
                            serverHitIndex = serverHitIndex,
                        ),
                    )
                }
                if (remoteNote != null && url != null) {
                    when {
                        url.encodedPath == "/api/v1/native-notes" ->
                            return jsonMock(remoteNote.listResponse)
                        url.encodedPath == "/api/v1/native-notes/${remoteNote.noteId}/current" ->
                            return jsonMock(remoteNote.versionResponse)
                        url.encodedPath.startsWith("/api/v1/native-notes/versions/") &&
                            "/files/" in url.encodedPath -> {
                            val fileIndex = url.encodedPath.substringAfterLast('/').toIntOrNull()
                            val path = fileIndex?.let(remoteNote.fileOrder::getOrNull)
                                ?: return MockResponse().setResponseCode(404)
                            return MockResponse().setBody(okio.Buffer().write(remoteNote.files.getValue(path)))
                        }
                    }
                }
                return jsonMock("""{"code":0,"data":null,"message":"ok","timestamp":"2026-12-01T00:00:00Z"}""")
            }
        })
    }

    /** A04-03：同词三序与后页失败重试，由合成服务器按请求参数决定行序和首次失败。 */
    private fun startSyntheticPagedSearchSession(
        localNoteId: String,
        pageOneServerIds: List<String>,
        secondPageId: String,
    ) {
        val pageTwoAttempts = java.util.concurrent.atomic.AtomicInteger(0)
        installSyntheticSearchServer(object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                val url = request.requestUrl
                if (url?.encodedPath == "/api/v1/search") {
                    searchRequests += request
                    val page = url.queryParameter("page")?.toIntOrNull() ?: 1
                    val pageSize = url.queryParameter("pageSize")?.toIntOrNull() ?: 20
                    val sort = url.queryParameter("sort") ?: "relevance"
                    if (page >= 2 && pageTwoAttempts.incrementAndGet() == 1) {
                        return MockResponse().setResponseCode(503)
                            .setHeader("X-Correlation-Id", PAGE_TWO_CORRELATION)
                            .setHeader("Content-Type", "application/json")
                            .setBody(
                                """{"code":503,"data":null,"message":"合成服务暂不可用","timestamp":"2026-12-01T00:00:00Z"}""",
                            )
                    }
                    val ids = when {
                        page >= 2 -> listOf(secondPageId)
                        sort == "recent_edited" ->
                            listOf(pageOneServerIds[0], localNoteId) + pageOneServerIds.drop(1)
                        sort == "recent_created" -> listOf(localNoteId) + pageOneServerIds
                        else -> pageOneServerIds + localNoteId
                    }
                    return jsonMock(
                        pagedSearchResponse(
                            query = url.queryParameter("q") ?: "",
                            match = url.queryParameter("match") ?: "all",
                            sort = sort,
                            page = page,
                            pageSize = pageSize,
                            ids = ids,
                            totalCount = 21,
                        ),
                    )
                }
                return jsonMock("""{"code":0,"data":null,"message":"ok","timestamp":"2026-12-01T00:00:00Z"}""")
            }
        })
    }

    private data class SyntheticRemoteSearchNote(
        val noteId: String,
        val listResponse: String,
        val versionResponse: String,
        val fileOrder: List<String>,
        val files: Map<String, ByteArray>,
    )

    /**
     * A server-only note with a valid material package. The search result can
     * only open real content after `CloudNoteRepository.restore` validates the
     * list summary, current version, manifest and downloaded file hashes.
     */
    private fun syntheticRemoteSearchNote(
        noteId: String,
        title: String,
        blocks: List<JsonObject>,
    ): SyntheticRemoteSearchNote {
        val versionId = "eeeeeeee-eeee-4eee-8eee-eeeeeeeeeeee"
        val timestamp = "2026-12-01T00:00:00Z"
        val seed = NoteDocument.create()
        val note = seed.copy(
            source = JsonObject(
                seed.source + mapOf(
                    "id" to JsonPrimitive(noteId),
                    "title" to JsonPrimitive(title),
                    "revision" to JsonPrimitive(1L),
                    "blocks" to JsonArray(blocks),
                ),
            ),
        ).also { it.validate() }
        val noteBytes = note.source.toString().toByteArray(Charsets.UTF_8)
        val documentBytes = NoteFileStore(File(context.cacheDir, "synthetic-remote-search"))
            .markdown(note).toByteArray(Charsets.UTF_8)
        val input = NoteMaterialInput(versionId, AT_2026_11_14_08_00, note.source, emptyList())
        val inputJson = NoteJson.encodeToString(input)
        val inputBytes = inputJson.toByteArray(Charsets.UTF_8)
        val manifest = NoteMaterialManifest(
            versionId = versionId,
            noteId = noteId,
            revision = note.revision,
            inputSha256 = sha256(inputBytes),
            files = listOf(
                NoteMaterialFile(
                    path = "note.json",
                    kind = NoteMaterialKind.Document,
                    sha256 = sha256(noteBytes),
                    sizeBytes = noteBytes.size.toLong(),
                ),
                NoteMaterialFile(
                    path = "document.md",
                    kind = NoteMaterialKind.Markdown,
                    sha256 = sha256(documentBytes),
                    sizeBytes = documentBytes.size.toLong(),
                ),
            ),
        )
        val manifestJson = NoteJson.encodeToString(manifest)
        val limits = NoteMaterialUploadLimitsDto(
            maxFiles = 2_048,
            maxMetadataCharacters = 1_000_000,
            maxPendingVersions = 10,
            maxUserReservedBytes = Long.MAX_VALUE,
            maxVersionBytes = 64L * 1024 * 1024,
            maxVersionsPerUser = 10,
            partSizeBytes = 5 * 1024 * 1024,
            uploadExpiryHours = 24,
        )
        val uploadFiles = manifest.files.mapIndexed { index, file ->
            val partCount = ((file.sizeBytes + limits.partSizeBytes - 1) / limits.partSizeBytes)
                .toInt().coerceAtLeast(1)
            NoteMaterialUploadFileDto(
                index = index,
                kind = file.kind.name,
                partCount = partCount,
                path = file.path,
                sha256 = file.sha256,
                sizeBytes = file.sizeBytes,
                uploadedParts = (0 until partCount).toList(),
            )
        }
        val upload = NoteMaterialUploadDto(
            createdAt = timestamp,
            currentVersionId = versionId,
            expiresAt = "2099-01-01T00:00:00Z",
            files = uploadFiles,
            hasConflict = false,
            isCurrent = true,
            limits = limits,
            noteId = noteId,
            phase = "Uploaded",
            versionId = versionId,
        )
        val version = NoteMaterialVersionDto(inputJson, manifestJson, upload)
        val summary = NativeNoteSummaryDto(
            audio = NativeNoteRecordingSummaryDto(
                recordingCount = 0,
                sampleRate = 16_000,
                totalDurationMilliseconds = 0,
                totalSamples = 0,
            ),
            createdAt = timestamp,
            currentVersionId = versionId,
            hasConflict = false,
            lastModifiedAt = timestamp,
            noteId = noteId,
            processing = NativeNoteProcessingSummaryDto(
                organizationState = NoteProcessingChainState.NOTAPPLICABLE,
                state = NoteProcessingState.COMPLETED,
                transcriptionState = NoteProcessingChainState.SUCCEEDED,
                uploadCreatedAt = timestamp,
                uploadPhase = "Completed",
            ),
            title = title,
        )
        val listResponse = NoteJson.encodeToString(
            NativeNotePageDtoApiResponse(
                0,
                NativeNotePageDto(items = listOf(summary), offset = 0, total = 1),
                "ok",
                timestamp,
            ),
        )
        val versionResponse = NoteJson.encodeToString(
            NoteMaterialVersionDtoApiResponse(0, version, "ok", timestamp),
        )
        val files = linkedMapOf(
            "note.json" to noteBytes,
            "document.md" to documentBytes,
        )
        return SyntheticRemoteSearchNote(
            noteId = noteId,
            listResponse = listResponse,
            versionResponse = versionResponse,
            fileOrder = manifest.files.map { it.path },
            files = files,
        )
    }

    private fun sha256(bytes: ByteArray): String =
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(it) }

    private fun installSyntheticSearchServer(dispatcher: Dispatcher) {
        logLibraryEntryStage("synthetic-session-dependencies-start")
        val deps = EntryPointAccessors.fromApplication(context, SyncDepsEntryPoint::class.java)
        val settings = deps.serverSettingsStore()
        val tokens = deps.tokenManager()
        logLibraryEntryStage("synthetic-session-dependencies-ready")
        val server = MockWebServer()
        server.dispatcher = dispatcher
        logLibraryEntryStage("synthetic-session-server-start")
        server.start()
        logLibraryEntryStage("synthetic-session-server-started")
        searchMock = server
        oldBaseUrl = settings.getBaseUrl()
        oldSearchSession = tokens.snapshot()
        searchSettings = settings
        searchTokens = tokens
        logLibraryEntryStage("synthetic-session-previous-state-saved")
        val baseUrl = server.url("/api/v1/").toString()
        settings.setBaseUrl(baseUrl)
        logLibraryEntryStage("synthetic-session-server-selected")
        check(
            tokens.saveTokens(
                accessToken = SEARCH_TOKEN,
                refreshToken = SEARCH_REFRESH_TOKEN,
                expiresAt = "2099-01-01T00:00:00Z",
                serverUrl = baseUrl,
                ownerId = SEARCH_OWNER,
                ownerName = "合成搜索账号",
            ),
        ) { "合成搜索账号未能写入隔离会话" }
        logLibraryEntryStage("synthetic-session-account-saved")
    }

    private fun restoreSyntheticSearchSession() {
        logSearchReturnStage("restore-session-start")
        runCatching { searchMock?.shutdown() }
        logSearchReturnStage("restore-session-mock-stopped")
        val tokens = searchTokens
        val settings = searchSettings
        val previous = oldSearchSession
        val previousBaseUrl = oldBaseUrl
        runCatching {
            tokens?.clear()
            logSearchReturnStage("restore-session-tokens-cleared")
            val previousTokens = previous?.tokens
            val previousServer = previous?.serverIdentity
            val previousOwnerId = previous?.ownerId
            if (tokens != null && previousTokens != null && previousServer != null) {
                if (previousOwnerId != null) {
                    tokens.saveOwned(
                        previousTokens.accessToken,
                        previousTokens.refreshToken,
                        previousTokens.expiresAtUtcMillis,
                        previousServer,
                        previousOwnerId,
                        previous.ownerName,
                    )
                } else {
                    tokens.save(
                        previousTokens.accessToken,
                        previousTokens.refreshToken,
                        previousTokens.expiresAtUtcMillis,
                        previousServer,
                    )
                }
            }
            logSearchReturnStage("restore-session-credentials-restored")
            if (settings != null) {
                if (previousBaseUrl.isNullOrBlank()) {
                    context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                        .edit().remove("server_base_url").commit()
                } else {
                    settings.setBaseUrl(previousBaseUrl)
                }
            }
            logSearchReturnStage("restore-session-server-restored")
        }
        searchTokens = null
        searchSettings = null
        oldSearchSession = null
        oldBaseUrl = null
        logSearchReturnStage("restore-session-references-cleared")
        searchMock = null
        searchRequests.clear()
        logSearchReturnStage("restore-session-complete")
    }

    private fun jsonMock(body: String): MockResponse =
        MockResponse().setResponseCode(200)
            .setHeader("Content-Type", "application/json")
            .setBody(body)

    private fun searchResponse(
        query: String,
        localNoteId: String,
        serverNoteId: String,
        localHitIndex: Int = 1,
        serverHitIndex: Int = 2,
    ): String {
        val first = JSONObject()
            .put("id", localNoteId)
            .put("domain", "note")
            .put("moduleName", "笔记")
            .put("type", "note")
            .put("title", "梯度实验记录")
            .put("snippet", "服务器返回的正文命中片段。")
            .put("url", "/notes/$localNoteId")
            .put("sourceState", "server")
            .put("matchedFields", JSONArray().put("body"))
            .put(
                "fieldLocations",
                JSONArray().put(JSONObject().put("field", "body").put("label", "正文").put("index", localHitIndex)),
            )
        val second = JSONObject()
            .put("id", serverNoteId)
            .put("domain", "note")
            .put("moduleName", "笔记")
            .put("type", "note")
            .put("title", "梯度对照笔记")
            .put("snippet", "另一条只存在于服务器的命中。")
            .put("url", "/notes/$serverNoteId")
            .put("sourceState", "server")
            .put("matchedFields", JSONArray().put("body"))
            .put(
                "fieldLocations",
                JSONArray().put(JSONObject().put("field", "body").put("label", "正文").put("index", serverHitIndex)),
            )
        val items = JSONArray().put(first).put(second)
        val data = JSONObject()
            .put("query", query)
            .put("scope", "note")
            .put("match", "all")
            .put("noteFields", "title,body,transcript,summary,overview,tags")
            .put("sort", "relevance")
            .put("page", 1)
            .put("pageSize", 20)
            .put("totalCount", 2)
            .put("totalPages", 1)
            .put("resultSetRevision", SEARCH_REVISION)
            .put("generatedAt", "2026-12-01T00:00:00Z")
            .put("items", items)
            .put(
                "groups",
                JSONArray().put(
                    JSONObject()
                        .put("domain", "note")
                        .put("label", "笔记")
                        .put("totalCount", 2)
                        .put("items", JSONArray().put(first).put(second)),
                ),
            )
        return JSONObject()
            .put("code", 0)
            .put("data", data)
            .put("message", "ok")
            .put("timestamp", "2026-12-01T00:00:00Z")
            .toString()
    }

    /** A04-03 夹具：响应回显请求条件，行序由 [ids] 决定，用于核两种时间排序与续页。 */
    private fun pagedSearchResponse(
        query: String,
        match: String,
        sort: String,
        page: Int,
        pageSize: Int,
        ids: List<String>,
        totalCount: Int,
    ): String {
        val items = JSONArray().also { array -> ids.forEach { array.put(searchItem(it)) } }
        val totalPages = if (totalCount == 0) 0 else (totalCount + pageSize - 1) / pageSize
        val data = JSONObject()
            .put("query", query)
            .put("scope", "note")
            .put("match", match)
            .put("noteFields", "title,body,transcript,summary,overview,tags")
            .put("sort", sort)
            .put("page", page)
            .put("pageSize", pageSize)
            .put("totalCount", totalCount)
            .put("totalPages", totalPages)
            .put("resultSetRevision", SEARCH_REVISION)
            .put("generatedAt", "2026-12-01T00:00:00Z")
            .put("items", items)
            .put(
                "groups",
                JSONArray().put(
                    JSONObject()
                        .put("domain", "note")
                        .put("label", "笔记")
                        .put("totalCount", totalCount)
                        .put("items", items),
                ),
            )
        return JSONObject()
            .put("code", 0)
            .put("data", data)
            .put("message", "ok")
            .put("timestamp", "2026-12-01T00:00:00Z")
            .toString()
    }

    private fun searchItem(noteId: String): JSONObject = JSONObject()
        .put("id", noteId)
        .put("domain", "note")
        .put("moduleName", "笔记")
        .put("type", "note")
        .put("title", "梯度结果 ${noteId.takeLast(4)}")
        .put("snippet", "服务器返回的正文命中片段。")
        .put("url", "/notes/$noteId")
        .put("sourceState", "server")
        .put("matchedFields", JSONArray().put("body"))
        .put(
            "fieldLocations",
            JSONArray().put(JSONObject().put("field", "body").put("label", "正文").put("index", 1)),
        )

    private fun resultTexts(noteId: String): List<String> =
        compose.onAllNodes(hasAnyAncestor(hasTestTag("note-fulltext-result-$noteId")), useUnmergedTree = true)
            .fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
            }

    private fun logSearchReturnStage(stage: String) {
        Log.i("A02A04SearchReturn", stage)
    }

    private fun logLibraryEntryStage(stage: String) {
        Log.i("A02A04LibraryEntry", stage)
    }

    private fun <T : android.app.Activity> awaitResumedActivity(type: Class<T>): T {
        val deadline = System.currentTimeMillis() + 30_000
        while (System.currentTimeMillis() < deadline) {
            var found: T? = null
            InstrumentationRegistry.getInstrumentation().runOnMainSync {
                found = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance(type)
                    .firstOrNull()
            }
            if (found != null) return checkNotNull(found)
            Thread.sleep(100)
        }
        throw AssertionError("未等到 ${type.simpleName} 进入 RESUMED；当前可见：${visibleTexts()}")
    }

    /**
     * 合成创建态：经生产 [NoteFileStore.save] 一次写入 `note.json`，创建后不再更新，
     * 因此“创建后未编辑”的笔记其最后编辑必须与创建一致。后续真实编辑走 [editNote]。
     */
    private fun createNote(
        title: String,
        createdMillis: Long,
        body: String,
        id: String = newNoteId(),
    ): String {
        val seed = NoteDocument.create()
        val document = seed.copy(
            source = JsonObject(
                seed.source + mapOf(
                    "id" to JsonPrimitive(id),
                    "title" to JsonPrimitive(title),
                    "createdAtMillis" to JsonPrimitive(createdMillis),
                    // 合成夹具给“创建后未再编辑”的笔记一个已知的最后编辑时刻（等于创建时刻）。
                    "lastEditedAtMillis" to JsonPrimitive(createdMillis),
                    "blocks" to JsonArray(listOf(markdownBlock(body))),
                ),
            ),
        )
        document.validate()
        NoteFileStore(notesRoot).save(document)
        val id = document.id
        seededNotes += id
        runBlocking { notes.reload() }
        compose.waitUntil(20_000) { notes.state.value.documents[id]?.revision == document.revision }
        return id
    }

    private fun editNote(id: String, title: String, body: String) {
        editNoteRaw(id) { doc ->
            doc.copy(
                source = JsonObject(
                    doc.source + mapOf(
                        "title" to JsonPrimitive(title),
                        "blocks" to JsonArray(listOf(markdownBlock(body))),
                    ),
                ),
            )
        }
    }

    private fun runNoteUpdate(id: String, transform: (NoteDocument) -> NoteDocument) {
        compose.runOnUiThread { notes.update(id, transform) }
    }

    private fun editNoteRaw(id: String, transform: (NoteDocument) -> NoteDocument) {
        runNoteUpdate(id, transform)
        compose.waitUntil(20_000) {
            val doc = notes.state.value.documents[id]
            doc != null && notes.state.value.savedRevisions[id] == doc.revision
        }
    }

    private fun deleteNote(id: String) {
        File(notesRoot, id).deleteRecursively()
        File(File(notesRoot, ".edit-history"), "$id.json").delete()
        seededNotes -= id
    }

    private fun seedRecording(
        noteId: String,
        seconds: Int,
        phase: RecordingPhase,
        damaged: Boolean = false,
    ) {
        val store = RecordingFileStore(recordingsRoot)
        val engine = RecordingEngine(store, RecordingPolicy(), noteId = noteId)
        val block = ShortArray(RecordingPolicy.SAMPLE_RATE)
        repeat(seconds) { engine.append(block, block.size) }
        if (phase == RecordingPhase.Paused) engine.pause() else engine.finish()
        seededRecordings += engine.session.id
        if (damaged) store.save(engine.session.copy(problem = RecordingProblem.Damaged))
    }

    /** 真实仓库只在一次真实的开始/结束录音后重读归档；0 样本探针不改变任何笔记的累计值。 */
    private fun reloadArchivesThroughProductionPath(probeNoteId: String) {
        compose.runOnUiThread { recordings.start(noteId = probeNoteId) }
        compose.waitUntil(10_000) { recordings.state.value.session?.noteId == probeNoteId }
        recordings.state.value.session?.id?.let { seededRecordings += it }
        compose.runOnUiThread { recordings.finish() }
        compose.waitUntil(10_000) { !recordings.state.value.active }
    }

    private fun startLiveRecording(noteId: String) {
        compose.runOnUiThread { recordings.start(noteId = noteId) }
        compose.waitUntil(10_000) {
            recordings.state.value.session?.noteId == noteId && recordings.state.value.active
        }
        recordings.state.value.session?.id?.let { if (it !in seededRecordings) seededRecordings += it }
    }

    private fun appendSeconds(seconds: Int) {
        val block = ShortArray(RecordingPolicy.SAMPLE_RATE)
        compose.runOnUiThread { repeat(seconds) { recordings.append(block, block.size) } }
        compose.waitForIdle()
    }

    private fun scrollToRow(id: String) {
        val list = compose.onAllNodes(hasTestTag("notes-library"))
        if (list.fetchSemanticsNodes().isEmpty()) return
        runCatching { list[0].performScrollToNode(hasTestTag("note-open-$id")) }
        compose.waitForIdle()
    }

    /**
     * 按目标行 ID 滚入可见区，并等到该行的语义节点真正挂载；LazyColumn 未挂载时
     * [rowTexts] 会返回空列表，不能据此判定“无录音/零时长”。
     */
    private fun mountRow(id: String) {
        scrollToRow(id)
        compose.waitUntil(20_000) {
            compose.onAllNodes(hasTestTag("note-open-$id"), useUnmergedTree = true)
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.waitForIdle()
    }

    private fun rowTexts(id: String): List<String> {
        val nodes = compose.onAllNodes(hasAnyAncestor(hasTestTag("note-open-$id")), useUnmergedTree = true)
            .fetchSemanticsNodes()
        return nodes.flatMap { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text }
        }
    }

    private fun inRow(rowId: String, text: String): SemanticsNodeInteraction? {
        val matcher = hasText(text, substring = true) and hasAnyAncestor(hasTestTag("note-open-$rowId"))
        val nodes = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
        return if (nodes.isEmpty()) null else compose.onAllNodes(matcher, useUnmergedTree = true)[0]
    }

    private fun inRowContaining(rowId: String, predicate: (String) -> Boolean): SemanticsNodeInteraction? {
        val matcher = hasAnyAncestor(hasTestTag("note-open-$rowId"))
        val nodes = compose.onAllNodes(matcher, useUnmergedTree = true).fetchSemanticsNodes()
        val index = nodes.indexOfFirst { node ->
            node.config.getOrNull(SemanticsProperties.Text).orEmpty().any { predicate(it.text) }
        }
        return if (index < 0) null else compose.onAllNodes(matcher, useUnmergedTree = true)[index]
    }

    private fun firstClickable(text: String): SemanticsNodeInteraction? {
        val matcher = hasText(text, substring = true) and hasClickAction()
        return if (compose.onAllNodes(matcher).fetchSemanticsNodes().isEmpty()) null
        else compose.onAllNodes(matcher)[0]
    }

    private fun clickableTexts(limit: Int = 24): List<String> =
        compose.onAllNodes(hasClickAction(), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node ->
                node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } +
                    node.config.getOrNull(SemanticsProperties.ContentDescription).orEmpty()
            }
            .distinct()
            .take(limit)

    private fun visibleTexts(limit: Int = 32): List<String> =
        compose.onAllNodes(hasAnyText(), useUnmergedTree = true).fetchSemanticsNodes()
            .flatMap { node -> node.config.getOrNull(SemanticsProperties.Text).orEmpty().map { it.text } }
            .distinct()
            .take(limit)

    private fun hasAnyText() =
        SemanticsMatcher("has text") { it.config.getOrNull(SemanticsProperties.Text) != null }

    /** 取“创建/最后编辑”各自之后的时间值；标签与值可能同节点也可能分行。 */
    private fun bothTimes(texts: List<String>, label: String): Pair<String, String> {
        val joined = texts.joinToString("\n")
        val createdIndex = joined.indexOf("创建")
        val editedIndex = joined.indexOf("最后编辑")
        if (createdIndex < 0 || editedIndex < 0) {
            throw AssertionError("${label}行缺少创建或最后编辑的可见时间值：$texts")
        }
        val createdSlice = if (createdIndex < editedIndex) {
            joined.substring(createdIndex + "创建".length, editedIndex)
        } else {
            joined.substring(createdIndex + "创建".length)
        }
        val editedSlice = joined.substring(editedIndex + "最后编辑".length)
        val created = timeToken(createdSlice)
        val edited = timeToken(editedSlice)
        if (created == null || edited == null) {
            throw AssertionError("${label}行缺少创建或最后编辑的可见时间值：$texts")
        }
        return created to edited
    }

    private fun timeToken(text: String): String? {
        val patterns = listOf(
            Regex("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}[ T]\\d{1,2}:\\d{2}"),
            Regex("\\d{1,2}月\\d{1,2}日\\s*\\d{1,2}:\\d{2}"),
            Regex("\\d{1,2}月\\d{1,2}日"),
            Regex("\\d{1,2}:\\d{2}"),
        )
        for (pattern in patterns) {
            pattern.find(text)?.value?.let { return it.trim() }
        }
        return text.lineSequence().map { it.trim() }
            .filter { it.isNotEmpty() && it != "创建" && it != "最后编辑" }
            .firstOrNull()
            ?.trimStart('：', ':', '·')
            ?.trim()
            ?.takeIf { it.isNotEmpty() }
    }

    private fun selectSort(label: String) {
        val direct = firstClickable(label)
        if (direct != null) {
            direct.performClick()
            compose.waitForIdle()
            return
        }
        val opener = firstClickable("排序")
        assertNotNull(
            "列表没有用户可见的排序选择（$label）；实际可点击文本：${clickableTexts()}",
            opener,
        )
        opener!!.performClick()
        compose.waitForIdle()
        val option = firstClickable(label)
        assertNotNull("排序菜单没有用户可见的“$label”选项；实际可点击文本：${clickableTexts()}", option)
        option!!.performClick()
        compose.waitForIdle()
    }

    private fun assertRowAbove(message: String, upper: String, lower: String) {
        val upperTop = compose.onAllNodes(hasTestTag("note-open-$upper"), useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot.top
        val lowerTop = compose.onAllNodes(hasTestTag("note-open-$lower"), useUnmergedTree = true)[0]
            .fetchSemanticsNode().boundsInRoot.top
        assertTrue("$message（上=$upperTop 下=$lowerTop）", upperTop < lowerTop)
    }

    private fun rowShowsSeconds(id: String, seconds: Long): Boolean =
        durationValues(rowTexts(id).joinToString("\n")).contains(seconds)

    private fun durationValues(text: String): Set<Long> {
        val cleaned = text
            .replace(Regex("(\\d{4}年)?\\d{1,2}月\\d{1,2}日\\s*\\d{1,2}:\\d{2}"), " ")
            .replace(Regex("(\\d{4}年)?\\d{1,2}月\\d{1,2}日"), " ")
            .replace(Regex("\\d{4}[-/]\\d{1,2}[-/]\\d{1,2}[ T]\\d{1,2}:\\d{2}"), " ")
        val values = mutableSetOf<Long>()
        Regex("(\\d{1,2}):(\\d{2}):(\\d{2})").findAll(cleaned).forEach { match ->
            values += match.groupValues[1].toLong() * 3600 +
                match.groupValues[2].toLong() * 60 + match.groupValues[3].toLong()
        }
        Regex("(\\d+)\\s*小时\\s*(\\d+)\\s*分钟").findAll(cleaned).forEach { match ->
            values += match.groupValues[1].toLong() * 3600 + match.groupValues[2].toLong() * 60
        }
        Regex("(\\d+)\\s*小时").findAll(cleaned).forEach { match ->
            values += match.groupValues[1].toLong() * 3600
        }
        Regex("(\\d+)\\s*分钟\\s*(\\d+)\\s*秒").findAll(cleaned).forEach { match ->
            values += match.groupValues[1].toLong() * 60 + match.groupValues[2].toLong()
        }
        Regex("(\\d+)\\s*分钟").findAll(cleaned).forEach { match ->
            values += match.groupValues[1].toLong() * 60
        }
        Regex("(\\d+)\\s*秒").findAll(cleaned).forEach { match ->
            values += match.groupValues[1].toLong()
        }
        Regex("(\\d{1,2}):(\\d{2})").findAll(cleaned).forEach { match ->
            values += match.groupValues[1].toLong() * 60 + match.groupValues[2].toLong()
        }
        return values
    }

    private companion object {
        const val SEARCH_TOKEN = "synthetic-note-search-access-token"
        const val SEARCH_REVISION = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val SEARCH_REFRESH_TOKEN = "synthetic-note-search-refresh-token"
        const val SEARCH_OWNER = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
        const val PAGE_TWO_CORRELATION = "a4020000000000000000000000000503"
        const val AT_2026_11_01_09_00 = 1_793_523_600_000L
        const val AT_2026_11_13_08_00 = 1_794_556_800_000L
        const val AT_2026_11_14_08_00 = 1_794_643_200_000L
        const val AT_2026_11_15_08_00 = 1_794_729_600_000L
        const val AT_2026_11_16_08_00 = 1_794_816_000_000L
        const val AT_2026_11_17_08_00 = 1_794_902_400_000L
        const val AT_2026_11_17_09_00 = 1_794_906_000_000L
        const val AT_2026_11_17_10_00 = 1_794_909_600_000L
        const val AT_2026_11_17_11_00 = 1_794_913_200_000L
        const val AT_2026_11_18_08_00 = 1_794_988_800_000L
        const val AT_2026_11_19_08_00 = 1_795_075_200_000L
        const val AT_2026_11_20_09_00 = 1_795_165_200_000L
    }
}

