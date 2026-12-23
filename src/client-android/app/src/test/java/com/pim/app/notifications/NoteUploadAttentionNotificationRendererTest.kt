package com.pim.app.notifications

import android.app.Application
import android.app.Notification
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.app.notes.NativeNotesActivity
import com.pim.app.notes.NoteUploadJob
import com.pim.app.notes.NoteUploadPhase
import com.pim.core.network.BoundUploadSession
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteUploadAttentionNotificationRendererTest {
    private val binding = BoundUploadSession(
        serverIdentity = "https://notes.example.test",
        ownerId = "11111111-1111-4111-8111-111111111111",
    )

    @Test
    fun attentionCountAggregatesActionableJobsAcrossAccounts() {
        val jobs = listOf(
            job(NoteUploadPhase.NeedsLogin),
            job(NoteUploadPhase.Failed),
            job(NoteUploadPhase.Conflict),
            job(NoteUploadPhase.WaitingForNetwork),
            job(NoteUploadPhase.Uploaded),
            job(NoteUploadPhase.Failed, ownerId = "22222222-2222-4222-8222-222222222222"),
            job(NoteUploadPhase.Failed, serverIdentity = "https://other.example.test"),
        )

        assertEquals(5, uploadAttentionCount(jobs))
    }

    @Test
    fun foregroundAttentionOnlyUpdatesAnExistingNotification() {
        assertFalse(shouldPublishUploadAttention(isAppVisible = true, notificationAlreadyActive = false))
        assertTrue(shouldPublishUploadAttention(isAppVisible = true, notificationAlreadyActive = true))
        assertTrue(shouldPublishUploadAttention(isAppVisible = false, notificationAlreadyActive = false))
    }

    @Test
    fun uploadHistoryWarnsWhenManualAttentionJobsBelongToAnotherAccount() {
        val ownJob = job(NoteUploadPhase.Failed)
        val hiddenJob = job(
            NoteUploadPhase.Conflict,
            ownerId = "22222222-2222-4222-8222-222222222222",
        )
        assertTrue(
            hasHiddenManualAttentionJobs(listOf(ownJob, hiddenJob), binding),
        )
        assertFalse(
            hasHiddenManualAttentionJobs(listOf(ownJob), binding),
        )
        assertTrue(hasHiddenManualAttentionJobs(listOf(ownJob), currentBinding = null))
    }

    @Test
    fun notificationShowsOnlyTheAggregatedCount() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val notification = NoteUploadAttentionNotificationRenderer.build(context, count = 2)
        val text = notification.extras.getCharSequence(Notification.EXTRA_TEXT).toString()

        assertEquals("笔记上传需要处理", notification.extras.getCharSequence(Notification.EXTRA_TITLE))
        assertEquals("有 2 项材料上传需要处理", text)
        assertNotNull(notification.contentIntent)
        assertTrue((notification.flags and Notification.FLAG_AUTO_CANCEL) != 0)
    }

    @Test
    fun nativeNotesIntentCarriesTheUploadHistoryEntryFlag() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val intent = NativeNotesActivity.intent(context, openUploadHistory = true)

        assertTrue(intent.getBooleanExtra(NativeNotesActivity.OPEN_UPLOAD_HISTORY, false))
    }

    private fun job(
        phase: NoteUploadPhase,
        ownerId: String = binding.ownerId,
        serverIdentity: String = binding.serverIdentity,
    ) = NoteUploadJob(
        id = UUID.randomUUID().toString(),
        versionId = UUID.randomUUID().toString(),
        noteId = UUID.randomUUID().toString(),
        revision = 1,
        serverIdentity = serverIdentity,
        ownerId = ownerId,
        ownerName = "",
        inputSha256 = "a".repeat(64),
        manifestSha256 = "b".repeat(64),
        baseVersionId = null,
        createdAtMillis = 1,
        phase = phase,
        uploadedBytes = if (phase == NoteUploadPhase.Conflict || phase == NoteUploadPhase.Uploaded) 1 else 0,
        totalBytes = 1,
    )
}
