package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.core.network.BoundUploadSession
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * A04-06 business rules without a device or network:
 *
 * - only note bodies with an unambiguous owner/server proof enter an account's cache;
 * - the current device body replaces the synced text and is marked "正在同步";
 * - a pending frozen snapshot is usable even when the editable note file is gone;
 * - online overlays drop replaced server-only body hits and preserve other fields.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteSearchOfflineCacheTest {
    @get:Rule val temp = TemporaryFolder()

    private val root: File get() = temp.root
    private val notes get() = NoteFileStore(File(root, "notes"))
    private val bindings get() = NoteSearchBindingStore(File(root, "note-search-bindings"))
    private val localSearch get() = NoteLocalSearchRepository(root, bindings)
    private val materials get() = NoteMaterialStore.at(root)
    private val jobs get() = NoteUploadStore.at(root)

    private val server = "https://pim.example"
    private val ownerA = "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa"
    private val ownerB = "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb"
    private val bindingA get() = BoundUploadSession(server, ownerA)
    private val bindingB get() = BoundUploadSession(server, ownerB)

    @Test
    fun offlineSearchUsesOnlyTheCurrentAccountAndServerProvenBodyCache() {
        val noteA = note("11111111-1111-4111-8111-111111111111", "梯度甲", "甲的梯度正文", created = 1_000, edited = 2_000)
        val noteB = note("22222222-2222-4222-8222-222222222222", "梯度乙", "乙的梯度正文", created = 3_000, edited = 4_000)
        val unbound = note("33333333-3333-4333-8333-333333333333", "梯度未绑定", "无归属的梯度正文", created = 5_000)
        val otherServer = note(
            "dddddddd-0000-4000-8000-000000000001",
            "梯度另一服务器",
            "另一服务器的梯度正文",
            created = 6_000,
        )
        notes.save(noteA)
        notes.save(noteB)
        notes.save(unbound)
        notes.save(otherServer)
        bindings.bind(noteA.id, bindingA, syncedRevision = noteA.revision)
        bindings.bind(noteB.id, bindingB, syncedRevision = noteB.revision)
        bindings.bind(
            otherServer.id,
            BoundUploadSession("https://other.example", ownerA),
            syncedRevision = otherServer.revision,
        )

        val entriesA = localSearch.entriesNow(bindingA)
        assertEquals("只应包含甲账号且同一服务器可证明归属的缓存", listOf(noteA.id), entriesA.map { it.noteId })
        val hitsA = searchLocalNoteEntries(entriesA, "梯度", NoteSearchMatch.All, NoteSearchSort.RecentEdited)
        assertEquals(listOf(noteA.id), hitsA.map { it.noteId })
        assertTrue("标题或正文命中必须给出可定位字段", hitsA.single().fields.any { it.field == "body" })
        assertFalse("已同步缓存不得误标正在同步", hitsA.single().syncState == NoteSearchSyncState.Syncing)

        val entriesB = localSearch.entriesNow(bindingB)
        assertEquals("不得把甲账号缓存混入乙账号", listOf(noteB.id), entriesB.map { it.noteId })
        assertTrue(searchLocalNoteEntries(entriesB, "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance)
            .none { it.noteId == noteA.id })
    }

    @Test
    fun editedCurrentBodyReplacesSyncedTextAndIsMarkedSyncing() {
        val original = note(
            "44444444-4444-4444-8444-444444444444",
            "梯度实验",
            "周四复核",
            created = 1_000,
            edited = 2_000,
            revision = 1,
        )
        notes.save(original)
        bindings.bind(original.id, bindingA, syncedRevision = original.revision)
        val edited = original.withBlocks(listOf(markdownBlock("周五复核")))
            .nextRevision()
            .withLastEditedAt(3_000)
        notes.save(edited)

        val entries = localSearch.entriesNow(bindingA)
        assertEquals(1, entries.size)
        assertTrue("正文已改但尚未上传，必须标为待同步", entries.single().pendingSync)

        val friday = searchLocalNoteEntries(entries, "周五", NoteSearchMatch.All, NoteSearchSort.RecentEdited)
        assertEquals("改后的正文必须参与匹配", original.id, friday.single().noteId)
        assertEquals(NoteSearchSyncState.Syncing, friday.single().syncState)
        assertTrue("被替换的原稿文字不得继续命中", searchLocalNoteEntries(
            entries,
            "周四",
            NoteSearchMatch.All,
            NoteSearchSort.RecentEdited,
        ).isEmpty())
    }

    @Test
    fun pendingFrozenSnapshotIsSearchableWithoutACurrentNoteFile() {
        val draft = note(
            "55555555-5555-4555-8555-555555555555",
            "离线草稿",
            "离线新增的梯度观察",
            created = 1_000,
        )
        uploadJob(draft, bindingA, NoteUploadPhase.WaitingForNetwork)
        File(File(root, "notes"), draft.id).deleteRecursively()

        val entries = localSearch.entriesNow(bindingA)
        assertEquals("冻结快照本身带 owner/server，可用作断网缓存", listOf(draft.id), entries.map { it.noteId })
        assertTrue(entries.single().pendingSync)
        assertEquals("冻结快照的编辑时间应回读 updatedAtMillis", 1_000L, entries.single().lastEditedAtMillis)
        val hit = searchLocalNoteEntries(entries, "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance).single()
        assertEquals(NoteSearchSyncState.Syncing, hit.syncState)
        assertEquals("正文", hit.fields.single().label)
    }

    @Test
    fun unboundAndAmbiguousCopiesAreNeverMixedIntoAnyAccount() {
        val unbound = note(
            "66666666-6666-4666-8666-666666666666",
            "无绑定", "梯度无绑定正文", created = 1_000,
        )
        val ambiguous = note(
            "77777777-7777-4777-8777-777777777777",
            "双绑定", "梯度双绑定正文", created = 2_000,
        )
        notes.save(unbound)
        notes.save(ambiguous)
        uploadJob(ambiguous, bindingA, NoteUploadPhase.Uploaded)
        uploadJob(ambiguous, bindingB, NoteUploadPhase.Uploaded)

        assertTrue("仅凭 noteId 不能证明归属，未绑定稿不得进入甲", localSearch.entriesNow(bindingA)
            .none { it.noteId == unbound.id })
        assertTrue("仅凭 noteId 不能证明归属，未绑定稿不得进入乙", localSearch.entriesNow(bindingB)
            .none { it.noteId == unbound.id })
        assertTrue("同一 noteId 有两个账号的上传绑定时不得猜测", localSearch.entriesNow(bindingA)
            .none { it.noteId == ambiguous.id })
        assertTrue("同一 noteId 有两个账号的上传绑定时不得猜测", localSearch.entriesNow(bindingB)
            .none { it.noteId == ambiguous.id })
    }

    @Test
    fun markerAndUploadJobThatDisagreeOnTheOwnerAreExcluded() {
        val conflicting = note(
            "aaaaaaaa-0000-4000-8000-000000000002",
            "冲突归属", "梯度冲突归属正文", created = 1_000,
        )
        notes.save(conflicting)
        bindings.bind(conflicting.id, bindingA)
        uploadJob(conflicting, bindingB, NoteUploadPhase.Uploaded)

        assertTrue("标记与上传任务互相矛盾时不能猜给甲", localSearch.entriesNow(bindingA)
            .none { it.noteId == conflicting.id })
        assertTrue("标记与上传任务互相矛盾时不能猜给乙", localSearch.entriesNow(bindingB)
            .none { it.noteId == conflicting.id })
    }

    @Test
    fun staleFailedJobDoesNotKeepANewerUploadedRevisionPending() {
        val first = note(
            "bbbbbbbb-0000-4000-8000-000000000001",
            "梯度修订",
            "第一版梯度",
            created = 1_000,
            edited = 2_000,
            revision = 1,
        )
        notes.save(first)
        uploadJob(first, bindingA, NoteUploadPhase.Failed)
        val second = first.withBlocks(listOf(markdownBlock("第二版梯度")))
            .nextRevision()
            .withLastEditedAt(3_000)
        notes.save(second)
        uploadJob(second, bindingA, NoteUploadPhase.Uploaded)

        val entry = localSearch.entriesNow(bindingA).single()
        assertFalse("旧的失败任务不能覆盖更新版本的已上传状态", entry.pendingSync)
        val hit = searchLocalNoteEntries(listOf(entry), "第二版", NoteSearchMatch.All, NoteSearchSort.RecentEdited)
            .single()
        assertEquals(NoteSearchSyncState.None, hit.syncState)
    }

    @Test
    fun pendingOverlayAddsLocallyMatchingHitAndKeepsServerOwnedFields() {
        val pendingX = entry(
            noteId = "88888888-8888-4888-8888-888888888888",
            title = "梯度实验",
            body = "周五复核",
        )
        val pendingY = entry(
            noteId = "99999999-9999-4999-8999-999999999999",
            title = "本机新标题",
            body = "与查询无关的本机正文",
        )
        val server = NoteSearchPage(
            items = listOf(
                hit(
                    noteId = pendingY.noteId,
                    title = "服务端旧标题",
                    snippet = "周五总结",
                    fields = listOf(NoteSearchField("summary", "总结")),
                ),
            ),
            totalCount = 1,
            page = 1,
            pageSize = 20,
            totalPages = 1,
        )

        val overlaid = applyPendingLocalSearchOverlay(
            server = server,
            pending = listOf(pendingX, pendingY),
            query = "周五",
            match = NoteSearchMatch.All,
        )

        assertEquals(listOf(pendingY.noteId, pendingX.noteId), overlaid.items.map { it.noteId })
        assertEquals(2, overlaid.totalCount)
        val y = overlaid.items.first { it.noteId == pendingY.noteId }
        assertTrue("服务端总结命中不能被本机正文覆盖掉", y.fields.any { it.field == "summary" })
        assertTrue("本机待同步笔记也要标正在同步", y.syncState == NoteSearchSyncState.Syncing)
        assertEquals("命中保留服务端字段时，标题仍须显示本机最新文字", "本机新标题", y.title)
        val x = overlaid.items.first { it.noteId == pendingX.noteId }
        assertEquals("周五复核", x.snippet)
        assertEquals(NoteSearchSyncState.Syncing, x.syncState)
        assertTrue(x.localCache)
    }

    @Test
    fun syncedEntryTurnsOverlaidBadgeToSyncedWithoutDroppingTheHit() {
        val noteId = "cccccccc-0000-4000-8000-000000000001"
        val pending = entry(noteId, "梯度实验", "周五复核")
        val overlaid = hit(
            noteId = noteId,
            title = pending.title,
            snippet = pending.blocks.single().text,
            fields = listOf(NoteSearchField("body", "正文", 1)),
        ).copy(syncState = NoteSearchSyncState.Syncing, localCache = true)

        val stillPending = updateSyncedLocalSearchHits(listOf(overlaid), listOf(pending))
        assertEquals(NoteSearchSyncState.Syncing, stillPending.single().syncState)

        val synced = updateSyncedLocalSearchHits(
            listOf(overlaid),
            listOf(pending.copy(pendingSync = false)),
        ).single()
        assertEquals("同步完成后命中保留，只更新状态", overlaid.noteId, synced.noteId)
        assertEquals(NoteSearchSyncState.Synced, synced.syncState)
    }

    @Test
    fun pendingOverlayDropsServerHitWhoseOnlyTextWasReplacedLocally() {
        val noteId = "aaaaaaaa-0000-4000-8000-000000000001"
        val pending = entry(noteId, "梯度实验", "周五复核")
        val server = NoteSearchPage(
            items = listOf(
                hit(
                    noteId = noteId,
                    title = "梯度实验",
                    snippet = "周四复核",
                    fields = listOf(NoteSearchField("body", "正文", 1)),
                ),
            ),
            totalCount = 1,
            page = 1,
            pageSize = 20,
            totalPages = 1,
        )

        val overlaid = applyPendingLocalSearchOverlay(
            server = server,
            pending = listOf(pending),
            query = "周四",
            match = NoteSearchMatch.All,
        )

        assertTrue("被本机改写的原正文不得继续命中", overlaid.items.isEmpty())
        assertEquals(0, overlaid.totalCount)
        assertEquals(0, overlaid.totalPages)
    }

    private fun note(
        id: String,
        title: String,
        body: String,
        created: Long,
        edited: Long? = null,
        revision: Long = 0,
    ): NoteDocument {
        val seed = NoteDocument.create()
        val document = NoteDocument(
            JsonObject(
                seed.source + mapOf(
                    "id" to JsonPrimitive(id),
                    "title" to JsonPrimitive(title),
                    "revision" to JsonPrimitive(revision),
                    "createdAtMillis" to JsonPrimitive(created),
                    "lastEditedAtMillis" to JsonPrimitive(edited ?: created),
                    "blocks" to JsonArray(listOf(markdownBlock(body))),
                ),
            ),
        )
        document.validate()
        return document
    }

    private fun entry(noteId: String, title: String, body: String): LocalNoteSearchEntry =
        LocalNoteSearchEntry(
            noteId = noteId,
            title = title,
            blocks = listOf(LocalNoteSearchBlock(1, body)),
            createdAtMillis = 1_000,
            lastEditedAtMillis = 2_000,
            pendingSync = true,
            binding = bindingA,
        )

    private fun hit(
        noteId: String,
        title: String,
        snippet: String,
        fields: List<NoteSearchField>,
    ): NoteSearchHit = NoteSearchHit(
        noteId = noteId,
        title = title,
        snippet = snippet,
        fields = fields,
        field = fields.firstOrNull()?.field,
        index = fields.firstOrNull()?.index,
        updatedAt = null,
    )

    private fun uploadJob(document: NoteDocument, binding: BoundUploadSession, phase: NoteUploadPhase): NoteUploadJob {
        val input = materials.create(document, emptyList())
        materials.prepare(input.id)
        val snapshot = materials.uploadSnapshot(input.id)
        val job = jobs.create(snapshot, binding.serverIdentity, binding.ownerId, "合成账号")
        if (phase != NoteUploadPhase.Queued) {
            jobs.update(job.id) {
                it.copy(
                    phase = phase,
                    uploadedBytes = if (phase in setOf(NoteUploadPhase.Uploaded, NoteUploadPhase.Conflict)) {
                        it.totalBytes
                    } else {
                        0
                    },
                )
            }
        }
        return jobs.read(job.id)
    }
}
