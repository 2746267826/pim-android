package com.pim.app.notes

import com.pim.app.TestPimApp
import com.pim.core.network.BoundUploadSession
import java.io.File
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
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
    fun cachedBodyHitOpensTheSameDocumentOrdinalAsTheServer() {
        val document = note(
            "eeeeeeee-0000-4000-8000-000000000003",
            "混合材料",
            "开头",
            created = 1_000,
        ).withBlocks(listOf(markdownBlock("开头"), inkBlock(320f), markdownBlock("第三块梯度")))
        notes.save(document)
        bindings.bind(document.id, bindingA)

        val hit = searchLocalNoteEntries(
            localSearch.entriesNow(bindingA), "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance,
        ).single()
        assertEquals(3, hit.index)
        val landing = resolveNoteSearchLanding(document, NativeNoteSearchTarget(document.id, "梯度", hit.field, hit.index))
        assertEquals(document.blocks[2].string("id"), landing.blockId)
        assertEquals(NoteSearchLandingStatus.Found, landing.status)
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
    fun olderAcceptedUploadDoesNotMarkTheCurrentNewerDraftAsSynced() {
        val first = note(
            "bbbbbbbb-0000-4000-8000-000000000002",
            "梯度修订",
            "第一版梯度",
            created = 1_000,
            edited = 2_000,
            revision = 1,
        )
        notes.save(first)
        uploadJob(first, bindingA, NoteUploadPhase.Uploaded)
        val second = first.withBlocks(listOf(markdownBlock("第二版梯度")))
            .nextRevision()
            .withLastEditedAt(3_000)
        notes.save(second)

        val entry = localSearch.entriesNow(bindingA).single()
        assertEquals("只有服务器确认的真实当前修订才算已同步", 2L, entry.currentRevision)
        assertEquals(1L, entry.confirmedRevision)
        assertEquals(LocalNoteSyncState.Pending, entry.syncState)
        assertTrue("更新后的当前稿仍须标正在同步", entry.pendingSync)
        val hit = searchLocalNoteEntries(listOf(entry), "第二版", NoteSearchMatch.All, NoteSearchSort.RecentEdited)
            .single()
        assertEquals(NoteSearchSyncState.Syncing, hit.syncState)
    }

    @Test
    fun conflictJobKeepsConflictIdentityAndNeverLooksSyncing() {
        val conflicted = note(
            "eeeeeeee-0000-4000-8000-000000000001",
            "梯度冲突",
            "梯度冲突正文",
            created = 1_000,
            edited = 2_000,
            revision = 1,
        )
        notes.save(conflicted)
        uploadJob(conflicted, bindingA, NoteUploadPhase.Conflict)

        val entry = localSearch.entriesNow(bindingA).single()
        assertEquals(LocalNoteSyncState.Conflict, entry.syncState)
        assertTrue(entry.hasConflict)
        assertFalse("冲突不是正在同步", entry.pendingSync)
        assertEquals(1L, entry.currentRevision)
        assertNull(entry.confirmedRevision)
        val hit = searchLocalNoteEntries(listOf(entry), "梯度", NoteSearchMatch.All, NoteSearchSort.Relevance)
            .single()
        assertEquals(NoteSearchSyncState.Conflict, hit.syncState)
    }

    @Test
    fun conflictOnAnOlderRevisionDoesNotLabelTheNewerCurrentDraftAsConflict() {
        val first = note(
            "eeeeeeee-0000-4000-8000-000000000002",
            "梯度冲突",
            "第一版冲突稿",
            created = 1_000,
            edited = 2_000,
            revision = 1,
        )
        notes.save(first)
        uploadJob(first, bindingA, NoteUploadPhase.Conflict)
        val second = first.withBlocks(listOf(markdownBlock("第二版当前稿")))
            .nextRevision()
            .withLastEditedAt(3_000)
        notes.save(second)

        val entry = localSearch.entriesNow(bindingA).single()
        assertEquals(LocalNoteSyncState.Pending, entry.syncState)
        assertTrue("旧冲突不能遮住更新后的当前稿", entry.pendingSync)
        assertFalse(entry.hasConflict)
        val hit = searchLocalNoteEntries(listOf(entry), "第二版", NoteSearchMatch.All, NoteSearchSort.RecentEdited)
            .single()
        assertEquals(NoteSearchSyncState.Syncing, hit.syncState)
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
            listOf(pending.copy(syncState = LocalNoteSyncState.Synced, confirmedRevision = pending.currentRevision)),
        ).single()
        assertEquals("同步完成后命中保留，只更新状态", overlaid.noteId, synced.noteId)
        assertEquals(NoteSearchSyncState.Synced, synced.syncState)
    }

    @Test
    fun conflictEntryTurnsOverlaidBadgeToConflictInsteadOfSynced() {
        val noteId = "cccccccc-0000-4000-8000-000000000002"
        val conflicted = entry(noteId, "梯度实验", "周五复核", syncState = LocalNoteSyncState.Conflict)
        val overlaid = hit(
            noteId = noteId,
            title = conflicted.title,
            snippet = conflicted.blocks.single().text,
            fields = listOf(NoteSearchField("body", "正文", 1)),
        ).copy(syncState = NoteSearchSyncState.Syncing, localCache = true)

        val updated = updateSyncedLocalSearchHits(listOf(overlaid), listOf(conflicted)).single()
        assertEquals(NoteSearchSyncState.Conflict, updated.syncState)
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
        assertEquals("服务端续页界限不由本地剔除结果重算", 1, overlaid.totalPages)
    }

    @Test
    fun pageOneDropKeepsServerPagingBoundaryForContinuation() {
        val pending = entry(
            "aaaaaaaa-0000-4000-8000-000000000003",
            "梯度实验",
            "周五复核",
        )
        val others = (0 until 19).map { index ->
            hit(
                noteId = "00000000-0000-4000-8000-%012d".format(index),
                title = "梯度$index",
                snippet = "周四复核",
                fields = listOf(NoteSearchField("body", "正文", 1)),
            )
        }
        val server = NoteSearchPage(
            items = others + hit(
                noteId = pending.noteId,
                title = "梯度实验",
                snippet = "周四复核",
                fields = listOf(NoteSearchField("body", "正文", 1)),
            ),
            totalCount = 21,
            page = 1,
            pageSize = 20,
            totalPages = 2,
        )

        val overlaid = applyPendingLocalSearchOverlay(
            server = server,
            pending = listOf(pending),
            query = "周四",
            match = NoteSearchMatch.All,
        )

        assertEquals("旧正文命中被本机当前稿剔除", 19, overlaid.items.size)
        assertEquals(21, overlaid.serverTotalCount)
        assertEquals(-1, overlaid.localCountDelta)
        assertEquals(20, overlaid.totalCount)
        assertEquals("必须保留服务端第二页", 2, overlaid.totalPages)
        assertTrue(
            "本地剔除不得让页面误判为没有续页",
            NoteSearchUiState(items = overlaid.items, page = 1, totalPages = overlaid.totalPages).hasMore,
        )
    }

    @Test
    fun laterPageFiltersReplacedOldBodyAndMergesByIdentity() {
        val matched = entry(
            "aaaaaaaa-0000-4000-8000-000000000004",
            "梯度实验",
            "周四新稿",
        )
        val replaced = entry(
            "aaaaaaaa-0000-4000-8000-000000000005",
            "梯度实验",
            "新稿没有旧词",
        )
        val other = hit(
            noteId = "aaaaaaaa-0000-4000-8000-000000000006",
            title = "其他梯度",
            snippet = "周四复核",
            fields = listOf(NoteSearchField("body", "正文", 1)),
        )
        val page1 = applyPendingLocalSearchOverlay(
            server = NoteSearchPage(
                items = listOf(other),
                totalCount = 21,
                page = 1,
                pageSize = 20,
                totalPages = 2,
            ),
            pending = listOf(matched, replaced),
            query = "周四",
            match = NoteSearchMatch.All,
        )
        val merged1 = mergeOverlaidSearchPage(emptyList(), 0, page1)
        assertEquals(listOf(other.noteId, matched.noteId), merged1.items.map { it.noteId })

        val page2 = applyPendingLocalSearchOverlay(
            server = NoteSearchPage(
                items = listOf(
                    hit(
                        noteId = matched.noteId,
                        title = "梯度实验",
                        snippet = "周四旧稿",
                        fields = listOf(NoteSearchField("body", "正文", 1)),
                    ),
                    hit(
                        noteId = replaced.noteId,
                        title = "梯度实验",
                        snippet = "周四旧稿",
                        fields = listOf(NoteSearchField("body", "正文", 1)),
                    ),
                ),
                totalCount = 21,
                page = 2,
                pageSize = 20,
                totalPages = 2,
            ),
            pending = listOf(matched, replaced),
            query = "周四",
            match = NoteSearchMatch.All,
        )
        assertEquals("续页旧正文命中被过滤", listOf(matched.noteId), page2.items.map { it.noteId })
        assertEquals(-1, page2.localCountDelta)

        val merged2 = mergeOverlaidSearchPage(merged1.items, merged1.countDelta, page2)
        assertEquals("续页与首屏本地补录按 noteId 去重", 2, merged2.items.size)
        assertEquals(listOf(other.noteId, matched.noteId), merged2.items.map { it.noteId })
        assertEquals(-1, merged2.countDelta)
    }

    @Test
    fun localFieldScopeOnlyMatchesSelectedTitleOrBody() {
        val scoped = entry(
            "aaaaaaaa-0000-4000-8000-000000000007",
            "梯度标题",
            "正文也含梯度",
        )

        val titleOnly = checkNotNull(localNoteSearchHit(
            scoped,
            "梯度",
            NoteSearchMatch.All,
            setOf(NoteSearchLocalField.Title),
        ))
        assertEquals(listOf("title"), titleOnly.fields.map { it.field })

        val bodyOnly = checkNotNull(localNoteSearchHit(
            scoped,
            "梯度",
            NoteSearchMatch.All,
            setOf(NoteSearchLocalField.Body),
        ))
        assertEquals(listOf("body"), bodyOnly.fields.map { it.field })

        assertNull(
            "未选标题时不得在标题中匹配",
            localNoteSearchHit(
                scoped,
                "梯度标题",
                NoteSearchMatch.All,
                setOf(NoteSearchLocalField.Body),
            ),
        )
        assertTrue(
            "本机搜索入口必须遵守字段范围",
            searchLocalNoteEntries(
                listOf(scoped),
                "正文也含",
                NoteSearchMatch.All,
                NoteSearchSort.Relevance,
                setOf(NoteSearchLocalField.Title),
            ).isEmpty(),
        )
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

    private fun entry(
        noteId: String,
        title: String,
        body: String,
        syncState: LocalNoteSyncState = LocalNoteSyncState.Pending,
        currentRevision: Long = 0,
        confirmedRevision: Long? = null,
    ): LocalNoteSearchEntry =
        LocalNoteSearchEntry(
            noteId = noteId,
            title = title,
            blocks = listOf(LocalNoteSearchBlock(1, body)),
            createdAtMillis = 1_000,
            lastEditedAtMillis = 2_000,
            syncState = syncState,
            currentRevision = currentRevision,
            confirmedRevision = confirmedRevision,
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
