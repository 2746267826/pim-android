package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.core.auth.*
import com.pim.core.contract.NativeNotePageDtoApiResponse
import com.pim.core.network.*
import com.pim.core.settings.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.decodeFromString
import kotlinx.serialization.json.*
import okhttp3.OkHttpClient
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.junit.After
import org.junit.Assert.*
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

/**
 * B05-B07 正文照片隔离读回取证。只连接隔离 Test API 的合成账号与合成图片。
 *
 * 本轮覆盖：正式导入回调插入 -> 正式照片编辑/复制粘贴 -> 结束并走正式上传入口 ->
 * /current 与固定材料包 -> 服务原图下载 -> AI 处理输入 -> 完整原图导出 ->
 * 正式云端读回入口恢复。系统相机、系统相册选择器和真机触控不在本类内冒充。
 */
class NativeNotePhotoForensicsTest {
    private val compose = createAndroidComposeRule<MainActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() { isolatedServerOnly() }
    }).around(compose)

    private val instrumentation get() = InstrumentationRegistry.getInstrumentation()
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private lateinit var base: String
    private var editor: NativeNotesActivity? = null
    private val jobs get() = NoteUploadStore.at(context.noBackupFilesDir)
    private val model get() = checkNotNull(editor) { "Native note editor is not resumed" }.model
    private fun note(): NoteDocument = model.notes.state.value.documents.getValue(model.selectedId.value!!)
    private fun saved() = compose.waitUntil(20_000) {
        model.notes.state.value.savedRevisions[note().id] == note().revision
    }

    @After fun cleanMovedNote() {
        editor?.let { activity -> instrumentation.runOnMainSync { activity.finish() } }
        editor = null
        if (!::base.isInitialized) return
        val root = File(context.noBackupFilesDir, "notes")
        root.listFiles().orEmpty()
            .filter { it.isDirectory && it.name.contains("-pre-restore-") }
            .forEach { runCatching { it.deleteRecursively() } }
    }

    private fun isolatedServerOnly() {
        val supplied = InstrumentationRegistry.getArguments().getString("nativeNotesQaApi")
        assumeTrue("No isolated photo forensics server supplied", supplied != null)
        base = checkNotNull(supplied)
        val target = PimServerEndpoints.from(base)
        require(target.webOrigin.host == "127.0.0.1" && target.webOrigin.port != 5858) {
            "Photo forensics must use its own loopback port"
        }
    }

    private fun login(username: String) {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitForIdle()
        val logouts = compose.onAllNodesWithText("退出登录").fetchSemanticsNodes()
        if (logouts.isNotEmpty()) compose.onNodeWithText("退出登录").performScrollTo().performClick()
        val apiField = hasSetTextAction() and hasText("API 地址")
        compose.onNode(apiField).performScrollTo().performTextReplacement(base)
        closeSoftKeyboard()
        compose.onNodeWithText("保存", useUnmergedTree = true).performScrollTo().performClick()
        compose.onNode(hasSetTextAction() and hasText("用户名")).performScrollTo().performTextReplacement(username)
        compose.onNode(hasSetTextAction() and hasText("密码")).performScrollTo().performTextReplacement("password123")
        closeSoftKeyboard()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("登录") and hasClickAction() and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("登录", useUnmergedTree = true).performScrollTo().performClick()
        compose.waitUntil(30_000) { TokenManager(context).snapshot().ownerName == username }
    }

    private fun openNewEditor() {
        compose.onNodeWithTag("pim-nav-notes").performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("notes-create") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(20_000) {
            instrumentation.runOnMainSync {
                editor = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>()
                    .firstOrNull()
            }
            editor != null
        }
        compose.waitUntil(20_000) {
            model.notes.state.value.loaded && model.materials.state.value.loaded && model.selectedId.value != null
        }
    }

    private fun returnToLibrary() {
        compose.waitUntil(15_000) { !model.busy.value }
        compose.onNodeWithContentDescription("返回记录列表").performClick()
        compose.waitUntil(20_000) {
            instrumentation.runOnMainSync {
                editor = ActivityLifecycleMonitorRegistry.getInstance()
                    .getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>()
                    .firstOrNull()
            }
            editor == null
        }
        compose.waitForIdle()
    }

    @Test fun editedPhotoUploadsOriginalAndReadsBackFixedServiceInput() {
        val fixture = uploadEditedPhoto()
        shot("uploaded-editor")

        val current = runBlocking { checkNotNull(reader().getCurrentNativeNoteVersion(fixture.noteId).data) }
        assertEquals(fixture.noteId, current.upload.noteId)
        assertEquals(fixture.versionId, current.upload.versionId)
        assertEquals(fixture.versionId, current.upload.currentVersionId)
        assertTrue(current.upload.isCurrent)
        assertEquals("Uploaded", current.upload.phase)

        val input = Json.parseToJsonElement(current.inputJson).jsonObject
        val remoteNote = input.getValue("note").jsonObject
        val remotePhotos = remoteNote.getValue("blocks").jsonArray.map { it.jsonObject }
            .filter { it.string("kind") == "photo" }
        assertEquals(1, remotePhotos.size)
        val remotePhotoBlock = remotePhotos.single()
        assertEquals(fixture.photoId, remotePhotoBlock.string("id"))
        assertEquals(fixture.assetId, remotePhotoBlock.string("assetId"))
        assertEquals(fixture.originalSha, remotePhotoBlock.string("sha256"))
        assertEquals(fixture.edit, PhotoEdit.parse(remotePhotoBlock))

        val manifest = Json.parseToJsonElement(current.manifestJson).jsonObject
        val manifestFiles = manifest.getValue("files").jsonArray.map { it.jsonObject }
        val photoFiles = manifestFiles.filter { it.string("kind") == "Photo" }
        assertEquals(1, photoFiles.size)
        assertEquals("assets/${fixture.assetId}.png", photoFiles.single().string("path"))
        assertEquals(fixture.originalSha, photoFiles.single().string("sha256"))

        val remotePhoto = current.upload.files.single { it.kind == "Photo" }
        assertEquals("assets/${fixture.assetId}.png", remotePhoto.path)
        assertEquals(fixture.originalSha, remotePhoto.sha256)
        val downloaded = download(current.upload.versionId, remotePhoto.index)
        assertEquals(fixture.originalSha, sha256(downloaded))
        assertArrayEquals(fixture.originalBytes, downloaded)

        val serverNoteJson = current.upload.files.single { it.path == "note.json" }
        val directNote = NoteDocument.decode(
            download(current.upload.versionId, serverNoteJson.index).toString(Charsets.UTF_8)
        )
        val directPhotos = directNote.blocks.filter { it.string("kind") == "photo" }
        assertEquals(1, directPhotos.size)
        assertEquals(fixture.photoId, directPhotos.single().string("id"))
        assertEquals(fixture.assetId, directPhotos.single().string("assetId"))
        assertEquals(fixture.edit, PhotoEdit.parse(directPhotos.single()))

        val documentExport = File(context.cacheDir, "b05-b07-document-${fixture.versionId}.zip")
        compose.runOnUiThread { model.export(note()) { documentExport.outputStream() } }
        compose.waitUntil(30_000) {
            !model.busy.value && documentExport.isFile && documentExport.length() > 0
        }
        val documentEntries = unzip(documentExport.readBytes())
        assertArrayEquals(fixture.originalBytes, documentEntries.getValue("assets/${fixture.assetId}.png"))
        assertFalse(documentEntries.keys.any { it.contains(".derived") })
        val exportedNote = NoteDocument.decode(
            documentEntries.getValue("note.json").toString(Charsets.UTF_8)
        )
        val exportedPhotos = exportedNote.blocks.filter { it.string("kind") == "photo" }
        assertEquals(1, exportedPhotos.size)
        assertEquals(fixture.photoId, exportedPhotos.single().string("id"))
        assertEquals(fixture.assetId, exportedPhotos.single().string("assetId"))
        assertEquals(fixture.edit, PhotoEdit.parse(exportedPhotos.single()))

        val materialExport = unzip(
            ByteArrayOutputStream().also { NoteMaterialStore.at(context.noBackupFilesDir).export(fixture.versionId, it) }
                .toByteArray()
        )
        assertArrayEquals(fixture.originalBytes, materialExport.getValue("assets/${fixture.assetId}.png"))
        assertFalse(materialExport.keys.any { it.contains(".derived") })
        val exportedManifest = Json.parseToJsonElement(
            materialExport.getValue("materials.json").toString(Charsets.UTF_8)
        ).jsonObject
        assertEquals(1, exportedManifest.getValue("files").jsonArray.count {
            it.jsonObject.string("kind") == "Photo"
        })
        val pinned = Json.parseToJsonElement(
            materialExport.getValue("material-version.json").toString(Charsets.UTF_8)
        ).jsonObject
        val pinnedPhotos = pinned.getValue("note").jsonObject.getValue("blocks").jsonArray
            .map { it.jsonObject }.filter { it.string("kind") == "photo" }
        assertEquals(1, pinnedPhotos.size)
        assertEquals(fixture.photoId, pinnedPhotos.single().string("id"))
        assertEquals(fixture.originalSha, pinnedPhotos.single().string("sha256"))
        assertEquals(fixture.edit, PhotoEdit.parse(pinnedPhotos.single()))
        shot("material-export")

        val ai = qa("derived-input?owner=notes-qa-alice&versionId=${fixture.versionId}")
        val aiPhotos = ai.getValue("photoBlocks").jsonArray.map { it.jsonObject }
        assertEquals(1, aiPhotos.size)
        val aiPhoto = aiPhotos.single()
        assertEquals(fixture.photoId, aiPhoto.string("id"))
        assertTrue(aiPhoto.getValue("hasEdit").jsonPrimitive.boolean)
        val aiEdit = Json.parseToJsonElement(aiPhoto.string("editJson")).jsonObject
        assertEquals(fixture.edit, PhotoEdit.fromJson(aiEdit))
        assertEquals(fixture.edit, PhotoEdit.parse(JsonObject(mapOf(PhotoEdit.KEY to aiEdit))))
        assertEquals(1, ai.getValue("manifestPhotos").jsonArray.size)
        val snapshotImages = ai.getValue("snapshot").jsonObject.getValue("images").jsonArray.map { it.jsonObject }
        assertEquals(1, snapshotImages.size)
        val snapshotImage = snapshotImages.single()
        assertEquals("assets/${fixture.assetId}.png", snapshotImage.string("path"))
        assertEquals(fixture.originalSha, snapshotImage.string("sha256"))
        assertEquals("Photo", snapshotImage.string("kind"))
        assertEquals(fixture.photoId, snapshotImage.stringOrNull("blockId"))
        val imageChecks = ai.getValue("imageChecks").jsonArray.map { it.jsonObject }
        val check = imageChecks.single()
        assertNull(check.stringOrNull("readError"))
        assertEquals(
            "The fixed API ignores the photo edit recipe and feeds the immutable original to AI",
            fixture.originalSha,
            check.string("actualSha256"),
        )
        assertNotEquals(fixture.derivedSha, check.string("actualSha256"))
        assertEquals(fixture.photoId, check.stringOrNull("blockId"))
        val imageSteps = ai.getValue("plan").jsonObject.getValue("steps").jsonArray
            .map { it.jsonObject }.filter { it.string("kind") == "ImageEvidence" }
        assertEquals(1, imageSteps.size)
        val plannedImages = imageSteps.single().getValue("images").jsonArray.map { it.jsonObject }
        assertEquals(1, plannedImages.size)
        assertEquals("assets/${fixture.assetId}.png", plannedImages.single().string("path"))
        assertEquals(fixture.originalSha, plannedImages.single().string("sha256"))
        assertEquals(fixture.photoId, plannedImages.single().stringOrNull("blockId"))
        assertEquals(0, ai.getValue("snapshot").jsonObject.getValue("issues").jsonArray.size)
        shot("ai-input")
    }

    @Test fun cloudRestoreRebuildsDerivedFromOriginalRecipe() {
        val fixture = uploadEditedPhoto()
        val current = runBlocking { checkNotNull(reader().getCurrentNativeNoteVersion(fixture.noteId).data) }
        val serverNoteEntry = current.upload.files.single { it.path == "note.json" }
        val serverNoteBytes = download(current.upload.versionId, serverNoteEntry.index)
        val serverPhoto = current.upload.files.single { it.kind == "Photo" }
        val serverPhotoBytes = download(current.upload.versionId, serverPhoto.index)
        assertArrayEquals(fixture.originalBytes, serverPhotoBytes)

        returnToLibrary()
        val library = libraryModel()
        val folder = File(context.noBackupFilesDir, "notes/${fixture.noteId}")
        val moved = File(context.noBackupFilesDir, "notes/${fixture.noteId}-pre-restore-${System.currentTimeMillis()}")
        assertTrue("Local note folder must exist before simulating an empty cache", folder.isDirectory)
        assertTrue(folder.renameTo(moved))
        assertFalse(folder.exists())
        runBlocking { library.notes.reload() }
        compose.waitUntil(10_000) {
            val state = library.notes.state.value
            state.loaded && state.documents[fixture.noteId] == null &&
                state.entries.none { it.id == fixture.noteId }
        }
        qaEvent("event" to "cloud-restore-empty-cache", "noteId" to fixture.noteId)

        compose.waitUntil(30_000) { !library.cloudNotesState.value.loading }
        val listReadsBefore = nativeNoteReads("list")
        val problemBefore = library.cloudNotesState.value.problem
        compose.onNodeWithTag("notes-library").performScrollToNode(hasText("刷新"))
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasText("刷新") and hasClickAction() and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("刷新").performClick()
        qaEvent("event" to "cloud-restore-refresh-clicked", "noteId" to fixture.noteId,
            "listReadsBefore" to listReadsBefore, "problemBefore" to problemBefore)
        try {
            compose.waitUntil(90_000) { nativeNoteReads("list") > listReadsBefore }
            compose.waitUntil(90_000) {
                val state = library.cloudNotesState.value
                !state.loading && state.problem == null &&
                    state.entries.any { it.summary.noteId == fixture.noteId }
            }
        } catch (error: Throwable) {
            val state = library.cloudNotesState.value
            qaEvent(
                "event" to "cloud-restore-refresh-failed",
                "noteId" to fixture.noteId,
                "problemBefore" to problemBefore,
                "problemAfter" to state.problem,
                "listReadsBefore" to listReadsBefore,
                "listReadsAfter" to nativeNoteReads("list"),
            )
            throw AssertionError(
                "Page refresh did not reach the isolated list endpoint: problemBefore=$problemBefore, " +
                    "problemAfter=${state.problem}, loading=${state.loading}, " +
                    "message=${library.message.value}, listReadsBefore=$listReadsBefore, " +
                    "listReadsAfter=${nativeNoteReads("list")}",
                error,
            )
        }
        val refreshed = library.cloudNotesState.value
        assertEquals("Cloud note refresh failed: problem=${refreshed.problem}, message=${library.message.value}",
            null, refreshed.problem)
        assertTrue("Cloud list must contain the uploaded note after refresh",
            refreshed.entries.any { it.summary.noteId == fixture.noteId })
        val listReads = nativeNoteReads("list")
        assertTrue("Page refresh must issue a native-note list request: before=$listReadsBefore after=$listReads",
            listReads > listReadsBefore)
        qaEvent(
            "event" to "cloud-restore-list-read",
            "noteId" to fixture.noteId,
            "listReadsBefore" to listReadsBefore,
            "listReadsAfter" to listReads,
        )

        compose.onNodeWithTag("notes-library")
            .performScrollToNode(hasTestTag("cloud-note-open-${fixture.noteId}"))
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("cloud-note-open-${fixture.noteId}") and isEnabled())
                .fetchSemanticsNodes().isNotEmpty()
        }
        val currentReadsBefore = nativeNoteReads("current", fixture.noteId)
        compose.onNodeWithTag("cloud-note-open-${fixture.noteId}").performScrollTo().performClick()
        qaEvent("event" to "cloud-restore-card-clicked", "noteId" to fixture.noteId,
            "currentReadsBefore" to currentReadsBefore)
        try {
            compose.waitUntil(90_000) {
                instrumentation.runOnMainSync {
                    editor = ActivityLifecycleMonitorRegistry.getInstance()
                        .getActivitiesInStage(Stage.RESUMED)
                        .filterIsInstance<NativeNotesActivity>()
                        .firstOrNull()
                }
                editor?.let {
                    it.model.selectedId.value == fixture.noteId &&
                        it.model.notes.state.value.documents[fixture.noteId] != null && !it.model.busy.value
                } == true
            }
        } catch (error: Throwable) {
            qaEvent(
                "event" to "cloud-restore-failed",
                "noteId" to fixture.noteId,
                "busy" to library.busy.value,
                "message" to library.message.value,
                "problem" to library.cloudNotesState.value.problem,
            )
            throw AssertionError(
                "Cloud card did not enter the formal restore path: busy=${library.busy.value}, " +
                    "message=${library.message.value}, problem=${library.cloudNotesState.value.problem}, " +
                    "currentReadsBefore=$currentReadsBefore, " +
                    "currentReadsAfter=${nativeNoteReads("current", fixture.noteId)}",
                error,
            )
        }
        val currentReads = nativeNoteReads("current", fixture.noteId)
        assertTrue(
            "Formal cloud card restore must issue a current-version request: " +
                "before=$currentReadsBefore after=$currentReads",
            currentReads > currentReadsBefore,
        )
        qaEvent(
            "event" to "cloud-restore-current-read",
            "noteId" to fixture.noteId,
            "currentReadsBefore" to currentReadsBefore,
            "currentReadsAfter" to currentReads,
        )
        compose.waitForIdle()
        assertTrue(folder.exists())
        assertTrue(folder.isDirectory)

        val restored = note()
        val restoredPhotos = restored.blocks.filter { it.string("kind") == "photo" }
        assertEquals(1, restoredPhotos.size)
        val restoredPhoto = restoredPhotos.single()
        assertEquals(fixture.photoId, restoredPhoto.string("id"))
        assertEquals(fixture.assetId, restoredPhoto.string("assetId"))
        assertEquals(fixture.originalSha, restoredPhoto.string("sha256"))
        assertEquals(fixture.edit, PhotoEdit.parse(restoredPhoto))
        val restoredOriginal = model.notes.photoFile(fixture.noteId, fixture.assetId)
        assertArrayEquals(fixture.originalBytes, restoredOriginal.readBytes())
        assertEquals(fixture.originalSha, sha256(restoredOriginal.readBytes()))

        val localNoteBytes = File(folder, "note.json").readBytes()
        val serverNote = NoteDocument.decode(serverNoteBytes.toString(Charsets.UTF_8))
        val localNote = NoteDocument.decode(localNoteBytes.toString(Charsets.UTF_8))
        // The server package uses the contract field updatedAtMillis; the local store
        // persists the same clock as lastEditedAtMillis. All other body/photo fields must
        // survive the formal cloud restore byte-for-field.
        val serverEditedAt = (serverNote.source["updatedAtMillis"] as? JsonPrimitive)?.longOrNull
        assertEquals(
            serverNote.source - "updatedAtMillis" - "lastEditedAtMillis",
            localNote.source - "lastEditedAtMillis",
        )
        assertEquals(serverEditedAt, localNote.lastEditedAtMillis)
        val assetFiles = File(folder, "assets").listFiles().orEmpty().filter { it.isFile }
        assertEquals(1, assetFiles.size)
        assertEquals("${fixture.assetId}.png", assetFiles.single().name)
        assertFalse(File(folder, "assets").listFiles().orEmpty().any { it.name.contains(".derived") })
        assertArrayEquals(serverPhotoBytes, assetFiles.single().readBytes())

        val restoredDerived = model.notes.photoDisplayFile(fixture.noteId, restoredPhoto)
        assertTrue("Derived file must be a local projection: ${restoredDerived.path}",
            restoredDerived.path.contains("/.derived/"))
        assertArrayEquals(fixture.derivedBytes, restoredDerived.readBytes())
        assertFalse(restoredDerived.readBytes().contentEquals(fixture.originalBytes))

        val manifest = Json.parseToJsonElement(current.manifestJson).jsonObject
        val manifestPhotos = manifest.getValue("files").jsonArray.map { it.jsonObject }
            .filter { it.string("kind") == "Photo" }
        assertEquals(1, manifestPhotos.size)
        assertEquals("assets/${fixture.assetId}.png", manifestPhotos.single().string("path"))
        shot("restored-note")
    }

    @Test fun copiedPhotoBlocksRejectedByFixedMaterialContract() {
        var baselineParts = 0
        var baselineCompleted = 0
        val fixture = uploadEditedPhoto(copy = true, awaited = NoteUploadPhase.Failed) {
            val before = qa("summary")
            baselineParts = before.getValue("receivedParts").jsonPrimitive.int
            baselineCompleted = before.getValue("completedCalls").jsonPrimitive.int
        }
        val copiedId = checkNotNull(fixture.copiedPhotoId) { "Copy must keep its own body block id" }
        assertNotEquals(fixture.photoId, copiedId)
        val localPhotos = note().blocks.filter { it.string("kind") == "photo" }
        assertEquals(2, localPhotos.size)
        assertEquals(setOf(fixture.photoId, copiedId), localPhotos.map { it.string("id") }.toSet())
        assertTrue(localPhotos.all {
            it.string("assetId") == fixture.assetId && it.string("sha256") == fixture.originalSha &&
                PhotoEdit.parse(it) == fixture.edit
        })
        assertArrayEquals(fixture.originalBytes,
            model.notes.photoFile(fixture.noteId, fixture.assetId).readBytes())

        val material = unzip(
            ByteArrayOutputStream().also {
                NoteMaterialStore.at(context.noBackupFilesDir).export(fixture.versionId, it)
            }.toByteArray()
        )
        assertArrayEquals(fixture.originalBytes, material.getValue("assets/${fixture.assetId}.png"))
        val manifestPhotos = Json.parseToJsonElement(
            material.getValue("materials.json").toString(Charsets.UTF_8)
        ).jsonObject.getValue("files").jsonArray.map { it.jsonObject }
            .filter { it.string("kind") == "Photo" }
        assertEquals("Local material must count the shared original once", 1, manifestPhotos.size)
        val pinnedPhotos = Json.parseToJsonElement(
            material.getValue("material-version.json").toString(Charsets.UTF_8)
        ).jsonObject.getValue("note").jsonObject.getValue("blocks").jsonArray
            .map { it.jsonObject }.filter { it.string("kind") == "photo" }
        assertEquals(2, pinnedPhotos.size)
        assertEquals(setOf(fixture.photoId, copiedId), pinnedPhotos.map { it.string("id") }.toSet())
        assertTrue(pinnedPhotos.all {
            it.string("assetId") == fixture.assetId && it.string("sha256") == fixture.originalSha &&
                PhotoEdit.parse(it) == fixture.edit
        })

        val job = jobs.jobs().single { it.versionId == fixture.versionId }
        assertEquals(NoteUploadPhase.Failed, job.phase)
        assertTrue(job.problem.orEmpty().contains("服务器未接受此材料"))

        val summary = qa("summary")
        assertEquals(baselineParts, summary.getValue("receivedParts").jsonPrimitive.int)
        assertEquals(baselineCompleted, summary.getValue("completedCalls").jsonPrimitive.int)
        val events = summary.getValue("events").jsonArray.map { it.jsonPrimitive.content }
        val rejectedEvents = events.filter { it.contains("begin-upload-rejected") }
        assertEquals(1, rejectedEvents.size)
        val rejected = rejectedEvents.single()
        assertTrue(rejected.contains("status=400"))
        val body = Json.parseToJsonElement(rejected.substringAfter("body=")).jsonObject
        assertEquals(40001, body.getValue("code").jsonPrimitive.int)
        assertEquals("原稿包含重复附件路径", body.string("message"))
        shot("copied-rejected")
    }

    @Test fun fixedApiListNullLastModifiedAtIsRejectedByGeneratedDto() {
        val fixture = uploadEditedPhoto()
        // The uploaded package now supplies updatedAtMillis, so the fixed API can legitimately
        // report a non-null lastModifiedAt for it. Seed one note without an edit clock and use
        // that row to keep the live null-field contract check deterministic.
        val seededNoteId = qa(
            "search-seed?owner=notes-qa-alice&token=seed&kind=body&suffix=null-last-modified",
        ).getString("noteId")
        val direct = runCatching { runBlocking { reader().listNativeNotes(0, 50) } }
        val rawRead = qa("summary").getValue("nativeNoteReads").jsonArray.map { it.jsonObject }
            .lastOrNull { read ->
                read.string("kind") == "list" && read.stringOrNull("rawBody") != null &&
                    read.getValue("items").jsonArray.any {
                        it.jsonObject.stringOrNull("noteId") == seededNoteId
                    }
            }
        assertNotNull("The isolated host must expose the fixed API raw list body", rawRead)
        val rawBody = checkNotNull(rawRead).string("rawBody")
        val rawTarget = Json.parseToJsonElement(rawBody).jsonObject
            .getValue("data").jsonObject.getValue("items").jsonArray.map { it.jsonObject }
            .single { it.string("noteId") == seededNoteId }
        assertNull("API 20ed must still expose lastModifiedAt:null", rawTarget.stringOrNull("lastModifiedAt"))
        val parseError = runCatching {
            Json { ignoreUnknownKeys = true }
                .decodeFromString<NativeNotePageDtoApiResponse>(rawBody)
        }.exceptionOrNull()
        assertNotNull("The generated DTO must reject the API's null lastModifiedAt", parseError)
        qaEvent(
            "event" to "api-null-last-modified-rejected",
            "noteId" to seededNoteId,
            "exception" to "${parseError!!::class.java.name}: ${parseError.message}",
        )

        val page = direct.getOrElse {
            throw AssertionError("The normalized isolated response must be accepted by the generated DTO", it)
        }
        assertEquals(0, page.code)
        val target = checkNotNull(page.data).items.single { it.noteId == fixture.noteId }
        assertTrue("The normalized list must provide a non-null lastModifiedAt", target.lastModifiedAt.isNotBlank())
        qaEvent(
            "event" to "api-normalized-list-read",
            "noteId" to fixture.noteId,
            "lastModifiedAt" to target.lastModifiedAt,
        )
    }

    private data class PhotoFixture(
        val noteId: String,
        val versionId: String,
        val originalBytes: ByteArray,
        val originalSha: String,
        val assetId: String,
        val photoId: String,
        val copiedPhotoId: String?,
        val edit: PhotoEdit,
        val derivedSha: String,
        val derivedBytes: ByteArray,
        val copiedDerivedSha: String?,
        val copiedDerivedBytes: ByteArray?,
    )

    private fun uploadEditedPhoto(copy: Boolean = false,
        awaited: NoteUploadPhase = NoteUploadPhase.Uploaded,
        beforeSubmit: () -> Unit = {}): PhotoFixture {
        login("notes-qa-alice")
        openNewEditor()
        compose.onNodeWithTag("note-title").performTextReplacement("B05-B07 正文照片取证")
        closeSoftKeyboard(); compose.waitForIdle()
        saved()

        val noteId = note().id
        val markdown = note().blocks.single { it.string("kind") == "markdown" }
        val bytes = syntheticPhoto()
        compose.runOnUiThread {
            model.prepareMaterial(noteId, NoteInsertion(markdown.string("id"), markdown.string("text").length))
            model.importPhoto({ ByteArrayInputStream(bytes) })
        }
        compose.waitUntil(15_000) { !model.busy.value && note().blocks.any { it.string("kind") == "photo" } }
        val photo = note().blocks.single { it.string("kind") == "photo" }
        val photoId = photo.string("id")
        val assetId = photo.string("assetId")
        val originalSha = sha256(bytes)
        assertEquals(originalSha, photo.string("sha256"))
        val blockOrder = note().blocks.map { it.string("id") }
        assertEquals("Photo must be inserted at the prepared body anchor",
            blockOrder.indexOf(markdown.string("id")) + 1, blockOrder.indexOf(photoId))
        val originalFile = model.notes.photoFile(noteId, assetId)
        assertArrayEquals(bytes, originalFile.readBytes())
        saved()

        compose.onNodeWithTag("note-insert-menu").performClick()
        compose.onNodeWithText("拍照").assertIsDisplayed()
        compose.onNodeWithText("从相册选择").assertIsDisplayed()
        compose.onNodeWithTag("note-title").performClick()
        shot("photo-entries")

        openPhotoMenu(photoId)
        compose.onNodeWithTag("photo-edit-$photoId").performClick()
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("photo-editor").fetchSemanticsNodes().size == 1 }
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("photo-editor-image").fetchSemanticsNodes().size == 1 }
        compose.waitForIdle()
        val bounds = compose.onNodeWithTag("photo-editor-canvas").fetchSemanticsNode().boundsInRoot
        val imageScale = minOf(bounds.width / 100f, bounds.height / 80f)
        val imageWidth = 100f * imageScale
        val imageHeight = 80f * imageScale
        val imageLeft = (bounds.width - imageWidth) / 2f
        val imageTop = (bounds.height - imageHeight) / 2f
        val density = context.resources.displayMetrics.density
        compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
            down(Offset(imageLeft + imageWidth - 4f, imageTop + imageHeight - 4f))
            moveBy(Offset(-10f * density, 0f), 30)
            moveBy(Offset(-imageWidth * 0.3f, -imageHeight * 0.3f), 120)
            up()
        }
        compose.waitForIdle()
        compose.onNodeWithTag("photo-edit-draw").performClick()
        compose.onNodeWithTag("photo-editor-canvas").performTouchInput {
            down(center)
            moveBy(Offset(70f, 50f), 120)
            up()
        }
        compose.onNodeWithTag("photo-edit-save").performClick()
        compose.waitUntil(15_000) {
            !model.busy.value && note().blocks.firstOrNull { it.string("id") == photoId }
                ?.let { PhotoEdit.parse(it) } != null
        }
        shot("photo-edited")
        val edited = note().blocks.single { it.string("id") == photoId }
        val edit = requireNotNull(PhotoEdit.parse(edited))
        assertNotEquals(PhotoCrop.Full, edit.crop)
        assertTrue(edit.strokes.isNotEmpty())
        assertArrayEquals(bytes, originalFile.readBytes())
        saved()

        val copied = if (copy) {
            openPhotoMenu(photoId)
            compose.onNodeWithTag("photo-copy-$photoId").performClick()
            selectBody(markdown.string("id"), "", 0)
            compose.onNodeWithTag("note-insert-menu").performClick()
            compose.onNodeWithTag("note-insert-photo-paste").performClick()
            compose.waitUntil(15_000) { note().blocks.count { it.string("kind") == "photo" } == 2 }
            val photos = note().blocks.filter { it.string("kind") == "photo" }
            val copiedPhoto = photos.single { it.string("id") != photoId }
            assertEquals(assetId, copiedPhoto.string("assetId"))
            assertEquals(originalSha, copiedPhoto.string("sha256"))
            assertEquals(edit, PhotoEdit.parse(copiedPhoto))
            assertArrayEquals(bytes, originalFile.readBytes())
            saved()
            shot("photo-copied")
            copiedPhoto
        } else null

        val derivedFile = model.notes.photoDisplayFile(noteId, edited)
        assertTrue("Derived file must be a local projection: ${derivedFile.path}",
            derivedFile.path.contains("/.derived/"))
        val derivedBytes = derivedFile.readBytes()
        assertFalse(derivedBytes.contentEquals(bytes))
        val copiedDerivedBytes = copied?.let {
            val file = model.notes.photoDisplayFile(noteId, it)
            assertTrue("Copied derived file must be a local projection: ${file.path}",
                file.path.contains("/.derived/"))
            file.readBytes().also { value -> assertFalse(value.contentEquals(bytes)) }
        }

        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(30_000) { model.completion.value != null && !model.busy.value }
        val versionId = model.completion.value!!.versionId
        compose.onNodeWithTag("note-continue-editing").performClick()
        compose.waitForIdle()

        beforeSubmit()
        submitThroughProductionPage(versionId)
        compose.waitUntil(if (awaited == NoteUploadPhase.Uploaded) 180_000 else 60_000) {
            jobs.jobs().any { it.versionId == versionId && it.phase == awaited }
        }
        qaEvent(
            "noteId" to noteId,
            "versionId" to versionId,
            "assetId" to assetId,
            "photoId" to photoId,
            "copiedPhotoId" to copied?.string("id"),
            "originalSha256" to originalSha,
            "originalBytes" to bytes.size,
            "derivedSha256" to sha256(derivedBytes),
            "copiedDerivedSha256" to copiedDerivedBytes?.let(::sha256),
            "edit" to edit.toString(),
        )
        return PhotoFixture(
            noteId = noteId,
            versionId = versionId,
            originalBytes = bytes,
            originalSha = originalSha,
            assetId = assetId,
            photoId = photoId,
            copiedPhotoId = copied?.string("id"),
            edit = edit,
            derivedSha = sha256(derivedBytes),
            derivedBytes = derivedBytes,
            copiedDerivedSha = copiedDerivedBytes?.let(::sha256),
            copiedDerivedBytes = copiedDerivedBytes,
        )
    }

    private fun submitThroughProductionPage(versionId: String) {
        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-material-versions").performClick()
        compose.onNodeWithTag("material-upload-$versionId").performScrollTo().performClick()
        compose.onNodeWithTag("note-upload-consent-check").performScrollTo().performClick()
        compose.waitUntil(10_000) {
            compose.onAllNodes(hasTestTag("note-upload-submit") and isEnabled()).fetchSemanticsNodes().isNotEmpty()
        }
        shot("upload-consent")
        compose.onNodeWithTag("note-upload-submit").performScrollTo().performClick()
    }

    private fun openPhotoMenu(id: String) {
        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("note-photo-$id"))
        compose.waitUntil(5_000) { compose.onAllNodesWithTag("note-photo-$id").fetchSemanticsNodes().isNotEmpty() }
        val photo = compose.onNodeWithTag("note-photo-$id").performScrollTo()
        photo.assert(SemanticsMatcher.keyIsDefined(SemanticsActions.OnLongClick))
        photo.performSemanticsAction(SemanticsActions.OnLongClick)
        compose.waitUntil(10_000) { compose.onAllNodesWithTag("photo-view-$id").fetchSemanticsNodes().isNotEmpty() }
    }

    private fun download(versionId: String, index: Int): ByteArray = runBlocking {
        val response = reader().downloadNoteMaterialFile(versionId, index)
        check(response.isSuccessful) { "Cloud material download failed (${response.code()})" }
        checkNotNull(response.body()).bytes()
    }

    private fun reader(): ApiService {
        val tokens = TokenManager(context)
        val settings = ServerSettingsStore(context, tokens)
        val identity = tokens.snapshot()
        val binding = BoundUploadSession(checkNotNull(identity.serverIdentity), checkNotNull(identity.ownerId))
        val client = OkHttpClient.Builder().addInterceptor(
            AuthInterceptor(
                tokens,
                AuthRefreshCoordinator(tokens, AuthRefreshOperation { _, _ -> AuthRefreshResult.Rejected }),
                settings,
            )
        ).build()
        return ApiClientProvider(client, Json { ignoreUnknownKeys = true }, settings).noteUploadApiService(binding)
    }

    private fun libraryModel(): NotesViewModel {
        val activity = compose.activity
        return ViewModelProvider(activity, activity.defaultViewModelProviderFactory)[NotesViewModel::class.java]
    }

    private fun nativeNoteReads(kind: String, noteId: String? = null): Int =
        qa("summary").getValue("nativeNoteReads").jsonArray.map { it.jsonObject }
            .count { read ->
                read.string("kind") == kind && (noteId == null ||
                    read.string("path").endsWith("/$noteId/current"))
            }

    private fun qa(path: String): JsonObject {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        OkHttpClient().newCall(Request.Builder().url("$origin/__qa/$path").build()).execute().use { response ->
            check(response.isSuccessful) { "QA endpoint failed (${response.code}): ${response.body?.string()}" }
            return Json.parseToJsonElement(checkNotNull(response.body).string()).jsonObject
        }
    }

    private fun qaEvent(vararg fields: Pair<String, Any?>) {
        val origin = PimServerEndpoints.from(base).trustedOrigin
        val body = buildJsonObject {
            fields.forEach { (key, value) -> when (value) {
                null -> put(key, JsonNull)
                is Boolean -> put(key, value)
                is Number -> put(key, value)
                else -> put(key, value.toString())
            } }
        }.toString().toRequestBody("application/json".toMediaType())
        OkHttpClient().newCall(
            Request.Builder().url("$origin/__qa/event").post(body).build()
        ).execute().use { response ->
            check(response.isSuccessful) { "QA event failed (${response.code})" }
        }
    }

    private fun syntheticPhoto(): ByteArray {
        val bitmap = Bitmap.createBitmap(100, 80, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bitmap)
        canvas.drawColor(Color.BLUE)
        canvas.drawRect(0f, 0f, 50f, 80f, Paint().apply { color = Color.RED })
        return ByteArrayOutputStream().also { output ->
            bitmap.compress(Bitmap.CompressFormat.PNG, 100, output)
            bitmap.recycle()
        }.toByteArray()
    }

    private fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }

    private fun JsonObject.stringOrNull(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it.isString }?.content

    private fun unzip(bytes: ByteArray): Map<String, ByteArray> {
        val files = linkedMapOf<String, ByteArray>()
        ZipInputStream(bytes.inputStream()).use { zip ->
            while (true) {
                val entry = zip.nextEntry ?: break
                files[entry.name] = zip.readBytes()
            }
        }
        return files
    }

    private fun shot(name: String) {
        compose.waitForIdle()
        val folder = File(context.filesDir, "native-note-photo-forensics").apply { mkdirs() }
        val bitmap = instrumentation.uiAutomation.takeScreenshot() ?: return
        File(folder, "phone-$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
        bitmap.recycle()
    }

    private fun selectBody(markdownId: String, expected: String, offset: Int) {
        val mode = "markdown-mode-$markdownId"
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag(mode).fetchSemanticsNodes().isNotEmpty()
        }
        if (compose.onAllNodes(hasTestTag(mode) and hasText("Markdown 源码"))
                .fetchSemanticsNodes().isNotEmpty()) {
            compose.onNodeWithTag(mode).performScrollTo().performClick()
            compose.waitUntil(10_000) {
                compose.onAllNodes(hasTestTag(mode) and hasText("富文本"))
                    .fetchSemanticsNodes().isNotEmpty()
            }
        }
        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("markdown-$markdownId"))
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("markdown-$markdownId").fetchSemanticsNodes().isNotEmpty()
        }
        compose.runOnUiThread {
            val decor = checkNotNull(editor).window.decorView
            val editorView = descendants(decor)
                .filterIsInstance<MarkdownEditText>()
                .first { it.text.toString() == expected }
            editorView.clearFocus()
            editorView.requestFocus()
            editorView.setSelection(offset.coerceIn(0, editorView.length()))
        }
        compose.waitForIdle()
    }

    private fun descendants(view: android.view.View): List<android.view.View> =
        listOf(view) + if (view is android.view.ViewGroup) {
            (0 until view.childCount).flatMap { descendants(view.getChildAt(it)) }
        } else emptyList()
}
