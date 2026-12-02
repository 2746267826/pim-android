package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.app.recording.RecordingEngine
import com.pim.app.recording.RecordingFileStore
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingPolicy
import com.pim.app.recording.RecordingProblem
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import java.io.File
import java.util.UUID
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteRecordingSummaryTest {
    @get:Rule val folder = TemporaryFolder()

    private fun store() = RecordingFileStore(folder.root)

    private fun seed(
        noteId: String,
        seconds: Int,
        phase: RecordingPhase = RecordingPhase.Completed,
        problem: RecordingProblem? = null,
    ): RecordingSession {
        val engine = RecordingEngine(store(), RecordingPolicy(), noteId = noteId)
        val block = ShortArray(RecordingPolicy.SAMPLE_RATE)
        repeat(seconds) { engine.append(block, block.size) }
        if (phase == RecordingPhase.Paused) engine.pause() else engine.finish()
        if (problem != null) store().save(engine.session.copy(problem = problem))
        return engine.session
    }

    private fun state(live: RecordingSession? = null): RecordingState {
        val archives = store().archives(recover = true)
        return RecordingState(
            session = live ?: archives.firstOrNull()?.session,
            archives = archives,
            initialized = true,
        )
    }

    @Test
    fun sumsOneNotesSessionsByIdentityAt45Plus20SecondsAndKeepsOtherNotesOut() {
        val target = UUID.randomUUID().toString()
        val other = UUID.randomUUID().toString()
        seed(target, 45)
        seed(target, 20, RecordingPhase.Paused)
        seed(other, 10)

        val targetSummary = noteRecordingSummary(target, state())
        assertEquals("录音 00:01:05", targetSummary.line)
        assertEquals(65_000L, targetSummary.durationMillis)
        assertEquals(2, targetSummary.recordingCount)
        assertNotEquals(75_000L, targetSummary.durationMillis)

        val otherSummary = noteRecordingSummary(other, state())
        assertEquals("录音 00:00:10", otherSummary.line)
        assertEquals(10_000L, otherSummary.durationMillis)
    }

    @Test
    fun liveSessionGrowsThenPauseHoldsAndResumeContinues() {
        val target = UUID.randomUUID().toString()
        seed(target, 45)
        seed(target, 20)
        val beforeLive = state()

        val engine = RecordingEngine(store(), RecordingPolicy(), noteId = target)
        val block = ShortArray(RecordingPolicy.SAMPLE_RATE)
        repeat(20) { engine.append(block, block.size) }
        val recordingState = beforeLive.copy(session = engine.session)
        assertEquals("正在录音 00:01:25", noteRecordingSummary(target, recordingState).line)
        assertEquals(85_000L, noteRecordingSummary(target, recordingState).durationMillis)

        engine.pause()
        val paused = beforeLive.copy(session = engine.session)
        val pausedSummary = noteRecordingSummary(target, paused)
        assertEquals("录音已暂停 00:01:25", pausedSummary.line)
        Thread.sleep(2_000)
        assertEquals(
            "暂停期间不得按墙钟增长",
            pausedSummary.durationMillis,
            noteRecordingSummary(target, paused).durationMillis,
        )

        engine.resume()
        repeat(5) { engine.append(block, block.size) }
        assertEquals(
            "恢复后继续增长为 85 + 5 = 90 秒",
            "正在录音 00:01:30",
            noteRecordingSummary(target, beforeLive.copy(session = engine.session)).line,
        )

        engine.finish()
        val finished = RecordingState(
            session = engine.session,
            archives = store().archives(recover = false),
            initialized = true,
        )
        val finishedSummary = noteRecordingSummary(target, finished)
        assertEquals("录音 00:01:30", finishedSummary.line)
        assertEquals(90_000L, finishedSummary.durationMillis)
        assertNotEquals("同一身份只能计一次", 115_000L, finishedSummary.durationMillis)
    }

    @Test
    fun reopenedArchiveReadKeepsTheSamePerNoteDuration() {
        val target = UUID.randomUUID().toString()
        seed(target, 45)
        seed(target, 20, RecordingPhase.Paused)

        val first = noteRecordingSummary(target, state())
        val reopened = noteRecordingSummary(target, state())
        assertEquals("录音 00:01:05", first.line)
        assertEquals(first, reopened)
    }

    @Test
    fun distinguishesNoRecordingFromUnreadableAndMeasured() {
        val silent = UUID.randomUUID().toString()
        val unreadable = UUID.randomUUID().toString()
        val measured = UUID.randomUUID().toString()
        seed(unreadable, 30, problem = RecordingProblem.Damaged)
        seed(measured, 90)

        val current = state()
        val silentSummary = noteRecordingSummary(silent, current)
        assertEquals("无录音", silentSummary.line)
        assertEquals(NoteRecordingState.None, silentSummary.state)

        val unreadableSummary = noteRecordingSummary(unreadable, current)
        assertEquals("录音读取失败，原始文件保留", unreadableSummary.line)
        assertEquals(NoteRecordingState.Unreadable, unreadableSummary.state)
        assertFalse("读取失败不得显示成无录音", unreadableSummary.line.contains("无录音"))
        assertFalse("读取失败不得显示 0 秒", unreadableSummary.line.contains("00:00:00"))

        val measuredSummary = noteRecordingSummary(measured, current)
        assertEquals("录音 00:01:30", measuredSummary.line)
        assertEquals(90_000L, measuredSummary.durationMillis)
    }

    @Test
    fun readingStateIsNotReportedAsNoRecording() {
        val summary = noteRecordingSummary(UUID.randomUUID().toString(), RecordingState())
        assertEquals(NoteRecordingState.Reading, summary.state)
        assertEquals("录音信息读取中", summary.line)
    }

    @Test
    fun unparsableArchiveStaysUnattributedInsteadOfClaimingNoRecordingForEveryNote() {
        val silent = UUID.randomUUID().toString()
        val brokenFolder = File(folder.root, UUID.randomUUID().toString())
        check(brokenFolder.mkdirs())
        File(brokenFolder, "manifest.json").writeText("{ 这不是合法的录音清单 }")

        val current = state()
        assertEquals(1, unattributedRecordingArchives(current))
        assertEquals("无录音", noteRecordingSummary(silent, current).line)
    }

    @Test
    fun goodSessionsRemainMeasuredAndFlagThePartialReadFailure() {
        val target = UUID.randomUUID().toString()
        seed(target, 45)
        seed(target, 30, problem = RecordingProblem.Damaged)

        val summary = noteRecordingSummary(target, state())
        assertEquals(NoteRecordingState.Recorded, summary.state)
        assertEquals("录音 00:00:45 · 部分录音读取失败", summary.line)
        assertEquals(45_000L, summary.durationMillis)
        assertEquals(1, summary.unreadableCount)
    }
}
