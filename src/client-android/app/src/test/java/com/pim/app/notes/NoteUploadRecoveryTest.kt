package com.pim.app.notes

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import androidx.work.ExistingWorkPolicy
import androidx.work.OneTimeWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.testing.WorkManagerTestInitHelper
import androidx.work.workDataOf
import com.pim.app.TestPimApp
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.network.ApiClientProvider
import com.pim.core.network.BoundUploadSession
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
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
class NoteUploadRecoveryTest {
    @get:Rule val temp = TemporaryFolder()

    private lateinit var context: Context
    private lateinit var root: File
    private lateinit var workManager: WorkManager
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var binding: BoundUploadSession
    private val owner = "11111111-1111-4111-8111-111111111111"
    private var uploadSequence = 0

    @Before fun setUp() {
        val app = ApplicationProvider.getApplicationContext<Context>()
        app.getSharedPreferences("native_note_upload_preferences", Context.MODE_PRIVATE).edit().clear().commit()
        WorkManagerTestInitHelper.initializeTestWorkManager(app)
        workManager = WorkManager.getInstance(app)

        root = File(temp.root, "no-backup").apply { check(mkdirs()) }
        context = object : ContextWrapper(app) {
            override fun getNoBackupFilesDir(): File = root
        }
        tokens = TokenManager(object : SecurePreferencesFactory {
            override fun open() = app.getSharedPreferences("note-upload-recovery-auth", Context.MODE_PRIVATE)
        }, nowMillis = { 1_000L })
        settings = ServerSettingsStore(app, tokens)
        settings.setBaseUrl("https://notes.example/api/v1/")
        binding = BoundUploadSession(PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin, owner)
        assertTrue(tokens.saveOwned("access", "refresh", Long.MAX_VALUE, binding.serverIdentity, owner, "Alice"))
    }

    @Test fun failedReadKeepsRecoveryFailedAndSuccessfulRetryRestoresQueueAutoSubmitAndWorkObserver() = runBlocking {
        val upload = createUploadJob()
        val materialId = createAuthorizedAutoSubmit()
        preEnqueueMaterialPreparation(materialId)
        breakUploadStore()

        val repository = NoteUploadRepository(context, tokens, settings)
        repository.reload()

        assertEquals(NoteUploadReadState.Failed, repository.state.value.readState)
        assertEquals(NoteUploadRecoveryStep.Failed, repository.state.value.recoveryStep)
        assertFalse(repository.state.value.loaded)
        assertTrue(repository.state.value.jobs.isEmpty())
        assertFalse(repository.state.value.workObserverActive)
        assertTrue(workManager.getWorkInfosByTag(NoteUploadWorker.TAG).get().isEmpty())
        assertTrue(workManager.getWorkInfosByTag(noteAutoSubmitVersionTag(materialId)).get().isEmpty())

        restoreUploadStore()
        repository.reload()

        val recovered = repository.state.value
        assertEquals(NoteUploadReadState.Ready, recovered.readState)
        assertEquals(NoteUploadRecoveryStep.Active, recovered.recoveryStep)
        assertTrue(recovered.loaded)
        assertTrue(recovered.workObserverActive)
        assertEquals(upload.id, recovered.jobs.single().id)
        assertEquals(1, workManager.getWorkInfosByTag(NoteUploadWorker.TAG).get().size)
        assertEquals(1, workManager.getWorkInfosByTag(noteAutoSubmitVersionTag(materialId)).get().size)

        val uploadWorkIds = workManager.getWorkInfosByTag(NoteUploadWorker.TAG).get().map { it.id }.toSet()
        val autoSubmitWorkIds = workManager.getWorkInfosByTag(noteAutoSubmitVersionTag(materialId)).get().map { it.id }.toSet()
        repository.initialize()
        repository.reload()
        assertEquals(uploadWorkIds, workManager.getWorkInfosByTag(NoteUploadWorker.TAG).get().map { it.id }.toSet())
        assertEquals(autoSubmitWorkIds,
            workManager.getWorkInfosByTag(noteAutoSubmitVersionTag(materialId)).get().map { it.id }.toSet())

        val later = createUploadJob()
        workManager.enqueue(OneTimeWorkRequestBuilder<NoteUploadWorker>()
            .setInitialDelay(1, TimeUnit.DAYS)
            .addTag(NoteUploadWorker.TAG)
            .build()).result.get()
        val observed = withTimeout(10_000) {
            repository.state.first { state -> state.jobs.any { it.id == later.id } }
        }
        assertTrue(observed.workObserverActive)
        assertEquals(NoteUploadRecoveryStep.Active, observed.recoveryStep)
    }

