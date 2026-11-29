package com.pim.app.notes

import android.content.Context
import android.content.ContextWrapper
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.core.auth.*
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.network.*
import com.pim.core.settings.*
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.io.IOException

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class NoteUploadBindingTest {
    private val server = MockWebServer()
    private lateinit var tokens: TokenManager
    private lateinit var settings: ServerSettingsStore
    private lateinit var binding: BoundUploadSession
    private lateinit var repository: NoteUploadRepository
    private val a = "11111111-1111-4111-8111-111111111111"
    private val b = "22222222-2222-4222-8222-222222222222"
    private val ok = """{"code":0,"message":"ok","data":"stored","timestamp":"2026-10-28T00:00:00Z"}"""

    @Before fun setUp() {
        server.start()
        val context = ApplicationProvider.getApplicationContext<Context>()
        tokens = TokenManager(object : SecurePreferencesFactory {
            override fun open() = context.getSharedPreferences("upload-auth-${newNoteId()}", Context.MODE_PRIVATE)
        }, nowMillis = { 1_000L })
        settings = ServerSettingsStore(context, tokens)
        settings.setBaseUrl(server.url("/api/v1/").toString())
        binding = BoundUploadSession(PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin, a)
        owner(a, "access-a")
        repository = NoteUploadRepository(ApplicationProvider.getApplicationContext(), tokens, settings,
            ApiClientProvider(OkHttpClient(), Json { ignoreUnknownKeys = true }, settings))
    }
    @After fun close() { server.shutdown() }
    private fun owner(id: String, access: String) {
        assertTrue(tokens.saveOwned(access, "refresh-$access", Long.MAX_VALUE, binding.serverIdentity, id, id.take(4)))
    }
    private fun api(refresh: AuthRefreshOperation = AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }, beforeAuth: (() -> Unit)? = null): ApiService {
        val coordinator = AuthRefreshCoordinator(tokens, refresh, nowMillis = { 1_000L })
        val client = OkHttpClient.Builder().apply {
            if (beforeAuth != null) addInterceptor { chain -> beforeAuth(); chain.proceed(chain.request()) }
        }.addInterceptor(AuthInterceptor(tokens, coordinator, settings)).build()
        return ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings).noteUploadApiService(binding)
    }
    private suspend fun send(api: ApiService) = api.uploadNoteMaterialPart(newNoteId(), 0, 0, "a".repeat(64), byteArrayOf(1, 2).toRequestBody())
    private suspend fun queuedUpload(): Pair<String, String> {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val notes = NoteFileStore(File(root, "notes"))
        val materials = NoteMaterialStore.at(root)
        val note = NoteDocument.create().withTitle("取消测试")
            .withBlocks(listOf(markdownBlock("# 取消测试\n\n固定材料")))
            .nextRevision()
        notes.save(note)
        val input = materials.create(note, emptyList())
        materials.prepare(input.id)
        val job = NoteUploadStore.at(root).create(
            materials.uploadSnapshot(input.id), binding.serverIdentity, binding.ownerId, "Alice",
        )
        return job.id to input.id
    }

    @Test fun headerUsesTheSameSnapshotAsTheCapturedOwner() = runBlocking {
        server.enqueue(MockResponse().setBody(ok)); send(api())
        assertEquals("Bearer access-a", server.takeRequest().getHeader("Authorization"))
    }
    @Test fun ownerSwitchBeforeActualHeaderAttachmentBlocksWithoutSendingOldMaterial() = runBlocking {
        var changed = false
        val api = api(beforeAuth = { if (!changed) { changed = true; owner(b, "access-b") } })
        try { send(api); fail("Must block") } catch (_: UploadSessionChangedException) { }
        assertEquals(0, server.requestCount); assertEquals(b, tokens.snapshot().ownerId)
    }
    @Test fun accountSwitchDuring401RefreshNeverRetriesOldMaterialWithNewUserToken() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401))
        val api = api(AuthRefreshOperation { _, _ -> owner(b, "access-b"); AuthRefreshResult.Rejected })
        try { send(api); fail("Must block retry") } catch (_: UploadSessionChangedException) { }
        assertEquals(1, server.requestCount)
        assertEquals("Bearer access-a", server.takeRequest().getHeader("Authorization"))
        assertEquals("access-b", tokens.accessToken())
    }
    @Test fun normalRefreshKeepsOwnerAndRotatesTheBearerForOneRetry() = runBlocking {
        server.enqueue(MockResponse().setResponseCode(401)); server.enqueue(MockResponse().setBody(ok))
        send(api(AuthRefreshOperation { _, _ -> AuthRefreshResult.Success(AuthTokens("new-a", "new-refresh", Long.MAX_VALUE), a, "alice") }))
        assertEquals("Bearer access-a", server.takeRequest().getHeader("Authorization"))
        assertEquals("Bearer new-a", server.takeRequest().getHeader("Authorization"))
        assertEquals(a, tokens.snapshot().ownerId)
    }
    @Test fun anotherServerAndLogoutBothBlockTheBoundClient() = runBlocking {
        val api = api(); settings.setBaseUrl("https://another.invalid/api/v1/")
        try { send(api); fail("Must block another target") } catch (_: UploadSessionChangedException) { }
        settings.setBaseUrl(server.url("/api/v1/").toString()); tokens.clear()
        try { send(api); fail("Must block logout") } catch (_: UploadSessionChangedException) { }
        assertEquals(0, server.requestCount)
    }
    @Test fun materialClientNeverFollowsProviderRedirectsWithCredentials() = runBlocking {
        val other = MockWebServer(); other.start()
        try {
            server.enqueue(MockResponse().setResponseCode(302).addHeader("Location", other.url("/steal")))
            try { send(api()); fail("Must expose redirect") } catch (e: retrofit2.HttpException) { assertEquals(302, e.code()) }
            assertEquals(0, other.requestCount); assertEquals(1, server.requestCount)
        } finally { other.shutdown() }
    }
    @Test fun boundClientCannotBeUsedAsAGenericAuthenticatedClient() = runBlocking {
        try { api().login(com.pim.core.contract.LoginRequest("unused", "unused")); fail("Must restrict routes") }
        catch (_: UploadSessionChangedException) { }
        assertEquals(0, server.requestCount)
    }

    @Test fun cancelConfirmsServerVersionWithoutDeletingTheFixedMaterial() = runBlocking {
        val (jobId, materialId) = queuedUpload()
        val job = NoteUploadStore.at(ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir).read(jobId)
        server.enqueue(MockResponse().setBody(ok))

        val message = repository.cancel(jobId)

        assertEquals("已取消服务器上的未完成上传；本机固定材料保留，可重新上传同一版本", message)
        val request = server.takeRequest()
        assertEquals("DELETE", request.method)
        assertEquals("/api/v1/native-notes/versions/${job.versionId}", request.path)
        assertEquals(NoteUploadPhase.Cancelled,
            NoteUploadStore.at(ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir).read(jobId).phase)
        assertEquals(materialId,
            NoteMaterialStore.at(ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir).read(materialId).id)
    }

    @Test fun missingServerVersionBecomesCancelledButConflictAndOfflineDoNotPretendSuccess() = runBlocking {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val (missingId, _) = queuedUpload()
        NoteUploadStore.at(root).update(missingId) { it.copy(phase = NoteUploadPhase.Failed) }
        server.enqueue(MockResponse().setResponseCode(404))
        assertTrue(repository.cancel(missingId).contains("未找到"))
        assertEquals(NoteUploadPhase.Cancelled, NoteUploadStore.at(root).read(missingId).phase)

        val (conflictId, _) = queuedUpload()
        NoteUploadStore.at(root).update(conflictId) { it.copy(phase = NoteUploadPhase.Uploading) }
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(MockResponse().setResponseCode(404))
        val conflictMessage = repository.cancel(conflictId)
        assertEquals("服务器已接收完整材料或该版本不能再取消；本机材料保留", conflictMessage)
        val preserved = NoteUploadStore.at(root).read(conflictId)
        assertEquals(NoteUploadPhase.Failed, preserved.phase)
        assertTrue(NoteMaterialStore.at(root).entries().any { it.id == preserved.versionId })

        owner(b, "access-b")
        assertTrue(repository.cancel(conflictId).contains("原账号"))
        assertEquals(3, server.requestCount)
    }

    @Test fun failedCancelStopsTheOrphanedActiveJobButKeepsItRetryable() = runBlocking {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val (id, materialId) = queuedUpload()
        NoteUploadStore.at(root).update(id) { it.copy(phase = NoteUploadPhase.Uploading) }
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(MockResponse().setResponseCode(404))

        val message = repository.cancel(id)

        assertTrue(message.contains("不能再取消"))
        val job = NoteUploadStore.at(root).read(id)
        assertEquals(NoteUploadPhase.Failed, job.phase)
        assertEquals(message, job.problem)
        assertEquals(0, job.retryNotBeforeMillis)
        assertEquals(materialId, NoteMaterialStore.at(root).read(materialId).id)
        assertTrue(NoteUploadStore.at(root).jobs().any { it.id == id })
        val displayed = checkNotNull(repository.state.value.jobs.firstOrNull { it.id == id })
        assertEquals(NoteUploadPhase.Failed, displayed.phase)
        assertTrue(displayed.id in repository.state.value.jobMessages)
        assertEquals(2, server.requestCount)
    }

    @Test fun conflictDuringCancelReconcilesTheExactVersionReceipt() = runBlocking {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val (id, _) = queuedUpload()
        NoteUploadStore.at(root).update(id) { it.copy(phase = NoteUploadPhase.Uploading) }
        val version = uploadingConflictVersion(id)
        val json = Json { encodeDefaults = true }
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(MockResponse().setBody(json.encodeToString(
            NoteMaterialVersionDtoApiResponse(0, version, "ok", "2026-11-23T00:00:00Z"))))
        server.enqueue(MockResponse().setResponseCode(404))

        val message = repository.cancel(id)

        assertTrue(message.contains("存在版本冲突"))
        val job = NoteUploadStore.at(root).read(id)
        assertEquals(NoteUploadPhase.Conflict, job.phase)
        assertEquals(job.versionId, job.serverUpload?.versionId)
        assertEquals("Uploaded", job.serverUpload?.phase)
        assertTrue(job.serverUpload?.hasConflict == true)
        assertEquals(3, server.requestCount)
    }

    @Test fun acceptedUploadDuringCancelBecomesUploadedNotCancelled() = runBlocking {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val (id, _) = queuedUpload()
        NoteUploadStore.at(root).update(id) { it.copy(phase = NoteUploadPhase.Uploading) }
        val version = uploadingConflictVersion(id, conflict = false)
        val json = Json { encodeDefaults = true }
        server.enqueue(MockResponse().setResponseCode(409))
        server.enqueue(MockResponse().setBody(json.encodeToString(
            NoteMaterialVersionDtoApiResponse(0, version, "ok", "2026-11-23T00:00:00Z"))))

        val message = repository.cancel(id)

        assertEquals("服务器已接收完整材料，未执行取消；本机固定材料保留", message)
        val job = NoteUploadStore.at(root).read(id)
        assertEquals(NoteUploadPhase.Uploaded, job.phase)
        assertEquals(job.versionId, job.serverUpload?.versionId)
        assertEquals("Uploaded", job.serverUpload?.phase)
        assertEquals(2, server.requestCount)
    }

    @Test fun unconfirmedCancelNetworkFailureDoesNotLeaveAnUploadingJobWithoutAWorker() = runBlocking {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val (id, _) = queuedUpload()
        NoteUploadStore.at(root).update(id) { it.copy(phase = NoteUploadPhase.Uploading) }
        server.enqueue(MockResponse().setResponseCode(503))

        val message = repository.cancel(id)

        assertTrue(message.contains("HTTP 503"))
        val job = NoteUploadStore.at(root).read(id)
        assertEquals(NoteUploadPhase.Failed, job.phase)
        assertEquals(message, job.problem)
        assertEquals(0, job.retryNotBeforeMillis)
    }

    @Test fun offlineCancelPreconditionDoesNotStopOrDowngradeTheActiveUpload() = runBlocking {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val (id, _) = queuedUpload()
        NoteUploadStore.at(root).update(id) { it.copy(phase = NoteUploadPhase.Uploading) }
        tokens.clear()

        val message = repository.cancel(id)

        assertTrue(message.contains("请先登录"))
        assertEquals(NoteUploadPhase.Uploading, NoteUploadStore.at(root).read(id).phase)
        assertEquals(0, server.requestCount)
    }

    @Test fun autoSubmitAuthorizationPersistsAcrossRepositoryRestartAndIsBoundToTheAccountAndServer() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = NoteUploadRepository(context, tokens, settings)
        val targetA = NoteUploadTarget(binding, "Alice")
        assertTrue(repository.authorizeAutoSubmit(targetA))
        val storedA = NoteAutoSubmitAuthorization(targetA.binding.serverIdentity, targetA.binding.ownerId)

        val restored = NoteUploadRepository(context, tokens, settings)
        assertEquals(storedA, restored.autoSubmitAuthorization.value)
        owner(b, "access-b")
        assertEquals(storedA, restored.autoSubmitAuthorization.value)
        assertFalse(restored.submitIfAuthorized(newNoteId()).authorized)

        owner(a, "access-a")
        val otherServerTarget = NoteUploadTarget(BoundUploadSession("https://another.invalid", a), "Alice")
        assertFalse(restored.authorizeAutoSubmit(otherServerTarget))
        assertEquals(storedA, restored.autoSubmitAuthorization.value)

        assertTrue(restored.revokeAutoSubmitDurably())
        assertNull(NoteUploadRepository(context, tokens, settings).autoSubmitAuthorization.value)
    }

    @Test fun accountChangeBeforeDurableAuthorizationPreventsEnablingIt() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val repository = NoteUploadRepository(context, tokens, settings)
        val staleTarget = NoteUploadTarget(binding, "Alice")
        owner(b, "access-b")

        assertFalse(repository.authorizeAutoSubmit(staleTarget))
        assertFalse(repository.submitIfAuthorized(newNoteId()).authorized)
        assertNull(repository.autoSubmitAuthorization.value)
    }

    @Test fun preparedVersionDefersInsteadOfRebindingItsIntentAfterAccountSwitch() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val root = File(context.cacheDir, "auto-submit-${newNoteId()}").apply { check(mkdirs()) }
        try {
            val isolatedContext = object : ContextWrapper(context) {
                override fun getNoBackupFilesDir(): File = root
            }
            val materials = NoteMaterialStore.at(root)
            val input = materials.create(NoteDocument.create(), emptyList())
            materials.prepare(input.id)
            val authorization = NoteAutoSubmitStore(isolatedContext)
            assertTrue(authorization.authorizeForVersion(NoteUploadTarget(binding, "Alice"), input.id))

            owner(b, "access-b")
            val repository = NoteUploadRepository(isolatedContext, tokens, settings)
            assertEquals(AutoSubmitWorkerOutcome.Deferred, repository.processAutoSubmit(input.id))
            assertNotNull(authorization.intent(input.id))
            assertTrue(NoteUploadStore.at(root).jobs().isEmpty())
            assertEquals(0, server.requestCount)
        } finally {
            root.deleteRecursively()
        }
    }

    private fun uploadingConflictVersion(id: String, conflict: Boolean = true): NoteMaterialVersionDto {
        val root = ApplicationProvider.getApplicationContext<Context>().noBackupFilesDir
        val job = NoteUploadStore.at(root).read(id)
        val snapshot = NoteMaterialStore.at(root).uploadSnapshot(job.versionId)
        val partSize = 1_048_576
        val receipt = NoteMaterialUploadDto(
            createdAt = "2026-11-23T00:00:00Z",
            currentVersionId = if (conflict) b else job.versionId,
            expiresAt = "2026-11-30T00:00:00Z",
            files = snapshot.files.mapIndexed { index, file ->
                val partCount = ((file.sizeBytes + partSize - 1) / partSize).toInt()
                NoteMaterialUploadFileDto(index, file.kind.name, partCount, file.path, file.sha256,
                    file.sizeBytes, (0 until partCount).toList())
            },
            hasConflict = conflict,
            isCurrent = !conflict,
            limits = NoteMaterialUploadLimitsDto(20_000, 8_388_608, 10, 20L * 1024 * 1024 * 1024,
                4L * 1024 * 1024 * 1024, 2_000, partSize, 168),
            noteId = job.noteId,
            phase = "Uploaded",
            versionId = job.versionId,
        )
        return NoteMaterialVersionDto(snapshot.inputJson, snapshot.manifestJson, receipt)
    }
}
