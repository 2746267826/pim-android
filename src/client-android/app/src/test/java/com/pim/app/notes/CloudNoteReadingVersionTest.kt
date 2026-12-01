package com.pim.app.notes

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.pim.app.TestPimApp
import com.pim.core.auth.SecurePreferencesFactory
import com.pim.core.auth.TokenManager
import com.pim.core.contract.NoteMaterialUploadDto
import com.pim.core.contract.NoteMaterialUploadFileDto
import com.pim.core.contract.NoteMaterialUploadLimitsDto
import com.pim.core.contract.NoteMaterialVersionDto
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.network.ApiClientProvider
import com.pim.core.settings.PimServerEndpoints
import com.pim.core.settings.ServerSettingsStore
import java.io.File
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import okio.Buffer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = TestPimApp::class)
class CloudNoteReadingVersionTest {
    @get:Rule val temp = TemporaryFolder()

    @Test
    fun aLegacyRevisionOnlyBindingAdoptsTheCurrentPackageWithTheSameRevision() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val id = newNoteId()
        val noteStore = NoteFileStore(File(context.noBackupFilesDir, "notes"))
        clean(context, id)
        val local = note(id, revision = 3, title = "本机旧版", body = "本机旧正文")
        noteStore.installCloudDocument(local, emptyMap())

        val server = MockWebServer()
        server.start()
        try {
            val auth = TokenManager(object : SecurePreferencesFactory {
                override fun open() = context.getSharedPreferences(
                    "cloud-reading-version-${System.nanoTime()}",
                    Context.MODE_PRIVATE,
                )
            }, nowMillis = { 1_000L })
            val settings = ServerSettingsStore(context, auth)
            settings.setBaseUrl(server.url("/api/v1/").toString())
            val origin = PimServerEndpoints.from(settings.getBaseUrl()).trustedOrigin
            val ownerId = newNoteId()
            assertTrue(auth.saveOwned("access", "refresh", Long.MAX_VALUE, origin, ownerId, "qa"))
            val bindings = NoteSearchBindingStore(File(temp.root, "bindings"))
            val repository = CloudNoteRepository(
                context,
                ApiClientProvider(OkHttpClient(), Json { ignoreUnknownKeys = true }, settings),
                auth,
                settings,
                bindings,
            )
            val target = checkNotNull(repository.target())
            bindings.bind(id, target.binding, local.revision)

            val versionId = newNoteId()
            val current = note(id, revision = 2, title = "同修订云端新版", body = "同修订云端新正文")
            val input = NoteMaterialInput(versionId, 1_000L, current.source, emptyList())
            val inputJson = NoteJson.encodeToString(input)
            val noteBytes = current.source.toString().toByteArray()
            val markdownBytes = "同修订云端新正文".toByteArray()
            val manifest = NoteMaterialManifest(
                versionId = versionId,
                noteId = id,
                revision = current.revision,
                inputSha256 = sha256(inputJson),
                files = listOf(
                    NoteMaterialFile("note.json", NoteMaterialKind.Document, sha256(noteBytes), noteBytes.size.toLong()),
                    NoteMaterialFile("document.md", NoteMaterialKind.Markdown, sha256(markdownBytes), markdownBytes.size.toLong()),
                ),
            )
            val version = NoteMaterialVersionDto(
                inputJson = inputJson,
                manifestJson = NoteJson.encodeToString(manifest),
                upload = NoteMaterialUploadDto(
                    createdAt = "2026-12-01T00:00:00Z",
                    currentVersionId = versionId,
                    expiresAt = "2099-01-01T00:00:00Z",
                    files = listOf(
                        NoteMaterialUploadFileDto(0, "Document", 1, "note.json", sha256(noteBytes), noteBytes.size.toLong(), listOf(0)),
                        NoteMaterialUploadFileDto(1, "Markdown", 1, "document.md", sha256(markdownBytes), markdownBytes.size.toLong(), listOf(0)),
                    ),
                    hasConflict = false,
                    isCurrent = true,
                    limits = NoteMaterialUploadLimitsDto(2048, 1_000_000, 10, Long.MAX_VALUE, 64 * 1024 * 1024, 10, 5 * 1024 * 1024, 24),
                    noteId = id,
                    phase = "Uploaded",
                    versionId = versionId,
                ),
            )
            val json = Json { ignoreUnknownKeys = true }
            val currentResponse = json.encodeToString(
                NoteMaterialVersionDtoApiResponse(0, version, "ok", "2026-12-01T00:00:00Z"),
            )
            val fileBytes = listOf(noteBytes, markdownBytes)
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.path.orEmpty()
                    return when {
                        path.endsWith("/current") ->
                            MockResponse().setBody(currentResponse)
                                .setHeader("Content-Type", "application/json; charset=utf-8".toMediaType())
                        "/files/" in path -> {
                            val body = fileBytes[path.substringAfterLast('/').toInt()]
                            MockResponse().setBody(Buffer().write(body))
                        }
                        else -> MockResponse().setResponseCode(404)
                    }
                }
            }

            val update = checkNotNull(repository.fetchReadingUpdate(id, local.revision, target))
            assertEquals("旧绑定必须采用同修订的另一版本身份", versionId, update.versionId)
            assertEquals("同修订新版正文必须读回", current.source, update.note.source)
        } finally {
            server.shutdown()
        }
    }

    private fun note(id: String, revision: Long, title: String, body: String) = NoteDocument(
        JsonObject(
            NoteDocument.create().source + mapOf(
                "id" to JsonPrimitive(id),
                "revision" to JsonPrimitive(revision),
                "title" to JsonPrimitive(title),
                "blocks" to JsonArray(listOf(markdownBlock(body))),
            ),
        ),
    )

    private fun sha256(value: String) = sha256(value.toByteArray())

    private fun sha256(value: ByteArray) = java.security.MessageDigest.getInstance("SHA-256")
        .digest(value).joinToString("") { "%02x".format(it) }

    private fun clean(context: Context, id: String) {
        File(context.noBackupFilesDir, "notes/$id").deleteRecursively()
        File(context.noBackupFilesDir, "cloud-recording-archives/$id").deleteRecursively()
    }
}
