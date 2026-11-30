package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import com.pim.app.recording.RecordingArchive
import com.pim.app.recording.RecordingChunk
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/**
 * A02/A04 首批业务断言（真实用户路径，只走当前仓已存在的入口参数）。
 *
 * 这些断言在当前 head 上必须先 RED：用户看不清双时间/排序、累计录音时长、
 * 同步行与状态行的上下关系、失败后就地重试，以及从列表进入全文搜索的入口。
 * 断言写到“用户能看到什么”，不复制实现细节；实现转绿后同一批断言必须保持。
 */
class A02A04AcceptanceRedTest {
    @get:Rule val compose = createComposeRule()

    private fun note(title: String) = NoteDocument.create().withTitle(title)

    private fun lintState(vararg notes: NoteDocument, loaded: Boolean = true, loadFailed: Boolean = false) = NotesState(
        loaded = loaded,
        loadFailed = loadFailed,
        entries = notes.map { NoteEntry(it.id, it.title, damaged = false) },
        documents = notes.associateBy { it.id },
    )

    @Test
    fun libraryShowsCreatedAndEditedTimesAndBothSortChoices() {
        val earlyCreatedLateEdited = note("梯度推导练习")
        val lateCreatedUntouched = note("梯度实验记录")
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = lintState(earlyCreatedLateEdited, lateCreatedUntouched),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        // 排序必须可切换：默认最近编辑在前，可选最近创建在前。
        compose.onNodeWithTag("notes-sort-recent-edited").assertIsDisplayed()
        compose.onNodeWithTag("notes-sort-recent-created").assertIsDisplayed()
        // 每篇同时显示创建与最后编辑，并分别标明含义。
        compose.onNodeWithTag("note-created-${earlyCreatedLateEdited.id}").assertIsDisplayed()
        compose.onNodeWithTag("note-edited-${earlyCreatedLateEdited.id}").assertIsDisplayed()
        compose.onNodeWithText("创建", substring = true).assertIsDisplayed()
        compose.onNodeWithText("最后编辑", substring = true).assertIsDisplayed()
    }

    @Test
    fun libraryAccumulatesRecordingDurationAcrossSessionsAndKeepsItOnPause() {
        val target = note("课堂录音")
        val paused = RecordingSession(
            id = "00000000-0000-4000-8000-0000000000c1",
            createdAtMillis = 3,
            phase = RecordingPhase.Paused,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 20L * 60 * 16_000)),
            noteId = target.id,
        )
        val earlier = RecordingSession(
            id = "00000000-0000-4000-8000-0000000000c2",
            createdAtMillis = 1,
            phase = RecordingPhase.Completed,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 45L * 60 * 16_000)),
            noteId = target.id,
        )
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = lintState(target),
                    selectedId = null,
                    recording = RecordingState(
                        session = paused,
                        initialized = true,
                        archives = listOf(RecordingArchive(id = earlier.id, session = earlier)),
                    ),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        // 45 分 + 20 分 = 1 小时 5 分；暂停期间保持同一个累计值，不能显示 0 或只显示最近一段。
        compose.onNodeWithTag("note-duration-${target.id}").assertIsDisplayed()
        compose.onNodeWithText("1:05:00", substring = true).assertIsDisplayed()
    }

    @Test
    fun libraryKeepsNoRecordingDistinctFromUnreadableNote() {
        val silent = note("纯文字笔记")
        val damaged = note("损坏记录")
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(
                        loaded = true,
                        entries = listOf(
                            NoteEntry(silent.id, silent.title),
                            NoteEntry(damaged.id, damaged.title, damaged = true),
                        ),
                        documents = mapOf(silent.id to silent),
                    ),
                    selectedId = null,
                    recording = RecordingState(initialized = true),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        // 确认没有录音时保留“无录音”提示；读取失败的那篇不得写成“无录音”。
        compose.onNodeWithTag("note-duration-${silent.id}").assertIsDisplayed()
        compose.onNodeWithText("无录音", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("note-duration-${damaged.id}").assertDoesNotExist()
    }

    @Test
    fun libraryStacksSyncLineAboveStatusLineAndKeepsRecordingVisible() {
        val target = note("同步失败的录音笔记")
        val session = RecordingSession(
            id = "00000000-0000-4000-8000-0000000000d1",
            createdAtMillis = 1,
            phase = RecordingPhase.Recording,
            chunks = listOf(RecordingChunk(segment = 1, index = 1, samples = 16_000)),
            noteId = target.id,
        )
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = lintState(target),
                    selectedId = null,
                    recording = RecordingState(session = session, initialized = true),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        val sync = compose.onNodeWithTag("note-sync-line-${target.id}").assertIsDisplayed().fetchSemanticsNode()
        val status = compose.onNodeWithTag("note-status-line-${target.id}").assertIsDisplayed().fetchSemanticsNode()
        // 右侧同步信息在上、状态标签在下；两者右对齐。
        assertTrue(sync.boundsInRoot.top < status.boundsInRoot.top)
        assertEquals(sync.boundsInRoot.right.toDouble(), status.boundsInRoot.right.toDouble(), 1.0)
        // 正在录音必须持续可见。
        compose.onNodeWithText("正在录音", substring = true).assertIsDisplayed()
    }

    @Test
    fun libraryLoadFailureOffersInPlaceRetry() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = NotesState(loaded = false, loadFailed = true),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        // 首次读取失败必须给具体原因和就地“重试”入口，而不是让用户重新打开页面。
        compose.onNodeWithTag("notes-load-retry").assertIsDisplayed()
    }

    @Test
    fun libraryOpensFullTextSearchFromTheNoteList() {
        compose.setContent {
            PimTheme {
                NoteLibraryScreen(
                    state = lintState(note("梯度实验记录")),
                    selectedId = null,
                    recording = RecordingState(),
                    busy = false,
                    onCreate = {},
                    onOpen = {},
                    onExit = null,
                )
            }
        }

        compose.onNodeWithTag("notes-fulltext-open").assertIsDisplayed()
    }
}
