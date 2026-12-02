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
        repository.initialize()
        val id = repository.create()
        repository.update(id) {
            it.withTitle("Alice 本机草稿").withBlocks(listOf(markdownBlock("Alice 的正文")))
        }
        repository.checkpoint(id)

        signIn(BOB_ID, "Bob")
        repository.reload()
        assertTrue("Bob must not see Alice's local draft", repository.state.value.documents.isEmpty())
        assertFalse(repository.state.value.entries.any { it.id == id })
        assertTrue(runCatching { repository.update(id) { it.withTitle("Bob overwrite") } }.isFailure)
        assertTrue(runCatching { repository.checkpoint(id) }.isFailure)

        signIn(ALICE_ID, "Alice")
        repository.reload()
        val reopened = repository.state.value.documents.getValue(id)
        assertEquals("Alice 本机草稿", reopened.title)
        assertTrue(reopened.blocks.any { it.string("text") == "Alice 的正文" })
    }

    @Test
    fun unattributedLegacyDraftIsNotShownToAnyAccountAndKeepsItsOriginalBytes() = runBlocking {
        val note = NoteDocument.create().withTitle("无法确认归属的旧稿")
        val notesRoot = File(root, "notes")
        NoteFileStore(notesRoot).save(note)
        val manifest = File(notesRoot, "${note.id}/note.json")
        val original = manifest.readBytes()

        repository.initialize()

        assertFalse(
            "an unscoped legacy draft must not be assigned to whoever is logged in",
            repository.state.value.documents.containsKey(note.id),
        )
        assertArrayEquals("legacy manifest must remain byte-for-byte untouched", original, manifest.readBytes())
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
    }
}
