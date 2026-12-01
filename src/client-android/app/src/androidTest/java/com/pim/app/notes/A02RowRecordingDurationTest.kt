package com.pim.app.notes

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.material3.Text
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.unit.dp
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingRepository
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import java.io.File
import java.util.UUID
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/**
 * A02-03 / A02-04 逐篇录音摘要的具名仪器断言。
 *
 * 数据身份全部来自本机生产数据：真实 [RecordingEngine] 写出 `noBackupFilesDir/recordings` 下的
 * WAV 与 manifest，读取经过生产 [RecordingRepository] / [RecordingFileStore]。
 * 65 秒是原文「45 分钟 + 20 分钟 = 1 小时 5 分」的合法量纲缩小（同一比例），不是 65 分钟。
 *
 * 本用例覆盖逐篇摘要实现与行内组件 [NoteRecordingLine]；共享列表 `NoteLibraryScreen.kt` 的
 * 接线由 #118 原岗完成，接线后同样的组件会在生产列表行内渲染。
 */
class A02RowRecordingDurationTest {
    @get:Rule val compose = createComposeRule()

    private val app: Application
        get() = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as Application
    private val recordingsRoot: File
        get() = File(app.noBackupFilesDir, "recordings")
    private val seeded = mutableListOf<String>()
    private val repositories = mutableListOf<RecordingRepository>()

    @Before
    fun resetRecordingStore() {
        recordingsRoot.deleteRecursively()
    }

    @After
    fun cleanUp() {
        repositories.forEach { repository -> runCatching { repository.finish() } }
        repositories.clear()
        seeded.forEach { File(recordingsRoot, it).deleteRecursively() }
        seeded.clear()
        recordingsRoot.deleteRecursively()
    }

    @Test
    fun libraryRowSumsThisNotesSessionsAt65SecondsAndIgnoresOtherNotesAfterReopen() {
        val target = UUID.randomUUID().toString()
        val other = UUID.randomUUID().toString()
        seed(target, 45)
        seed(target, 20, RecordingPhase.Paused)
        seed(other, 10)

        val repository = openRepository()
        val summary = noteRecordingSummary(target, repository.state.value)
        assertEquals("录音 00:01:05", summary.line)
        assertEquals(65_000L, summary.durationMillis)
        assertNotEquals("另一篇的 10 秒不得串入", 75_000L, summary.durationMillis)
        assertEquals("录音 00:00:10", noteRecordingSummary(other, repository.state.value).line)

        val state = mutableStateOf(repository.state.value)
        compose.setContent {
            PimTheme {
                Column {
                    NoteRecordingLine(target, state.value)
                    NoteRecordingLine(other, state.value)
                }
            }
        }
        assertLine(target, "录音 00:01:05")
        assertLine(other, "录音 00:00:10")

        // 模拟关闭后重开：新仓库实例只从本机归档清单重读，同一篇仍为 65 秒且不串篇。
        val reopened = openRepository()
        compose.runOnIdle { state.value = reopened.state.value }
        assertLine(target, "录音 00:01:05")
        assertLine(other, "录音 00:00:10")
    }

    @Test
    fun libraryRowGrowsWhileRecordingFreezesOnPauseAndContinuesAfterResume() {
        val target = UUID.randomUUID().toString()
        seed(target, 45)
        seed(target, 20)

        val repository = openRepository()
        compose.setContent {
            val current by repository.state.collectAsState()
            PimTheme { NoteRecordingLine(target, current) }
        }
        assertLine(target, "录音 00:01:05")

        compose.runOnUiThread { repository.start(noteId = target) }
        compose.waitUntil(10_000) {
            repository.state.value.session?.noteId == target && repository.state.value.active
        }
        repository.state.value.session?.id?.let { seeded += it }
        appendSeconds(repository, 20)
        compose.waitUntil(10_000) {
            noteRecordingSummary(target, repository.state.value).durationMillis == 85_000L
        }
        assertLine(target, "正在录音 00:01:25")

        compose.runOnUiThread { repository.pause() }
        compose.waitUntil(10_000) { repository.state.value.session?.phase == RecordingPhase.Paused }
        assertLine(target, "录音已暂停 00:01:25")
        val paused = noteRecordingSummary(target, repository.state.value)
        Thread.sleep(2_500)
        compose.waitForIdle()
        assertEquals(
            "暂停期间不得按墙钟增加",
            paused,
            noteRecordingSummary(target, repository.state.value),
        )
        assertLine(target, "录音已暂停 00:01:25")

        compose.runOnUiThread { repository.resume() }
        compose.waitUntil(10_000) {
            repository.state.value.session?.phase == RecordingPhase.Recording
        }
        appendSeconds(repository, 5)
        compose.waitUntil(10_000) {
            noteRecordingSummary(target, repository.state.value).durationMillis == 90_000L
        }
        assertLine(target, "正在录音 00:01:30")

        compose.runOnUiThread { repository.finish() }
        compose.waitUntil(10_000) { !repository.state.value.active }
        assertLine(target, "录音 00:01:30")
        val finished = noteRecordingSummary(target, repository.state.value)
        assertEquals(90_000L, finished.durationMillis)
        assertNotEquals("结束后的当前会话与归档只能计一次", 115_000L, finished.durationMillis)
    }

