package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.core.auth.*
import com.pim.core.network.*
import com.pim.core.settings.*
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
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

    @Test fun editedCopiedPhotoUploadsOneOriginalAndReadsBackTwoBlocks() {
        val fixture = uploadEditedCopiedPhoto()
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
        assertEquals(2, remotePhotos.size)
        assertEquals(2, remotePhotos.map { it.string("id") }.distinct().size)
        assertEquals(setOf(fixture.originalBlockId, fixture.copiedBlockId), remotePhotos.map { it.string("id") }.toSet())
        assertEquals(1, remotePhotos.map { it.string("assetId") }.distinct().size)
        assertEquals(fixture.assetId, remotePhotos.first().string("assetId"))
        assertTrue(remotePhotos.all { it["edit"] is JsonObject })
        assertEquals(PhotoEdit.parse(remotePhotos[0]), PhotoEdit.parse(remotePhotos[1]))
        assertTrue(remotePhotos.all { it.string("sha256") == fixture.originalSha })

        val manifest = Json.parseToJsonElement(current.manifestJson).jsonObject
        val manifestFiles = manifest.getValue("files").jsonArray.map { it.jsonObject }
        val photoFiles = manifestFiles.filter { it.string("kind") == "Photo" }
        assertEquals("Material list must count the shared original once", 1, photoFiles.size)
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
        assertEquals(2, directPhotos.size)
        assertEquals(setOf(fixture.originalBlockId, fixture.copiedBlockId), directPhotos.map { it.string("id") }.toSet())
        assertTrue(directPhotos.all { it.string("assetId") == fixture.assetId && PhotoEdit.parse(it) == fixture.edit })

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
        assertEquals(2, exportedPhotos.size)
        assertEquals(setOf(fixture.originalBlockId, fixture.copiedBlockId), exportedPhotos.map { it.string("id") }.toSet())
        assertTrue(exportedPhotos.all { it.string("assetId") == fixture.assetId && PhotoEdit.parse(it) == fixture.edit })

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
        assertEquals(2, pinnedPhotos.size)
        assertEquals(fixture.originalSha, pinnedPhotos.first().string("sha256"))
        assertTrue(pinnedPhotos.all { it["edit"] is JsonObject })
        shot("material-export")

        val ai = qa("derived-input?owner=notes-qa-alice&versionId=${fixture.versionId}")
        val aiPhotos = ai.getValue("photoBlocks").jsonArray.map { it.jsonObject }
        assertEquals(2, aiPhotos.size)
        assertEquals(2, aiPhotos.map { it.string("id") }.distinct().size)
        assertTrue(aiPhotos.all { it.getValue("hasEdit").jsonPrimitive.boolean })
        assertEquals(aiPhotos[0].string("editJson"), aiPhotos[1].string("editJson"))
        assertEquals(1, ai.getValue("manifestPhotos").jsonArray.size)
        val snapshotImages = ai.getValue("snapshot").jsonObject.getValue("images").jsonArray.map { it.jsonObject }
        assertEquals("Two body blocks must not duplicate the immutable material file", 1, snapshotImages.size)
        val snapshotImage = snapshotImages.single()
        assertEquals("assets/${fixture.assetId}.png", snapshotImage.string("path"))
        assertEquals(fixture.originalSha, snapshotImage.string("sha256"))
        assertEquals("Photo", snapshotImage.string("kind"))
        val imageChecks = ai.getValue("imageChecks").jsonArray.map { it.jsonObject }
        val check = imageChecks.single()
        assertNull(check.stringOrNull("readError"))
        assertEquals(fixture.originalSha, check.string("actualSha256"))
        assertNotEquals(fixture.derivedOriginalSha, check.string("actualSha256"))
        assertNotEquals(fixture.derivedCopiedSha, check.string("actualSha256"))
        val imageSteps = ai.getValue("plan").jsonObject.getValue("steps").jsonArray
            .map { it.jsonObject }.filter { it.string("kind") == "ImageEvidence" }
        assertEquals(1, imageSteps.size)
        val plannedImages = imageSteps.single().getValue("images").jsonArray.map { it.jsonObject }
        assertEquals(1, plannedImages.size)
        assertEquals("assets/${fixture.assetId}.png", plannedImages.single().string("path"))
        assertEquals(fixture.originalSha, plannedImages.single().string("sha256"))
        assertEquals(
            "The fixed API maps both body blocks onto one source path and one block identity",
            snapshotImages.single().stringOrNull("blockId"),
            check.stringOrNull("blockId"),
        )
        assertTrue(checkNotNull(snapshotImages.single().stringOrNull("blockId")) in
            setOf(fixture.originalBlockId, fixture.copiedBlockId))
        assertEquals(0, ai.getValue("snapshot").jsonObject.getValue("issues").jsonArray.size)
        shot("ai-input")
    }

    @Test fun cloudRestoreRebuildsDerivedFromOriginalRecipe() {
        val fixture = uploadEditedCopiedPhoto()
        val current = runBlocking { checkNotNull(reader().getCurrentNativeNoteVersion(fixture.noteId).data) }
        val serverNoteEntry = current.upload.files.single { it.path == "note.json" }
        val serverNoteBytes = download(current.upload.versionId, serverNoteEntry.index)
        val serverPhoto = current.upload.files.single { it.kind == "Photo" }
        val serverPhotoBytes = download(current.upload.versionId, serverPhoto.index)
        assertArrayEquals(fixture.originalBytes, serverPhotoBytes)

        returnToLibrary()
        val folder = File(context.noBackupFilesDir, "notes/${fixture.noteId}")
        val moved = File(context.noBackupFilesDir, "notes/${fixture.noteId}-pre-restore-${System.currentTimeMillis()}")
        assertTrue("Local note folder must exist before simulating an empty cache", folder.isDirectory)
        assertTrue(folder.renameTo(moved))
        assertFalse(folder.exists())

        compose.onNodeWithTag("notes-library").performScrollToNode(hasText("刷新"))
        compose.onNodeWithText("刷新").performClick()
        compose.waitUntil(90_000) {
            runCatching {
                compose.onNodeWithTag("notes-library")
                    .performScrollToNode(hasTestTag("cloud-note-open-${fixture.noteId}"))
                compose.onAllNodes(hasTestTag("cloud-note-open-${fixture.noteId}") and isEnabled())
                    .fetchSemanticsNodes().isNotEmpty()
            }.getOrDefault(false)
        }
        compose.onNodeWithTag("cloud-note-open-${fixture.noteId}").performScrollTo().performClick()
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
        compose.waitForIdle()
        assertTrue(folder.exists())
        assertTrue(folder.isDirectory)

        val restored = note()
        val restoredPhotos = restored.blocks.filter { it.string("kind") == "photo" }
        assertEquals(2, restoredPhotos.size)
        assertEquals(setOf(fixture.originalBlockId, fixture.copiedBlockId), restoredPhotos.map { it.string("id") }.toSet())
        assertEquals(1, restoredPhotos.map { it.string("assetId") }.distinct().size)
        assertEquals(fixture.assetId, restoredPhotos.first().string("assetId"))
        assertEquals(fixture.originalSha, restoredPhotos.first().string("sha256"))
        assertTrue(restoredPhotos.all { PhotoEdit.parse(it) == fixture.edit })
        val restoredOriginal = model.notes.photoFile(fixture.noteId, fixture.assetId)
        assertArrayEquals(fixture.originalBytes, restoredOriginal.readBytes())
        assertEquals(fixture.originalSha, sha256(restoredOriginal.readBytes()))

        val localNoteBytes = File(folder, "note.json").readBytes()
        assertEquals(
            NoteDocument.decode(serverNoteBytes.toString(Charsets.UTF_8)).source,
            NoteDocument.decode(localNoteBytes.toString(Charsets.UTF_8)).source,
        )
        val assetFiles = File(folder, "assets").listFiles().orEmpty().filter { it.isFile }
        assertEquals(1, assetFiles.size)
        assertEquals("${fixture.assetId}.png", assetFiles.single().name)
        assertFalse(File(folder, "assets").listFiles().orEmpty().any { it.name.contains(".derived") })
        assertArrayEquals(serverPhotoBytes, assetFiles.single().readBytes())

        val restoredDerived = restoredPhotos.associate { block ->
            val file = model.notes.photoDisplayFile(fixture.noteId, block)
            assertTrue("Derived file must be a local projection: ${file.path}", file.path.contains("/.derived/"))
            block.string("id") to file.readBytes()
        }
        assertArrayEquals(fixture.derivedOriginalBytes, restoredDerived.getValue(fixture.originalBlockId))
        assertArrayEquals(fixture.derivedCopiedBytes, restoredDerived.getValue(fixture.copiedBlockId))
        assertFalse(restoredDerived.getValue(fixture.originalBlockId).contentEquals(fixture.originalBytes))
        assertFalse(restoredDerived.getValue(fixture.copiedBlockId).contentEquals(fixture.originalBytes))

        val manifest = Json.parseToJsonElement(current.manifestJson).jsonObject
        val manifestPhotos = manifest.getValue("files").jsonArray.map { it.jsonObject }
            .filter { it.string("kind") == "Photo" }
        assertEquals(1, manifestPhotos.size)
        assertEquals("assets/${fixture.assetId}.png", manifestPhotos.single().string("path"))
        shot("restored-note")
    }

    private data class PhotoFixture(
        val noteId: String,
        val versionId: String,
        val originalBytes: ByteArray,
        val originalSha: String,
        val assetId: String,
        val originalBlockId: String,
        val copiedBlockId: String,
        val edit: PhotoEdit,
        val derivedOriginalSha: String,
        val derivedCopiedSha: String,
        val derivedOriginalBytes: ByteArray,
        val derivedCopiedBytes: ByteArray,
    )

    private fun uploadEditedCopiedPhoto(): PhotoFixture {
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

        openPhotoMenu(photoId)
        compose.onNodeWithTag("photo-copy-$photoId").performClick()
        selectBody(markdown.string("id"), "", 0)
        compose.onNodeWithTag("note-insert-menu").performClick()
        compose.onNodeWithTag("note-insert-photo-paste").performClick()
        compose.waitUntil(15_000) { note().blocks.count { it.string("kind") == "photo" } == 2 }
        val photos = note().blocks.filter { it.string("kind") == "photo" }
        val copied = photos.single { it.string("id") != photoId }
        assertEquals(assetId, copied.string("assetId"))
        assertEquals(originalSha, copied.string("sha256"))
        assertEquals(edit, PhotoEdit.parse(copied))
        assertArrayEquals(bytes, originalFile.readBytes())
        saved()
        shot("photo-copied")

        val derivedOriginalFile = model.notes.photoDisplayFile(noteId, edited)
        val derivedCopiedFile = model.notes.photoDisplayFile(noteId, copied)
        assertTrue(derivedOriginalFile.path.contains("/.derived/"))
        assertTrue(derivedCopiedFile.path.contains("/.derived/"))
        val derivedOriginalBytes = derivedOriginalFile.readBytes()
        val derivedCopiedBytes = derivedCopiedFile.readBytes()
        assertFalse(derivedOriginalBytes.contentEquals(bytes))
        assertFalse(derivedCopiedBytes.contentEquals(bytes))

        compose.onNodeWithTag("note-finish").performClick()
        compose.waitUntil(15_000) { compose.onAllNodesWithTag("note-confirm-finish").fetchSemanticsNodes().size == 1 }
        compose.onNodeWithTag("note-confirm-finish").performClick()
        compose.waitUntil(30_000) { model.completion.value != null && !model.busy.value }
        val versionId = model.completion.value!!.versionId
        compose.onNodeWithTag("note-continue-editing").performClick()
        compose.waitForIdle()

        submitThroughProductionPage(versionId)
        compose.waitUntil(180_000) {
            jobs.jobs().any { it.versionId == versionId && it.phase == NoteUploadPhase.Uploaded }
        }
        qaEvent(
            "noteId" to noteId,
            "versionId" to versionId,
            "assetId" to assetId,
            "originalBlockId" to photoId,
            "copiedBlockId" to copied.string("id"),
            "originalSha256" to originalSha,
            "originalBytes" to bytes.size,
            "derivedOriginalSha256" to sha256(derivedOriginalBytes),
            "derivedCopiedSha256" to sha256(derivedCopiedBytes),
            "edit" to edit.toString(),
        )
        return PhotoFixture(
            noteId = noteId,
            versionId = versionId,
            originalBytes = bytes,
            originalSha = originalSha,
            assetId = assetId,
            originalBlockId = photoId,
            copiedBlockId = copied.string("id"),
            edit = edit,
            derivedOriginalSha = sha256(derivedOriginalBytes),
            derivedCopiedSha = sha256(derivedCopiedBytes),
            derivedOriginalBytes = derivedOriginalBytes,
            derivedCopiedBytes = derivedCopiedBytes,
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
