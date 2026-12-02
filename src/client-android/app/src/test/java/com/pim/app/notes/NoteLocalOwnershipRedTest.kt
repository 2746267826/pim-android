package com.pim.app.notes

import android.app.Application
import android.content.Context
import android.content.ContextWrapper
import android.content.SharedPreferences
import androidx.test.core.app.ApplicationProvider
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/**
 * RED coverage for L09 local ownership. The current head has one installation-wide note
 * directory, so account B sees account A's draft and an unattributed legacy draft is shown
 * to whoever happens to be logged in.
 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class NoteLocalOwnershipRedTest {
    private lateinit var application: Application
    private lateinit var root: File
    private lateinit var context: Context
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var repository: NoteRepository

    @Before
    fun setUp() {
        application = ApplicationProvider.getApplicationContext()
        root = File(application.cacheDir, "note-ownership-${System.nanoTime()}").apply { check(mkdirs()) }
        context = object : ContextWrapper(application) {
            override fun getNoBackupFilesDir(): File = root
        }
        val prefs = application.getSharedPreferences("note-ownership-auth-${System.nanoTime()}", Context.MODE_PRIVATE)
        tokens = TokenManager(
            securePreferencesFactory = object : SecurePreferencesFactory {
                override fun open(): SharedPreferences = prefs
            },
            nowMillis = { 1_000L },
        )
        settings = ServerSettingsStore(context, tokens)
        settings.setBaseUrl(SERVER_A_URL)
        signIn(ALICE_ID, "Alice")
        repository = NoteRepository(context)
    }

    @After
    fun tearDown() {
        root.deleteRecursively()
    }

    @Test
    fun localDraftIsScopedToTheAccountAndServerThatCreatedIt() = runBlocking {
        repository.initialize(ALICE_BINDING)
        val id = repository.create()
        repository.update(id) {
            it.withTitle("Alice 本机草稿").withBlocks(listOf(markdownBlock("Alice 的正文")))
        }
        repository.checkpoint(id)

        signIn(BOB_ID, "Bob")
        repository.reload(BOB_BINDING)
        assertTrue("Bob must not see Alice's local draft", repository.state.value.documents.isEmpty())
        assertFalse(repository.state.value.entries.any { it.id == id })
        assertTrue(runCatching { repository.update(id) { it.withTitle("Bob overwrite") } }.isFailure)
        assertTrue(runCatching { repository.checkpoint(id) }.isFailure)

        signIn(ALICE_ID, "Alice")
        repository.reload(ALICE_BINDING)
        val reopened = repository.state.value.documents.getValue(id)
        assertEquals("Alice 本机草稿", reopened.title)
        assertTrue(reopened.blocks.any { it.string("text") == "Alice 的正文" })
    }

    @Test
    fun lateNoArgReloadCannotRebindAfterBobHasLoaded() = runBlocking {
        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.initialize()
        val id = repository.create()
        repository.update(id) {
            it.withTitle("Alice 迟到重载稿").withBlocks(listOf(markdownBlock("不应在 Bob 后出现")))
        }
        repository.checkpoint(id)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.identityCaptureGate = {
            entered.complete(Unit)
            release.await()
        }
        val lateReload = launch(Dispatchers.Default) { repository.reload() }
        withTimeout(5_000) { entered.await() }
        repository.identityCaptureGate = null

        signIn(BOB_ID, "Bob")
        repository.useIdentity(BOB_BINDING, "Bob")
        repository.reload()
        assertTrue(repository.state.value.documents.isEmpty())
        assertEquals(BOB_BINDING, repository.state.value.binding)

        release.complete(Unit)
        lateReload.join()

        assertEquals("late reload must not rebind the repository", BOB_BINDING, repository.state.value.binding)
        assertTrue("Bob must not see Alice's late request", repository.state.value.documents.isEmpty())
        assertFalse(repository.state.value.entries.any { it.id == id })
        assertEquals("access-Bob", tokens.getAccessTokenForServer(SERVER_A_URL))
    }

    @Test
    fun independentLateInitializeCannotPublishAliceAfterBobHasLoaded() = runBlocking {
        val notes = NoteFileStore(File(root, "notes"))
        val aliceNote = NoteDocument.create().withTitle("Alice 初始化旧稿")
        notes.save(aliceNote)
        notes.writeOwner(aliceNote.id, NoteOwner.of(ALICE_BINDING, "Alice"))

        val lateRepository = NoteRepository(context)
        lateRepository.useIdentity(ALICE_BINDING, "Alice")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        lateRepository.identityCaptureGate = {
            entered.complete(Unit)
            release.await()
        }
        val lateInitialize = launch(Dispatchers.Default) { lateRepository.initialize() }
        withTimeout(5_000) { entered.await() }
        lateRepository.identityCaptureGate = null

        signIn(BOB_ID, "Bob")
        lateRepository.useIdentity(BOB_BINDING, "Bob")
        lateRepository.initialize()
        release.complete(Unit)
        lateInitialize.join()

        assertEquals(BOB_BINDING, lateRepository.state.value.binding)
        assertTrue(lateRepository.state.value.documents.isEmpty())
        assertFalse(lateRepository.state.value.entries.any { it.id == aliceNote.id })
    }

    @Test
    fun localOnlyDraftStaysAvailableWithoutIdentityAndIsNotClaimedAfterLogin() = runBlocking {
        repository.initialize(null)
        val id = repository.create()
        repository.update(id) {
            it.withTitle("未登录本机草稿").withBlocks(listOf(markdownBlock("离线正文")))
        }
        repository.checkpoint(id)
        assertTrue("existing offline creation path must keep working", repository.state.value.documents.containsKey(id))

        signIn(ALICE_ID, "Alice")
        repository.reload(ALICE_BINDING)
        assertFalse(
            "a draft created without identity must not be guessed into Alice's account",
            repository.state.value.documents.containsKey(id),
        )

        repository.reload(null)
        assertTrue("local-only mode must still show its original draft", repository.state.value.documents.containsKey(id))
    }

    @Test
    fun identityRebindImmediatelyHidesThePreviousAccountView() = runBlocking {
        repository.initialize(ALICE_BINDING)
        val id = repository.create()
        repository.update(id) {
            it.withTitle("Alice 切换前草稿").withBlocks(listOf(markdownBlock("Alice 的切换前正文")))
        }
        repository.checkpoint(id)
        assertEquals(1, repository.state.value.documents.size)

        repository.useIdentity(BOB_BINDING, "Bob")

        assertTrue("rebind must drop old entries immediately", repository.state.value.entries.isEmpty())
        assertTrue("rebind must drop old documents immediately", repository.state.value.documents.isEmpty())
        assertEquals(BOB_BINDING, repository.state.value.binding)
        assertFalse(repository.state.value.loaded)

        repository.initialize(BOB_BINDING)
        assertTrue("Bob must not receive Alice's document after loading", repository.state.value.documents.isEmpty())
        assertFalse(repository.state.value.loadFailed)

        repository.reload(ALICE_BINDING)
        val restored = repository.state.value.documents.getValue(id)
        assertEquals("Alice 切换前草稿", restored.title)
        assertTrue(restored.blocks.any { it.string("text") == "Alice 的切换前正文" })
    }

    @Test
    fun failedScopedLoadKeepsAnEmptyRetryableStateInsteadOfTheOldSnapshot() = runBlocking {
        repository.initialize(ALICE_BINDING)
        val id = repository.create()
        repository.update(id) {
            it.withTitle("Alice 失败前草稿").withBlocks(listOf(markdownBlock("Alice 的失败前正文")))
        }
        repository.checkpoint(id)

        repository.scopedLoadFault = { error("injected scoped load failure") }
        repository.reload(BOB_BINDING)

        assertTrue("failed rebind must be marked retryable", repository.state.value.loadFailed)
        assertTrue("failed rebind must publish no old entries", repository.state.value.entries.isEmpty())
        assertTrue("failed rebind must publish no old documents", repository.state.value.documents.isEmpty())
        assertEquals(BOB_BINDING, repository.state.value.binding)

        repository.scopedLoadFault = null
        repository.reload(BOB_BINDING)
        assertFalse("a retry must clear the bounded error state", repository.state.value.loadFailed)
        assertTrue(repository.state.value.documents.isEmpty())

        repository.reload(ALICE_BINDING)
        val restored = repository.state.value.documents.getValue(id)
        assertEquals("Alice 失败前草稿", restored.title)
        assertTrue(restored.blocks.any { it.string("text") == "Alice 的失败前正文" })
    }

    @Test
    fun unsavedRebindKeepsTheLatestBytesAndRetriesWithoutLeakingToAnotherIdentity() = runBlocking {
        repository.initialize(ALICE_BINDING)
        val id = repository.create()
        repository.update(id) {
            it.withTitle("Alice 保存前草稿").withBlocks(listOf(markdownBlock("保存前正文")))
        }
        repository.checkpoint(id)

        repository.saveFault = { throw IOException("injected note save failure") }
        repository.update(id) {
            it.withTitle("Alice 最新草稿").withBlocks(listOf(markdownBlock("最新正文")))
        }

        // A same-binding reload must settle or replay the unsaved revision instead of
        // publishing the old on-disk body.
        repository.reload(ALICE_BINDING)
        val afterSameBindingReload = repository.state.value.documents.getValue(id)
        assertEquals("Alice 最新草稿", afterSameBindingReload.title)
        assertTrue(afterSameBindingReload.blocks.any { it.string("text") == "最新正文" })
        assertTrue(
            "a failed replay must stay retryable",
            repository.state.value.saveProblems.containsKey(id),
        )

        repository.reload(BOB_BINDING)
        assertTrue("Bob must not see Alice's unsaved draft", repository.state.value.documents.isEmpty())

        // Fast switch back while the save is still failing: the newest snapshot must be
        // replayed in memory, never the stale disk revision.
        repository.reload(ALICE_BINDING)
        val afterFastSwitchBack = repository.state.value.documents.getValue(id)
        assertEquals("Alice 最新草稿", afterFastSwitchBack.title)
        assertTrue(afterFastSwitchBack.blocks.any { it.string("text") == "最新正文" })

        repository.saveFault = null
        repository.reload(ALICE_BINDING)
        val reopened = repository.state.value.documents.getValue(id)
        assertEquals("Alice 最新草稿", reopened.title)
        assertTrue(reopened.blocks.any { it.string("text") == "最新正文" })
        assertFalse(
            "a successful retry must clear the save problem",
            repository.state.value.saveProblems.containsKey(id),
        )
        assertEquals("Alice 最新草稿", NoteFileStore(File(root, "notes")).read(id).title)
    }

    @Test
    fun reloadCapturesTheNewestRevisionPublishedAfterItsFirstCapture() = runBlocking {
        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.initialize()
        val id = repository.create()
        repository.update(id) {
            it.withTitle("重载 v1").withBlocks(listOf(markdownBlock("v1")))
        }
        repository.checkpoint(id)

        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.reloadCaptureGate = {
            entered.complete(Unit)
            release.await()
        }
        val reload = launch(Dispatchers.Default) { repository.reload() }
        withTimeout(5_000) { entered.await() }

        repository.saveFault = { throw IOException("defer v2 save") }
        repository.update(id) {
            it.withTitle("重载 v2").withBlocks(listOf(markdownBlock("v2")))
        }
        release.complete(Unit)
        reload.join()

        val current = repository.state.value.documents.getValue(id)
        assertEquals("重载 v2", current.title)
        assertTrue(current.blocks.any { it.string("text") == "v2" })

        repository.saveFault = null
        repository.reload()
        assertEquals("重载 v2", NoteFileStore(File(root, "notes")).read(id).title)
    }

    @Test
    fun reloadKeepsV2WhenBackgroundSaveFinishesBetweenDiskReadAndPendingLookup() = runBlocking {
        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.initialize()
        val id = repository.create()
        repository.update(id) {
            it.withTitle("竞态 v1").withBlocks(listOf(markdownBlock("v1")))
        }
        repository.checkpoint(id)

        repository.saveFault = { throw IOException("first settle fails") }
        repository.update(id) {
            it.withTitle("竞态 v2").withBlocks(listOf(markdownBlock("v2")))
        }
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        repository.diskReadGate = {
            entered.complete(Unit)
            release.await()
        }
        val reload = launch(Dispatchers.Default) { repository.reload() }
        try {
            withTimeout(30_000) { entered.await() }
        } catch (timedOut: kotlinx.coroutines.TimeoutCancellationException) {
            throw DiskReadGateTimeout(timedOut)
        }

        repository.saveFault = null
        // Drive the same settle routine on a separate coroutine while the reload is
        // suspended after its disk read. The production pending channel uses the
        // identical settle path; this keeps the interleaving deterministic.
        val backgroundSave = launch(Dispatchers.IO) { repository.settlePendingSaveNowForTest(id) }
        backgroundSave.join()
        try {
            awaitRevision(File(root, "notes"), id, 2, "竞态 v2", timeoutMillis = 30_000)
        } catch (timedOut: kotlinx.coroutines.TimeoutCancellationException) {
            throw BackgroundSaveTimeout(timedOut)
        }
        release.complete(Unit)
        reload.join()

        val current = repository.state.value.documents.getValue(id)
        assertEquals("竞态 v2", current.title)
        assertTrue(current.blocks.any { it.string("text") == "v2" })
        repository.reload()
        assertEquals("竞态 v2", NoteFileStore(File(root, "notes")).read(id).title)
    }

    @Test
    fun validOwnerSidecarWithBadBackupStaysPresentAndUnmodified() = runBlocking {
        val notesRoot = File(root, "notes")
        val notes = NoteFileStore(notesRoot)
        val note = NoteDocument.create().withTitle("有效主文件")
        notes.save(note)
        notes.writeOwner(note.id, NoteOwner.of(ALICE_BINDING, "Alice"))
        val folder = File(notesRoot, note.id)
        val main = File(folder, "owner.json")
        val mainBytes = main.readBytes()
        val noteJson = File(folder, "note.json")
        val noteBytes = noteJson.readBytes()
        val badBackup = File(folder, "owner.json.bak").apply { writeText("{invalid backup") }
        val backupBytes = badBackup.readBytes()
        val material = File(folder, "recording.m4a").apply { writeBytes(byteArrayOf(4, 5, 6)) }
        val materialBytes = material.readBytes()

        assertTrue(notes.ownerState(note.id) is NoteOwnerState.Present)
        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.initialize()
        assertTrue(repository.state.value.documents.containsKey(note.id))

        repository.useIdentity(null, "")
        repository.initialize()
        assertFalse(repository.state.value.documents.containsKey(note.id))
        assertFalse(repository.state.value.entries.any { it.id == note.id })
        assertTrue(runCatching { repository.update(note.id) { it.withTitle("无身份改写") } }.isFailure)

        repository.useIdentity(BOB_BINDING, "Bob")
        repository.initialize()
        assertFalse(repository.state.value.documents.containsKey(note.id))
        assertFalse(repository.state.value.entries.any { it.id == note.id })
        assertTrue(runCatching { repository.update(note.id) { it.withTitle("Bob 改写") } }.isFailure)

        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.reload()
        assertTrue(repository.state.value.documents.containsKey(note.id))
        assertArrayEquals(mainBytes, main.readBytes())
        assertArrayEquals(backupBytes, badBackup.readBytes())
        assertArrayEquals(noteBytes, noteJson.readBytes())
        assertArrayEquals(materialBytes, material.readBytes())
    }

    @Test
    fun ownerNewFileIsRecoverableAndNotVisibleWithoutIdentity() = runBlocking {
        val notesRoot = File(root, "notes")
        val notes = NoteFileStore(notesRoot)
        val note = NoteDocument.create().withTitle("待恢复归属")
        notes.save(note)
        notes.writeOwner(note.id, NoteOwner.of(ALICE_BINDING, "Alice"))
        val folder = File(notesRoot, note.id)
        val pending = File(folder, "owner.json.new")
        assertTrue(File(folder, "owner.json").renameTo(pending))
        val pendingBytes = pending.readBytes()
        val noteJson = File(folder, "note.json")
        val noteBytes = noteJson.readBytes()
        val material = File(folder, "recording.m4a").apply { writeBytes(byteArrayOf(7, 8, 9)) }
        val materialBytes = material.readBytes()

        assertTrue(notes.ownerState(note.id) is NoteOwnerState.Present)
        repository.useIdentity(null, "")
        repository.initialize()
        assertFalse(repository.state.value.documents.containsKey(note.id))
        assertFalse(repository.state.value.entries.any { it.id == note.id })
        assertTrue(runCatching { repository.update(note.id) { it.withTitle("无身份改写") } }.isFailure)

        repository.useIdentity(BOB_BINDING, "Bob")
        repository.initialize()
        assertFalse(repository.state.value.documents.containsKey(note.id))
        assertFalse(repository.state.value.entries.any { it.id == note.id })
        assertTrue(runCatching { repository.checkpoint(note.id) }.isFailure)

        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.reload()
        assertTrue(repository.state.value.documents.containsKey(note.id))
        assertArrayEquals(pendingBytes, pending.readBytes())
        assertArrayEquals(noteBytes, noteJson.readBytes())
        assertArrayEquals(materialBytes, material.readBytes())
    }

    @Test
    fun damagedOwnerAfterPendingRevisionHidesEveryIdentityAndPreservesBytes() = runBlocking {
        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.initialize()
        val id = repository.create()
        repository.update(id) {
            it.withTitle("待写正文").withBlocks(listOf(markdownBlock("已落盘 v1")))
        }
        repository.checkpoint(id)

        val notesRoot = File(root, "notes")
        val noteJson = File(notesRoot, "$id/note.json")
        val noteBytes = noteJson.readBytes()
        val ownerJson = File(notesRoot, "$id/owner.json")
        val materials = NoteMaterialStore.at(root)
        val materialInput = materials.create(repository.state.value.documents.getValue(id), emptyList())
        materials.prepare(materialInput.id)
        val materialFiles = materials.uploadSnapshot(materialInput.id).files
        val materialBytes = materialFiles.associate { file ->
            file.sha256 to File(root, "note-material-versions/blobs/${file.sha256}").readBytes()
        }

        repository.saveFault = { throw IOException("pending v2") }
        repository.update(id) {
            it.withTitle("不应覆盖损坏 sidecar").withBlocks(listOf(markdownBlock("未落盘 v2")))
        }
        ownerJson.writeText("{damaged owner")
        val damagedOwnerBytes = ownerJson.readBytes()
        assertTrue(NoteFileStore(notesRoot).ownerState(id) is NoteOwnerState.Damaged)

        repository.saveFault = null
        repository.reload()
        assertFalse(repository.state.value.documents.containsKey(id))
        assertFalse(repository.state.value.entries.any { it.id == id })
        assertTrue(runCatching { repository.update(id) { it.withTitle("Alice 改写") } }.isFailure)

        repository.useIdentity(BOB_BINDING, "Bob")
        repository.reload()
        assertFalse(repository.state.value.documents.containsKey(id))
        assertFalse(repository.state.value.entries.any { it.id == id })
        assertTrue(runCatching { repository.checkpoint(id) }.isFailure)

        repository.useIdentity(null, "")
        repository.reload()
        assertFalse(repository.state.value.documents.containsKey(id))
        assertFalse(repository.state.value.entries.any { it.id == id })

        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.reload()
        assertFalse(repository.state.value.documents.containsKey(id))
        assertFalse(repository.state.value.entries.any { it.id == id })
        assertEquals("待写正文", NoteFileStore(notesRoot).read(id).title)
        assertArrayEquals(noteBytes, noteJson.readBytes())
        assertArrayEquals(damagedOwnerBytes, ownerJson.readBytes())
        materialBytes.forEach { (hash, bytes) ->
            assertArrayEquals(bytes, File(root, "note-material-versions/blobs/$hash").readBytes())
        }
    }

    @Test
    fun checkpointAndPendingSaverRejectDamagedOwnerSidecarWithoutChangingBytes() = runBlocking {
        repository.useIdentity(ALICE_BINDING, "Alice")
        repository.initialize()
        val id = repository.create()
        repository.update(id) {
            it.withTitle("已落盘 v1").withBlocks(listOf(markdownBlock("已落盘正文 v1")))
        }
        repository.checkpoint(id)
        val savedV1 = repository.state.value.savedRevisions.getValue(id)

        val notesRoot = File(root, "notes")
        val noteJson = File(notesRoot, "$id/note.json")
        val noteV1Bytes = noteJson.readBytes()
        val ownerJson = File(notesRoot, "$id/owner.json")
        val materials = NoteMaterialStore.at(root)
        val materialInput = materials.create(repository.state.value.documents.getValue(id), emptyList())
        materials.prepare(materialInput.id)
        val materialBytes = materials.uploadSnapshot(materialInput.id).files.associate { file ->
            file.sha256 to File(root, "note-material-versions/blobs/${file.sha256}").readBytes()
        }

        val checkpointEntered = CompletableDeferred<Unit>()
        val releaseCheckpoint = CompletableDeferred<Unit>()
        repository.checkpointGate = { pending ->
            if (pending.title == "未落盘 v2") {
                checkpointEntered.complete(Unit)
                releaseCheckpoint.await()
            }
        }
        repository.update(id) {
            it.withTitle("未落盘 v2").withBlocks(listOf(markdownBlock("未落盘正文 v2")))
        }
        withTimeout(10_000) { checkpointEntered.await() }

        val damagedOwnerBytes = "{damaged owner".toByteArray()
        ownerJson.writeBytes(damagedOwnerBytes)
        assertTrue(NoteFileStore(notesRoot).ownerState(id) is NoteOwnerState.Damaged)

        // Exercise the background pending consumer already inside checkpoint, not
        // only an explicit call after the fault was planted.
        repository.checkpointGate = null
        releaseCheckpoint.complete(Unit)
        val blockedText = "本机归属文件不可读或身份不符，原文保留且未写入。"
        withTimeout(5_000) {
            while (repository.state.value.saveProblems[id] != blockedText) delay(10)
        }
        val pending = repository.state.value.documents.getValue(id)
        assertEquals("未落盘 v2", pending.title)
        assertEquals("保存失败不得推进 savedRevisions", savedV1, repository.state.value.savedRevisions[id])
        assertArrayEquals("note.json 必须保留 v1 原字节", noteV1Bytes, noteJson.readBytes())
        assertArrayEquals("损坏的 owner.json 必须原字节保留", damagedOwnerBytes, ownerJson.readBytes())
        materialBytes.forEach { (hash, bytes) ->
            assertArrayEquals(
                "材料 $hash 不得被 checkpoint 改写",
                bytes,
                File(root, "note-material-versions/blobs/$hash").readBytes(),
            )
        }

        // An ordinary edit followed by the public checkpoint entry must fail closed too.
        repository.update(id) {
            it.withTitle("普通编辑 v3").withBlocks(listOf(markdownBlock("普通编辑正文 v3")))
        }
        assertTrue(runCatching { repository.checkpoint(id) }.isFailure)
        assertArrayEquals("普通 checkpoint 失败后 note.json 仍为 v1", noteV1Bytes, noteJson.readBytes())
        assertArrayEquals("普通 checkpoint 失败后 owner.json 仍为损坏字节", damagedOwnerBytes, ownerJson.readBytes())
        materialBytes.forEach { (hash, bytes) ->
            assertArrayEquals(
                "普通 checkpoint 失败后材料 $hash 不得改写",
                bytes,
                File(root, "note-material-versions/blobs/$hash").readBytes(),
            )
        }
    }

    @Test
    fun damagedOwnerSidecarHidesOnlyThatNoteAndKeepsItsOriginalBytes() = runBlocking {
        val notesRoot = File(root, "notes")
        val notes = NoteFileStore(notesRoot)
        val aliceNote = NoteDocument.create().withTitle("Alice 合法所属稿")
        notes.save(aliceNote)
        notes.writeOwner(aliceNote.id, NoteOwner.of(ALICE_BINDING, "Alice"))
        val unowned = NoteDocument.create().withTitle("合法无归属稿")
        notes.save(unowned)

        val damagedNoJob = NoteDocument.create().withTitle("损坏归属无任务稿")
        notes.save(damagedNoJob)
        val damagedNoJobOwner = File(notesRoot, "${damagedNoJob.id}/owner.json")
        val damagedNoJobBytes = "{not a valid owner".toByteArray()
        damagedNoJobOwner.writeBytes(damagedNoJobBytes)

        val damagedWithJob = NoteDocument.create().withTitle("损坏归属有任务稿")
        notes.save(damagedWithJob)
        val damagedWithJobOwner = File(notesRoot, "${damagedWithJob.id}/owner.json")
        val damagedWithJobBytes = "{\"serverIdentity\":\"broken\"}".toByteArray()
        damagedWithJobOwner.writeBytes(damagedWithJobBytes)
        val damagedManifest = File(notesRoot, "${damagedWithJob.id}/note.json")
        val damagedManifestBytes = damagedManifest.readBytes()
        val materials = NoteMaterialStore.at(root)
        val input = materials.create(damagedWithJob, emptyList())
        materials.prepare(input.id)
        NoteUploadStore.at(root).create(
            materials.uploadSnapshot(input.id),
            SERVER_A_ORIGIN,
            ALICE_ID,
            "Alice",
        )

        assertTrue("a missing sidecar is a legal unattributed draft", notes.ownerState(unowned.id) is NoteOwnerState.Absent)
        assertTrue("a damaged sidecar must stay distinguishable", notes.ownerState(damagedNoJob.id) is NoteOwnerState.Damaged)
        assertTrue("a valid sidecar must stay readable", notes.ownerState(aliceNote.id) is NoteOwnerState.Present)

        repository.initialize(null)
        assertTrue("a legal unattributed draft must stay local-only", repository.state.value.documents.containsKey(unowned.id))
        assertFalse(
            "a damaged sidecar must be hidden from the no-identity list",
            repository.state.value.documents.containsKey(damagedNoJob.id),
        )
        assertFalse(repository.state.value.documents.containsKey(aliceNote.id))

        repository.reload(ALICE_BINDING)
        assertTrue(repository.state.value.documents.containsKey(aliceNote.id))
        assertFalse(
            "upload jobs must not guess ownership for a damaged sidecar",
            repository.state.value.documents.containsKey(damagedWithJob.id),
        )
        assertFalse(repository.state.value.documents.containsKey(unowned.id))

        repository.reload(BOB_BINDING)
        assertTrue(repository.state.value.documents.isEmpty())

        assertArrayEquals(damagedNoJobBytes, damagedNoJobOwner.readBytes())
        assertArrayEquals(damagedWithJobBytes, damagedWithJobOwner.readBytes())
        assertArrayEquals(damagedManifestBytes, damagedManifest.readBytes())
    }

    @Test
    fun unattributedLegacyDraftIsNotShownToAnyAccountAndKeepsItsOriginalBytes() = runBlocking {
        val note = NoteDocument.create().withTitle("无法确认归属的旧稿")
        val notesRoot = File(root, "notes")
        NoteFileStore(notesRoot).save(note)
        val manifest = File(notesRoot, "${note.id}/note.json")
        val original = manifest.readBytes()

        repository.initialize(ALICE_BINDING)

        assertFalse(
            "an unscoped legacy draft must not be assigned to whoever is logged in",
            repository.state.value.documents.containsKey(note.id),
        )
        assertArrayEquals("legacy manifest must remain byte-for-byte untouched", original, manifest.readBytes())
    }

    @Test
    fun legacyDraftWithOneKnownUploadJobBindingIsMigratedWithoutTouchingTheManifest() = runBlocking {
        val note = NoteDocument.create().withTitle("有上传任务依据的旧稿")
        val notesRoot = File(root, "notes")
        val notes = NoteFileStore(notesRoot)
        notes.save(note)
        val manifest = File(notesRoot, "${note.id}/note.json")
        val original = manifest.readBytes()
        val materials = NoteMaterialStore.at(root)
        val input = materials.create(note, emptyList())
        materials.prepare(input.id)
        val snapshot = materials.uploadSnapshot(input.id)
        NoteUploadStore.at(root).create(snapshot, SERVER_A_ORIGIN, ALICE_ID, "Alice")

        repository.initialize(ALICE_BINDING)

        assertEquals(note.id, repository.state.value.documents.getValue(note.id).id)
        assertEquals("Alice", notes.owner(note.id)?.ownerName)
        assertArrayEquals("migration must not rewrite the original note manifest", original, manifest.readBytes())

        repository.reload(BOB_BINDING)
        assertFalse(repository.state.value.documents.containsKey(note.id))
    }

    @Test
    fun uploadQueueProjectionOnlyExposesJobsForTheCurrentBinding() {
        val note = NoteDocument.create().withTitle("队列归属测试")
        val materials = NoteMaterialStore.at(root)
        val input = materials.create(note, emptyList())
        materials.prepare(input.id)
        val snapshot = materials.uploadSnapshot(input.id)
        NoteUploadStore.at(root).create(snapshot, SERVER_A_ORIGIN, ALICE_ID, "Alice")
        val state = NoteUploadsState(loaded = true, jobs = NoteUploadStore.at(root).jobs())
        val alice = NoteUploadTarget(ALICE_BINDING, "Alice")
        val bob = NoteUploadTarget(BOB_BINDING, "Bob")

        assertEquals(1, state.forTarget(alice).jobs.size)
        assertEquals(0, state.forTarget(bob).jobs.size)
        assertEquals(
            "an unbound notification/direct editor must not see any retained job",
            0,
            state.forTarget(null).jobs.size,
        )
    }

    private fun signIn(ownerId: String, ownerName: String) {
        assertTrue(
            tokens.saveOwned(
                "access-$ownerName",
                "refresh-$ownerName",
                Long.MAX_VALUE,
                SERVER_A_ORIGIN,
                ownerId,
                ownerName,
            )
        )
    }

    private companion object {
        const val SERVER_A_URL = "https://server-a.example/api/v1/"
        const val SERVER_A_ORIGIN = "https://server-a.example"
        const val ALICE_ID = "11111111-1111-4111-8111-111111111111"
        const val BOB_ID = "22222222-2222-4222-8222-222222222222"
        val ALICE_BINDING = com.pim.core.network.BoundUploadSession(SERVER_A_ORIGIN, ALICE_ID)
        val BOB_BINDING = com.pim.core.network.BoundUploadSession(SERVER_A_ORIGIN, BOB_ID)
    }

    private suspend fun awaitRevision(
        notesRoot: File,
        id: String,
        revision: Long,
        title: String,
        timeoutMillis: Long = 5_000,
    ) {
        withTimeout(timeoutMillis) {
            while (true) {
                val note = runCatching { NoteFileStore(notesRoot).read(id) }.getOrNull()
                if (note?.revision == revision && note.title == title) return@withTimeout
                delay(10)
            }
        }
    }

    private class DiskReadGateTimeout(cause: Throwable) :
        AssertionError("phase=wait-disk-read-gate", cause)

    private class BackgroundSaveTimeout(cause: Throwable) :
        AssertionError("phase=wait-background-save", cause)
}