    @Test
    fun libraryRowDistinguishesNoRecordingFromUnreadableAndMeasured() {
        val silent = UUID.randomUUID().toString()
        val unreadable = UUID.randomUUID().toString()
        val measured = UUID.randomUUID().toString()
        val partiallyUnreadable = UUID.randomUUID().toString()
        seed(unreadable, 30, problem = RecordingProblem.Damaged)
        seed(measured, 90)
        seed(partiallyUnreadable, 45)
        seed(partiallyUnreadable, 30, problem = RecordingProblem.Damaged)

        val repository = openRepository()
        val state = mutableStateOf(repository.state.value)
        compose.setContent {
            PimTheme {
                Column {
                    NoteRecordingLine(silent, state.value)
                    NoteRecordingLine(unreadable, state.value)
                    NoteRecordingLine(measured, state.value)
                    NoteRecordingLine(partiallyUnreadable, state.value)
                }
            }
        }

        assertLine(silent, "无录音")
        assertLine(unreadable, "录音读取失败，原始文件保留")
        assertFalse(
            "读取失败不得显示成无录音",
            noteRecordingSummary(unreadable, state.value).line.contains("无录音"),
        )
        assertFalse(
            "读取失败不得显示 0 秒",
            noteRecordingSummary(unreadable, state.value).line.contains("00:00:00"),
        )
        assertLine(measured, "录音 00:01:30")
        assertLine(partiallyUnreadable, "录音 00:00:45 · 部分录音读取失败")

        val notYetRead = noteRecordingSummary(silent, RecordingState())
        assertEquals("录音信息读取中", notYetRead.line)
    }

    /**
     * 列表滚动/重读的组件级证据：宿主是测试内的 LazyColumn，生产 `NoteLibraryScreen` 的列表接线
     * 由 #118 原岗完成；接线后同一组件进入真实列表。
     */
    @Test
    fun libraryRowKeepsTheSameSummaryAfterScrollingAwayAndBack() {
        val target = UUID.randomUUID().toString()
        seed(target, 45)
        seed(target, 20)
        val repository = openRepository()
        val state = mutableStateOf(repository.state.value)
        compose.setContent {
            PimTheme {
                LazyColumn(Modifier.testTag("recording-scroll-host")) {
                    repeat(40) { index ->
                        item { Text("滚动填充行 $index", Modifier.padding(24.dp)) }
                    }
                    item { NoteRecordingLine(target, state.value) }
                }
            }
        }

        val list = compose.onNodeWithTag("recording-scroll-host")
        list.performScrollToNode(hasTestTag("note-duration-$target"))
        assertLine(target, "录音 00:01:05")
        list.performScrollToIndex(0)
        list.performScrollToNode(hasTestTag("note-duration-$target"))
        assertLine(target, "录音 00:01:05")
    }

    private fun openRepository(): RecordingRepository {
        val repository = RecordingRepository(app)
        repository.initialize()
        repositories += repository
        return repository
    }

    private fun seed(
        noteId: String,
        seconds: Int,
        phase: RecordingPhase = RecordingPhase.Completed,
        problem: RecordingProblem? = null,
    ) {
        val store = RecordingFileStore(recordingsRoot)
        val engine = RecordingEngine(store, RecordingPolicy(), noteId = noteId)
        val block = ShortArray(RecordingPolicy.SAMPLE_RATE)
        repeat(seconds) { engine.append(block, block.size) }
        if (phase == RecordingPhase.Paused) engine.pause() else engine.finish()
        if (problem != null) store.save(engine.session.copy(problem = problem))
        seeded += engine.session.id
    }

    private fun appendSeconds(repository: RecordingRepository, seconds: Int) {
        val block = ShortArray(RecordingPolicy.SAMPLE_RATE)
        compose.runOnUiThread {
            repeat(seconds) { repository.append(block, block.size) }
        }
        compose.waitForIdle()
    }

    private fun assertLine(noteId: String, expected: String) {
        compose.onNodeWithTag("note-duration-$noteId", useUnmergedTree = true)
            .assertTextEquals(expected)
    }
}