    @Test fun partialReadKeepsUsableJobsRecoveredAndSuccessfulRetryClearsTheWarning() = runBlocking {
        val upload = createUploadJob()
        File(File(root, "note-uploads"), "broken.json").writeText("{")
        val repository = NoteUploadRepository(context, tokens, settings)

        repository.reload()

        assertEquals(NoteUploadReadState.Partial, repository.state.value.readState)
        assertEquals(NoteUploadRecoveryStep.Active, repository.state.value.recoveryStep)
        assertTrue(repository.state.value.partialLoadFailed)
        assertTrue(repository.state.value.loadFailed)
        assertEquals(upload.id, repository.state.value.jobs.single().id)
        assertTrue(repository.state.value.workObserverActive)
        assertTrue(workManager.getWorkInfosByTag(NoteUploadWorker.TAG).get().isNotEmpty())

        File(File(root, "note-uploads"), "broken.json").delete()
        repository.reload()

        assertEquals(NoteUploadReadState.Ready, repository.state.value.readState)
        assertEquals(NoteUploadRecoveryStep.Active, repository.state.value.recoveryStep)
        assertFalse(repository.state.value.partialLoadFailed)
        assertFalse(repository.state.value.loadFailed)
        assertEquals(upload.id, repository.state.value.jobs.single().id)
    }

    @Test fun successfulRetryReconcilesEligibleServerReceipts() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            settings.setBaseUrl(server.url("/api/v1/").toString())
            binding = BoundUploadSession(PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin, owner)
            assertTrue(tokens.saveOwned("access", "refresh", Long.MAX_VALUE, binding.serverIdentity, owner, "Alice"))
            val upload = createUploadJob()
            NoteUploadStore.at(root).update(upload.id) {
                it.copy(phase = NoteUploadPhase.Uploaded, uploadedBytes = it.totalBytes)
            }
            breakUploadStore()

            val repository = NoteUploadRepository(
                context,
                tokens,
                settings,
                ApiClientProvider(OkHttpClient(), Json { ignoreUnknownKeys = true }, settings),
            )
            repository.reload()
            assertTrue(repository.state.value.totalLoadFailed)

            restoreUploadStore()
            server.enqueue(MockResponse().setResponseCode(404))
            repository.reload()

            assertEquals(NoteUploadRecoveryStep.Active, repository.state.value.recoveryStep)
            val request = checkNotNull(server.takeRequest(10, TimeUnit.SECONDS))
            assertEquals("GET", request.method)
            assertTrue(request.path.orEmpty().contains(upload.versionId))
        } finally {
            server.shutdown()
        }
    }

    private fun createUploadJob(): NoteUploadJob {
        val note = NoteDocument.create().withTitle("Upload ${++uploadSequence}")
            .withBlocks(listOf(markdownBlock("Upload $uploadSequence"))).nextRevision()
        NoteFileStore(File(root, "notes")).save(note)
        val materials = NoteMaterialStore.at(root)
        val input = materials.create(note, emptyList())
        materials.prepare(input.id)
        return NoteUploadStore.at(root).create(
            materials.uploadSnapshot(input.id), binding.serverIdentity, owner, "Alice",
        )
    }

    private fun createAuthorizedAutoSubmit(): String {
        val material = NoteMaterialStore.at(root).create(NoteDocument.create(), emptyList())
        val target = NoteUploadTarget(binding, "Alice")
        assertTrue(NoteAutoSubmitStore(context).authorizeForVersion(target, material.id))
        return material.id
    }

    private fun preEnqueueMaterialPreparation(materialId: String) {
        val preparation = OneTimeWorkRequestBuilder<NoteMaterialWorker>()
            .setInputData(workDataOf(NoteMaterialWorker.VERSION_ID to materialId))
            .setInitialDelay(1, TimeUnit.DAYS)
            .addTag(NoteMaterialWorker.TAG)
            .build()
        workManager.enqueueUniqueWork("note-material-$materialId", ExistingWorkPolicy.KEEP, preparation).result.get()
    }

    private fun breakUploadStore() {
        val store = File(root, "note-uploads")
        assertTrue(store.renameTo(File(root, "note-uploads.ready")))
        assertTrue(store.createNewFile())
    }

    private fun restoreUploadStore() {
        val store = File(root, "note-uploads")
        assertTrue(store.delete())
        assertTrue(File(root, "note-uploads.ready").renameTo(store))
    }
}
