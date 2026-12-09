package com.pim.app.notes

import android.os.SystemClock
import androidx.compose.ui.test.hasTestTag
import java.io.File
import java.security.MessageDigest
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SearchRecordingRestoreIsolatedTest : IsolatedSearchActivityFixture() {
    @Test
    fun reopeningTheSameHitRetriesBodyInstallationWithoutLosingRecordedBytes() {
        val golden = qa("search-seed", mapOf("owner" to "notes-qa-alice", "kind" to "web-continuation",
            "token" to "Canonical"))
        val id = golden.getString("noteId")
        require(validNoteId(id))
        val root = File(context.noBackupFilesDir, "notes")
        val archive = File(context.noBackupFilesDir, "cloud-recording-archives/" + id)
        val store = NoteFileStore(root)
        assertFalse("the test installation must not already have the cloud note", File(root, id).exists())
        assertFalse("the test installation must not already have its recordings", archive.exists())
        val unrelated = NoteDocument.create().withTitle("保全对照")
        store.installCloudDocument(unrelated, emptyMap())
        val existingManifest = File(root, unrelated.id + "/note.json")
        val beforeBytes = existingManifest.readBytes()

        login("notes-qa-alice")
        openSearch()
        submit("Canonical mixed materials")
        awaitResults(setOf(id))
        val notesModel = model
        val staging = File(root, ".cloud-staging")
        if (staging.exists()) {
            check(staging.isDirectory && staging.listFiles()?.isEmpty() == true && staging.delete())
        }
        val sentinel = "isolated staging fault".toByteArray()
        check(staging.createNewFile())
        try {
            staging.writeBytes(sentinel)
            val initialReads = summary().getInt("currentReads")
            openResult(id)
            awaitRestoreAttempt(initialReads, notesModel)
            assertFalse("a failed installation must leave the editor closed",
                compose.onAllNodes(hasTestTag("note-document")).fetchSemanticsNodes().isNotEmpty())
            assertFalse(File(root, id).exists())
            assertArrayEquals(beforeBytes, existingManifest.readBytes())
            assertArrayEquals(sentinel, staging.readBytes())
        } finally {
            if (staging.isFile && staging.readBytes().contentEquals(sentinel)) check(staging.delete())
        }
        record("recording-first-failure", org.json.JSONObject().put("bodyInstalled", false)
            .put("archivePresent", archive.exists()).put("priorBytesIntact", true))
        val readsAtRetry = summary().getInt("currentReads")
        openResult(id)
        awaitRestoreAttempt(readsAtRetry, notesModel)
        assertTrue("解除 staging 故障后，同一命中应恢复正文和原录音；实际提示：" + notesModel.message.value,
            File(root, id + "/note.json").isFile)
        compose.waitUntil(15_000) { compose.onAllNodes(hasTestTag("note-document")).fetchSemanticsNodes().isNotEmpty() }
        val restored = store.read(id)
        assertEquals(golden.getString("title"), restored.title)
        assertEquals(NoteJson.parseToJsonElement(golden.getJSONArray("blocks").toString()),
            restored.source.getValue("blocks"))
        val files = golden.getJSONArray("files")
        var recordings = 0
        var materials = 0
        for (index in 0 until files.length()) {
            val descriptor = files.getJSONObject(index)
            val path = descriptor.getString("path")
            val file = when {
                path.startsWith("recordings/") -> File(archive, path).also { recordings++ }
                path.startsWith("assets/") -> File(File(root, id), path).also { materials++ }
                else -> continue
            }
            val digest = MessageDigest.getInstance("SHA-256").digest(file.readBytes()).joinToString("") { "%02x".format(it) }
            assertEquals("原件与服务端清单应逐字节对应", descriptor.getString("sha256"), digest)
        }
        assertTrue(recordings > 0 && materials > 0)
        assertArrayEquals(beforeBytes, existingManifest.readBytes())
    }

    private fun awaitRestoreAttempt(priorReads: Int, notesModel: NotesViewModel) {
        val deadline = SystemClock.elapsedRealtime() + 20_000
        while (summary().getInt("currentReads") <= priorReads && SystemClock.elapsedRealtime() < deadline) {
            SystemClock.sleep(100)
        }
        assertTrue("详情读取应到达隔离服务", summary().getInt("currentReads") > priorReads)
        compose.waitUntil(20_000) { !notesModel.busy.value }
    }
}
