package com.pim.app.notes

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.core.auth.AuthRefreshOperation
import com.pim.core.auth.AuthRefreshResult
import com.pim.core.auth.AuthTokens
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.AuthRefreshCoordinator
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class QuickNoteCoordinatorTest {
    @get:Rule val temp = TemporaryFolder()
    private lateinit var context: Context
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var notes: NoteRepository
    private lateinit var uploads: NoteUploadRepository
    private lateinit var bindings: NoteSearchBindingStore
    private lateinit var coordinator: QuickNoteCoordinator
    private val alice = BoundUploadSession("https://pim.example", "aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaaaaa")
    private val bob = BoundUploadSession("https://pim.example", "bbbbbbbb-bbbb-4bbb-8bbb-bbbbbbbbbbbb")
    private var now = 1_000L
    private var refresh = AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }

    @Before fun setUp() {
        context = object : ContextWrapper(ApplicationProvider.getApplicationContext<Context>()) {
            override fun getNoBackupFilesDir(): File = temp.root
        }
        tokens = TokenManager(object : SecurePreferencesFactory {
            override fun open() = context.getSharedPreferences(newNoteId(), Context.MODE_PRIVATE)
        }, nowMillis = { now })
        settings = ServerSettingsStore(context, tokens)
        settings.setBaseUrl("https://pim.example/api/v1/")
        notes = NoteRepository(context)
        bindings = NoteSearchBindingStore(context)
        uploads = NoteUploadRepository(context, tokens, settings)
        coordinator = newCoordinator(notes)
    }

    private fun newCoordinator(repository: NoteRepository) = QuickNoteCoordinator(
        repository, NoteSearchBindingStore(context), uploads,
        AuthRefreshCoordinator(tokens, AuthRefreshOperation { token, server -> refresh.refresh(token, server) }) { now },
    )

    private fun signIn(owner: BoundUploadSession = alice) {
        assertTrue(tokens.saveOwned("access", "refresh", now + 1_000, owner.serverIdentity, owner.ownerId, "Test"))
    }

    @Test fun loginAndOverlappingLaunchesShareOneSavedRootNoteUntilEditorHandoff() = runBlocking {
        val request = coordinator.begin()
        assertTrue(coordinator.prepare(request) is QuickNoteResult.Login)
        assertEquals(request, coordinator.begin())
        assertTrue(notes.state.value.entries.isEmpty())
        signIn()
        val reading = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        notes.loadSnapshotBarrierForTest = { reading.complete(Unit); release.await() }
        val first = async { coordinator.prepare(request) }
        withTimeout(5_000) { reading.await() }
        val second = async { coordinator.prepare(coordinator.begin()) }
        assertTrue(notes.state.value.documents.isEmpty())
        release.complete(Unit)
        val ready = first.await() as QuickNoteResult.Ready
        assertEquals(ready, second.await())
        val opened = mutableListOf<String>()
        coordinator.open(ready) { opened.add(it) }
        coordinator.open(ready) { opened.add(it) }
        assertEquals(listOf(ready.noteId), opened)
        val saved = NoteFileStore(File(temp.root, "notes")).read(ready.noteId)
        assertEquals(saved, notes.state.value.documents.getValue(ready.noteId))
        assertNull(saved.source["folderId"])
        assertEquals(alice, bindings.read(saved.id))
        val next = coordinator.prepare(coordinator.begin()) as QuickNoteResult.Ready
        assertNotEquals(saved.id, next.noteId)
        assertEquals(setOf(saved.id, next.noteId), notes.state.value.documents.keys)
    }

    @Test fun cancellationInvalidatesLateLoginAndInitializationWithoutCreating() = runBlocking {
        val waiting = coordinator.begin()
        assertTrue(coordinator.prepare(waiting) is QuickNoteResult.Login)
        coordinator.cancel(waiting)
        signIn()
        assertEquals(QuickNoteResult.Done, coordinator.prepare(waiting))
        val current = coordinator.begin()
        notes.loadSnapshotBarrierForTest = { coordinator.cancel(current) }
        assertEquals(QuickNoteResult.Done, coordinator.prepare(current))
        assertTrue(notes.state.value.documents.isEmpty())
        assertTrue(bindings.noteIds().isEmpty())
    }

    @Test fun switchingOwnerDuringInitializationRequiresANewDecisionBeforeAnyWrite() = runBlocking {
        signIn()
        val request = coordinator.begin()
        notes.loadSnapshotBarrierForTest = { signIn(bob) }
        assertTrue(coordinator.prepare(request) is QuickNoteResult.Login)
        assertTrue(notes.state.value.documents.isEmpty())
        assertTrue(bindings.noteIds().isEmpty())
        val confirmed = coordinator.prepare(request) as QuickNoteResult.Ready
        assertEquals(bob, bindings.read(confirmed.noteId))
    }

    @Test fun completedLoginCannotCreateForAnAccountChosenBeforeTheContinuationRuns() = runBlocking {
        val request = coordinator.begin()
        signIn()
        val signedInGeneration = tokens.sessionIdentityGeneration()
        signIn(bob)
        assertTrue(coordinator.prepare(request, signedInGeneration) is QuickNoteResult.Login)
        assertTrue(notes.state.value.documents.isEmpty())
        assertTrue(bindings.noteIds().isEmpty())
    }

    @Test fun refreshingTheSameOwnerWithANewDisplayNameKeepsThePendingRequest() = runBlocking {
        signIn()
        now += 2_000
        refresh = AuthRefreshOperation { _, _ ->
            AuthRefreshResult.Success(AuthTokens("rotated", "fresh", now + 5_000), alice.ownerId, "新的名称")
        }
        val ready = coordinator.prepare(coordinator.begin()) as QuickNoteResult.Ready
        assertEquals(alice, bindings.read(ready.noteId))
        assertEquals("新的名称", tokens.snapshot().ownerName)
        val opened = mutableListOf<String>()
        coordinator.open(ready) { opened.add(it) }
        assertEquals(listOf(ready.noteId), opened)
    }

    @Test fun failedInitializationIsRetryableAndCannotPublishAnUnboundNote() = runBlocking {
        signIn()
        val request = coordinator.begin()
        notes.loadSnapshotBarrierForTest = { throw IOException("ENOSPC") }
        val problem = coordinator.prepare(request) as QuickNoteResult.Retry
        assertTrue(problem.message.contains("空间不足"))
        assertTrue(notes.state.value.documents.isEmpty())
        assertTrue(bindings.noteIds().isEmpty())
        notes.loadSnapshotBarrierForTest = null
        val ready = coordinator.prepare(request) as QuickNoteResult.Ready
        assertEquals(request, ready.noteId)
        assertEquals(alice, bindings.read(request))
    }

    @Test fun failedSaveAndFailedEditorLaunchReuseTheSameDraftEvenAfterRecreation() = runBlocking {
        signIn()
        val request = coordinator.begin()
        notes.checkpointGateForTest = { throw IOException("ENOSPC") }
        val problem = coordinator.prepare(request) as QuickNoteResult.Retry
        assertTrue(problem.message.contains("空间不足"))
        val id = notes.state.value.documents.keys.single()
        notes.checkpointGateForTest = null
        val ready = coordinator.prepare(request) as QuickNoteResult.Ready
        assertEquals(id, ready.noteId)
        assertTrue(coordinator.open(ready) { throw IllegalStateException() } is QuickNoteResult.Retry)
        notes.update(id) { it.withTitle("已保留的草稿") }
        notes.checkpoint(id)
        val restoredNotes = NoteRepository(context)
        val restored = newCoordinator(restoredNotes)
        val result = restored.prepare(restored.begin(request)) as QuickNoteResult.Ready
        assertEquals(id, result.noteId)
        assertEquals("已保留的草稿", restoredNotes.state.value.documents.values.single().title)
        assertEquals(alice, NoteSearchBindingStore(context).read(id))
    }

    @Test fun ownerOrServerChangeCannotOpenListOrUploadTheBoundDraft() = runBlocking {
        signIn()
        val request = coordinator.begin()
        val ready = coordinator.prepare(request) as QuickNoteResult.Ready
        val materials = NoteMaterialStore.at(temp.root)
        val version = materials.create(notes.state.value.documents.getValue(ready.noteId), emptyList())
        materials.prepare(version.id)
        signIn(bob)
        assertTrue(coordinator.open(ready) { error("wrong owner") } is QuickNoteResult.Login)
        assertTrue(coordinator.prepare(request) is QuickNoteResult.Login)
        assertTrue(notes.state.value.visibleTo(bob).documents.isEmpty())
        assertTrue(notes.state.value.visibleTo(null).entries.isEmpty())
        val reloaded = NoteRepository(context)
        reloaded.initialize()
        assertTrue(reloaded.state.value.visibleTo(bob).documents.isEmpty())
        assertEquals(ready.noteId, reloaded.state.value.visibleTo(alice).entries.single().id)
        val other = checkNotNull(uploads.target())
        assertTrue(runCatching { uploads.submit(version.id, other) }.isFailure)
        assertFalse(uploads.authorizeAutoSubmitForVersion(version.id, other).authorized)
        assertTrue(uploads.authorizeAutoSubmit(other))
        assertFalse(uploads.submitIfAuthorized(version.id).authorized)
        assertTrue(NoteUploadStore.at(temp.root).jobs().isEmpty())
        settings.setBaseUrl("https://other.example/api/v1/")
        signIn(alice.copy(serverIdentity = "https://other.example"))
        assertTrue(coordinator.prepare(request) is QuickNoteResult.Login)
        settings.setBaseUrl("https://pim.example/api/v1/")
        signIn()
        val restored = coordinator.prepare(request) as QuickNoteResult.Ready
        assertEquals(ready.noteId, restored.noteId)
        assertEquals(ready.noteId, notes.state.value.visibleTo(alice).entries.single().id)
        assertEquals(alice, bindings.read(ready.noteId))
    }

    @Test fun offlineRefreshRetainsOwnerButRejectedRefreshWaitsForLogin() = runBlocking {
        signIn()
        now += 2_000
        refresh = AuthRefreshOperation { _, _ -> throw IOException("offline") }
        val request = coordinator.begin()
        val offline = coordinator.prepare(request) as QuickNoteResult.Ready
        assertEquals(alice, bindings.read(offline.noteId))
        coordinator.open(offline) { assertEquals(offline.noteId, it) }
        refresh = AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }
        val rejected = coordinator.prepare(coordinator.begin())
        assertTrue(rejected is QuickNoteResult.Login)
        assertEquals("Test", (rejected as QuickNoteResult.Login).username)
        assertNull(tokens.snapshot().tokens)
        assertEquals(setOf(offline.noteId), notes.state.value.documents.keys)
    }
}
