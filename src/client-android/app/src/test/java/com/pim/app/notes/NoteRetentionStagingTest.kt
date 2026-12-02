package com.pim.app.notes

import java.io.File
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class NoteRetentionStagingTest {
    @get:Rule val temp = TemporaryFolder()

    @Test fun recoverRestoresPendingCopyAndPreservesBothOnNameCollision() = runBlocking {
        val id = UUID.randomUUID().toString()
        val note = File(temp.root, id).apply { mkdirs() }
        File(note, "note.json").writeText("old", Charsets.UTF_8)
        val first = NoteRetentionStaging.stage(temp.root, id)!!
        assertTrue(NoteRetentionStaging.recover(temp.root).problems.isEmpty())
        assertEquals("old", File(temp.root, "$id/note.json").readText(Charsets.UTF_8))
        assertFalse(first.exists())

        val second = NoteRetentionStaging.stage(temp.root, id)!!
        File(temp.root, id).mkdirs()
        File(temp.root, "$id/note.json").writeText("new", Charsets.UTF_8)
        val problems = NoteRetentionStaging.recover(temp.root).problems

        assertEquals("new", File(temp.root, "$id/note.json").readText(Charsets.UTF_8))
        val preserved = File(temp.root, ".retention-recovery/${second.name}")
        assertEquals("old", File(preserved, "note.json").readText(Charsets.UTF_8))
        assertTrue(problems.any { it.contains("两份均保留") })
        val reason = File(temp.root, ".retention-recovery/${second.name}.reason.txt")
        assertTrue(reason.isFile)
        assertTrue(reason.readText(Charsets.UTF_8).contains("同名稿已存在"))
    }

    @Test fun recoverDeletingCopyNeverRestoresItAsCompleteOriginal() = runBlocking {
        val id = UUID.randomUUID().toString()
        val staging = File(temp.root, ".retention-staging").apply { mkdirs() }
        val deleting = File(staging, "$id.${UUID.randomUUID()}.deleting").apply { mkdirs() }
        File(deleting, "note.json").writeText("half", Charsets.UTF_8)

        val report = NoteRetentionStaging.recoverLocked(temp.root, delete = { false })

        assertFalse("已提交删除的残件不能回到正式目录", File(temp.root, id).exists())
        assertTrue(deleting.isDirectory)
        assertTrue(report.problems.any { it.contains("已提交清理") })
        val entry = report.entries.single { it.id == id }
        assertTrue(entry.committed)
        assertFalse(entry.succeeded)
        assertTrue("失败必须报告真实剩余字节", entry.remainingBytes > 0)
        assertEquals(0L, entry.deletedBytes)
        assertTrue(File(staging, "${deleting.name}.reason.txt").isFile)

        val resumed = NoteRetentionStaging.recoverLocked(temp.root)
        assertTrue(resumed.problems.isEmpty())
        val recovered = resumed.entries.single { it.id == id }
        assertTrue(recovered.succeeded)
        assertEquals(entry.remainingBytes, recovered.deletedBytes)
        assertEquals(entry.remainingFiles, recovered.deletedFiles)
        assertFalse(deleting.exists())
    }

    @Test fun recoverWaitsForAnActiveCleanupLock() = runBlocking {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val holder = launch(Dispatchers.Default) {
            NoteRetentionStaging.withCleanupLock {
                entered.complete(Unit)
                release.await()
            }
        }
        entered.await()
        val recovering = async(Dispatchers.Default) { NoteRetentionStaging.recover(temp.root) }
        delay(150)
        assertFalse("恢复不能与正在进行的 stage/discard 重叠", recovering.isCompleted)
        release.complete(Unit)
        holder.join()
        assertTrue(recovering.await().problems.isEmpty())
    }

    @Test fun incompleteDiscardReportsOnlyActuallyRemovedBytes() {
        val id = UUID.randomUUID().toString()
        val note = File(temp.root, id).apply { mkdirs() }
        File(note, "first.bin").writeBytes(ByteArray(7) { it.toByte() })
        File(note, "second.bin").writeBytes(ByteArray(11) { it.toByte() })
        val staged = NoteRetentionStaging.stage(temp.root, id)!!

        val outcome = NoteRetentionStaging.discard(staged) { deleting ->
            File(deleting, "first.bin").delete()
            false
        }

        assertTrue(outcome is NoteRetentionStaging.DiscardOutcome.Incomplete)
        val incomplete = outcome as NoteRetentionStaging.DiscardOutcome.Incomplete
        assertEquals(1, incomplete.deletedFiles)
        assertEquals(7L, incomplete.deletedBytes)
        assertEquals(1, incomplete.remainingFiles)
        assertEquals(11L, incomplete.remainingBytes)
    }
}
