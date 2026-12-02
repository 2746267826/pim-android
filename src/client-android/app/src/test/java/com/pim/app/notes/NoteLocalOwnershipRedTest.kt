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
import kotlinx.coroutines.runBlocking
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
}
