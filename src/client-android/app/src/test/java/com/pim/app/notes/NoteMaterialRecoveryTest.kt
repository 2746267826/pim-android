package com.pim.app.notes

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import com.pim.app.TestPimApp
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.nio.file.Files
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
class NoteMaterialRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var workManager: WorkManager
    private lateinit var uploads: NoteUploadRepository
    private val owner = "11111111-1111-4111-8111-111111111111"

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("native_note_upload_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        workManager = WorkManager.getInstance(app)

        root = File(temp.root, "no-backup").apply { check(mkdirs()) }
        context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = root
        }
        val tokens = TokenManager(object : SecurePreferencesFactory {
            override fun open() = app.getSharedPreferences("material-recovery-auth", Context.MODE_PRIVATE)
        }, nowMillis = { 1_000L })
        val settings = ServerSettingsStore(app, tokens)
        settings.setBaseUrl("https://notes.example/api/v1/")
        val binding = BoundUploadSession(PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin, owner)
        assertTrue(tokens.saveOwned("access", "refresh", Long.MAX_VALUE, binding.serverIdentity, owner, "Alice"))
        uploads = NoteUploadRepository(context, tokens, settings)
    }

    @Test fun failedMaterialReadStaysFailedAndSuccessfulReloadRestoresQueueAndObserver() = runBlocking {
        val material = NoteMaterialStore.at(root).create(NoteDocument.create(), emptyList())
        val store = File(root, "note-material-versions")
        val ready = File(root, "note-material-versions.ready")
        Files.move(store.toPath(), ready.toPath())
        Files.createFile(store.toPath())

        val repository = NoteMaterialRepository(context, uploads)
        repository.reload()

        assertFalse(repository.state.value.loaded)
        assertTrue(repository.state.value.loadFailed)
        assertTrue(workManager.getWorkInfosForUniqueWork("note-material-${material.id}").get().isEmpty())

        Files.delete(store.toPath())
        Files.move(ready.toPath(), store.toPath())
        repository.reload()

        assertEquals(true, repository.state.value.loaded)
        assertFalse(repository.state.value.loadFailed)
        assertEquals(material.id, repository.state.value.entries.single().id)
        val workIds = workManager.getWorkInfosForUniqueWork("note-material-${material.id}").get()
            .map { it.id }.toSet()
        assertTrue(workIds.isNotEmpty())

        repository.initialize()
        assertEquals(workIds, workManager.getWorkInfosForUniqueWork("note-material-${material.id}").get()
            .map { it.id }.toSet())
    }
}
