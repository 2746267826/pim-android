package com.pim.app.notes

import android.app.Application
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.printToString
import androidx.test.core.app.ApplicationProvider
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.nio.file.Files
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.ExternalResource
import org.junit.rules.RuleChain

class NoteStorageFailureRetryUiTest {
    private val compose = createAndroidComposeRule<NativeNotesActivity>()
    private val app get() = ApplicationProvider.getApplicationContext<Application>()
    private val notesRoot get() = File(app.noBackupFilesDir, "notes")
    private val uploadsRoot get() = File(app.noBackupFilesDir, "note-uploads")
    private val materialsRoot get() = File(app.noBackupFilesDir, "note-material-versions")
    private val restoreModes = mutableMapOf<File, Set<PosixFilePermission>>()
    private val createdNotes = mutableListOf<String>()
    private val createdMaterials = mutableListOf<String>()
    private val createdJobs = mutableListOf<String>()
    private lateinit var libraryNote: NoteDocument
    private var libraryBody: String = ""

    /**
     * Seeds the original library through the production singleton before the page opens, so the
     * failure case starts from an already displayed note instead of an empty-to-filled transition.
     */
    @get:Rule
    val rules: RuleChain = RuleChain.outerRule(object : ExternalResource() {
        override fun before() {
            val repository = EntryPointAccessors.fromApplication(app, NotesQaEntryPoint::class.java).notes()
            val body = "不可枚举根目录恢复后仍可打开的正文-${System.nanoTime()}"
            val note = NoteDocument.create()
                .withTitle("恢复前的原笔记")
                .withBlocks(listOf(markdownBlock(body)))
            NoteFileStore(notesRoot).save(note)
            runBlocking { repository.reload() }
            libraryNote = note
            libraryBody = body
            createdNotes += note.id
        }

        override fun after() {
            restoreModes.forEach { (root, permissions) -> restorePermissions(root, permissions) }
            runCatching {
                runBlocking {
                    EntryPointAccessors.fromApplication(app, NotesQaEntryPoint::class.java).notes().reload()
                }
            }
        }
    }).around(compose)

    @After fun restorePermissionsAndRemoveOwnedFixtures() {
        restoreModes.forEach { (root, permissions) -> restorePermissions(root, permissions) }
        createdJobs.forEach { id ->
            File(uploadsRoot, "$id.json").delete()
            File(uploadsRoot, "$id.json.bak").delete()
        }
        createdMaterials.forEach { id -> File(materialsRoot, id).deleteRecursively() }
        createdNotes.forEach { id ->
            File(notesRoot, id).deleteRecursively()
            File(notesRoot, ".edit-history/$id.json").delete()
            File(notesRoot, ".edit-history/$id.json.bak").delete()
        }
        runCatching { runBlocking { compose.activity.model.uploads.reload() } }
        runCatching { runBlocking { compose.activity.model.notes.reload() } }
    }

    @Test fun libraryReadFailureKeepsOriginalNoteAndRetriesFromTheSamePage() {
        requirePosixPermissions(notesRoot)
        compose.waitUntil(15_000) { compose.activity.model.notes.state.value.loaded }
        val activity = compose.activity
        val note = libraryNote
        val body = libraryBody
        compose.waitUntil(15_000) {
            compose.activity.model.notes.state.value.documents.containsKey(note.id)
        }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("note-open-${note.id}").fetchSemanticsNodes().isNotEmpty()
        }

        makeUnlistable(notesRoot)
        assertTrue(runCatching { runBlocking { compose.activity.model.notes.reload() } }.isFailure)
        compose.waitUntil(15_000) { compose.activity.model.notes.state.value.refreshFailure != null }
        assertTrue(compose.activity.model.notes.state.value.loaded)
        assertFalse(compose.activity.model.notes.state.value.loadFailed)
        assertTrue(compose.activity.model.notes.state.value.documents.containsKey(note.id))
        assertEquals(body, compose.activity.model.notes.state.value.documents.getValue(note.id).blocks.single().string("text"))

        compose.onNodeWithTag("notes-refresh-error").assertIsDisplayed()
        compose.onNodeWithText("更新失败", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("notes-refresh-retry").assertIsDisplayed()
        val state = compose.activity.model.notes.state.value
        val emptyNodes = compose.onAllNodesWithTag("notes-empty").fetchSemanticsNodes()
        assertTrue(
            "读取失败时不得显示空库（loaded=${state.loaded} loadFailed=${state.loadFailed} " +
                "entries=${state.entries.map { it.id }} documents=${state.documents.keys} " +
                "refreshFailure=${state.refreshFailure}）\n" +
                compose.onRoot(useUnmergedTree = true).printToString(maxDepth = 12),
            emptyNodes.isEmpty(),
        )
        compose.onNodeWithTag("notes-create").assertIsEnabled()

        restorePermissions(notesRoot, requireNotNull(restoreModes[notesRoot]))
        compose.onNodeWithTag("notes-refresh-retry").performClick()
        compose.waitUntil(15_000) {
            compose.activity.model.notes.state.value.loaded &&
                compose.activity.model.notes.state.value.refreshFailure == null &&
                compose.activity.model.notes.state.value.documents.containsKey(note.id)
        }
        assertSame(activity, compose.activity)
        compose.onNodeWithTag("notes-create").assertIsEnabled()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-${note.id}"))
        compose.onNodeWithTag("note-open-${note.id}")
            .assertIsDisplayed()
            .assertTextContains(note.title, substring = true)
            .performClick()
        compose.waitUntil(5_000) { compose.activity.model.selectedId.value == note.id }
        assertEquals(note, compose.activity.model.notes.state.value.documents.getValue(note.id))
        assertEquals(body, compose.activity.model.notes.state.value.documents.getValue(note.id).blocks.single().string("text"))
    }

    @Test fun firstReadFailureKeepsTheLibraryClosedAndRecoversTheOriginalNoteOnTheSamePage() {
        requirePosixPermissions(notesRoot)
        compose.waitUntil(15_000) { compose.activity.model.notes.state.value.loaded }
        val title = "首次读取失败前的原笔记"
        val body = "首次读取失败恢复后的正文-${System.nanoTime()}"
        val note = NoteDocument.create()
            .withTitle(title)
            .withBlocks(listOf(markdownBlock(body)))
        createdNotes += note.id
        NoteFileStore(notesRoot).save(note)
        runBlocking { compose.activity.model.notes.reload() }
        compose.waitUntil(15_000) {
            compose.activity.model.notes.state.value.documents.containsKey(note.id)
        }

        compose.activity.model.notes.resetInMemoryStateForTest()
        makeUnlistable(notesRoot)
        runBlocking { compose.activity.model.notes.initialize() }
        compose.waitUntil(15_000) {
            val state = compose.activity.model.notes.state.value
            !state.loaded && state.loadFailed
        }
        compose.waitUntil(15_000) {
            compose.onAllNodesWithTag("notes-load-error").fetchSemanticsNodes().isNotEmpty()
        }

        compose.onNodeWithTag("notes-load-error").assertIsDisplayed()
        compose.onNodeWithText("本机记录读取失败", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("notes-load-retry").assertIsDisplayed()
        compose.onNodeWithTag("notes-empty").assertDoesNotExist()
        compose.onNodeWithTag("notes-create").assertIsNotEnabled()

        restorePermissions(notesRoot, requireNotNull(restoreModes[notesRoot]))
        compose.onNodeWithTag("notes-load-retry").performClick()
        compose.waitUntil(15_000) {
            val state = compose.activity.model.notes.state.value
            state.loaded && !state.loadFailed && state.documents.containsKey(note.id)
        }
        compose.onNodeWithTag("notes-create").assertIsEnabled()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-${note.id}"))
        compose.onNodeWithTag("note-open-${note.id}")
            .assertIsEnabled()
            .assertTextContains(title, substring = true)
            .performClick()
        compose.waitUntil(5_000) { compose.activity.model.selectedId.value == note.id }
        assertEquals(
            body,
            compose.activity.model.notes.state.value.documents.getValue(note.id).blocks.single().string("text"),
        )
    }

    @Test fun uploadHistoryReadFailureKeepsJobAndReloadsSameFixedMaterialFromTheDialog() {
        requirePosixPermissions(notesRoot)
        compose.waitUntil(15_000) { compose.activity.model.notes.state.value.loaded }
        val activity = compose.activity
        val note = NoteDocument.create()
            .withTitle("上传回执恢复")
            .withBlocks(listOf(markdownBlock("固定材料正文")))
        createdNotes += note.id
        NoteFileStore(notesRoot).save(note)

        val materials = NoteMaterialStore.at(app.noBackupFilesDir)
        val input = materials.create(note, emptyList())
        createdMaterials += input.id
        materials.prepare(input.id)
        val snapshot = materials.uploadSnapshot(input.id)

        val jobs = NoteUploadStore.at(app.noBackupFilesDir)
        val created = jobs.create(snapshot, "https://synthetic.invalid", "11111111-1111-4111-8111-111111111111", "测试账号")
        createdJobs += created.id
        val job = jobs.update(created.id) {
            it.copy(phase = NoteUploadPhase.Uploaded, uploadedBytes = it.totalBytes)
        }
        val fixedMaterial = requireNotNull(job.localVersion)
        runBlocking { compose.activity.model.uploads.reload() }
        compose.waitUntil(15_000) { compose.activity.model.uploads.state.value.jobs.any { it.id == job.id } }

        requirePosixPermissions(uploadsRoot)
        makeUnlistable(uploadsRoot)
        runBlocking { compose.activity.model.uploads.reload() }
        compose.waitUntil(15_000) { compose.activity.model.uploads.state.value.loadFailed }
        assertTrue(compose.activity.model.uploads.state.value.jobs.any { it.id == job.id })
        assertEquals(job.versionId, jobs.read(job.id).versionId)
        assertEquals(job.inputSha256, jobs.read(job.id).inputSha256)
        assertEquals(job.manifestSha256, jobs.read(job.id).manifestSha256)
        assertEquals(job.totalBytes, jobs.read(job.id).totalBytes)
        assertEquals(fixedMaterial, jobs.read(job.id).localVersion)
        assertEquals(snapshot, materials.uploadSnapshot(input.id))

        compose.onNodeWithTag("notes-top-more").performClick()
        compose.onNodeWithTag("notes-upload-history-open").performClick()
        compose.onNodeWithTag("note-upload-history").assertIsDisplayed()
        compose.onNodeWithText("部分上传任务无法读取，原文件保留；其余任务继续处理。").assertIsDisplayed()
        compose.onNodeWithTag("note-upload-${job.id}").assertIsDisplayed()
        compose.onNode(
            hasText("r${job.revision}", substring = true) and
                hasAnyAncestor(hasTestTag("note-upload-${job.id}")),
            useUnmergedTree = true,
        ).assertExists()

        restorePermissions(uploadsRoot, requireNotNull(restoreModes[uploadsRoot]))
        compose.onNodeWithTag("note-upload-reload").performClick()
        compose.waitUntil(15_000) { !compose.activity.model.uploads.state.value.loadFailed }
        assertSame(activity, compose.activity)
        compose.onNodeWithTag("note-upload-${job.id}").assertIsDisplayed()
        compose.onNode(
            hasText("r${job.revision}", substring = true) and
                hasAnyAncestor(hasTestTag("note-upload-${job.id}")),
            useUnmergedTree = true,
        ).assertExists()
        val restored = compose.activity.model.uploads.state.value.jobs.single { it.id == job.id }
        assertEquals(job.versionId, restored.versionId)
        assertEquals(job.inputSha256, restored.inputSha256)
        assertEquals(job.manifestSha256, restored.manifestSha256)
        assertEquals(job.totalBytes, restored.totalBytes)
        assertEquals(fixedMaterial, restored.localVersion)
        assertEquals(NoteUploadPhase.Uploaded, restored.phase)
        assertEquals(snapshot, materials.uploadSnapshot(input.id))
    }

    private fun requirePosixPermissions(root: File) {
        val probe = if (root.exists()) root else root.parentFile
        val permissions = runCatching { Files.getPosixFilePermissions(probe.toPath()) }.getOrNull()
        assumeTrue("POSIX directory permissions are required for this test", permissions != null)
        if (root.exists()) restoreModes.getOrPut(root) { checkNotNull(permissions) }
    }

    private fun makeUnlistable(root: File) {
        restoreModes.getOrPut(root) { Files.getPosixFilePermissions(root.toPath()) }
        Files.setPosixFilePermissions(root.toPath(), PosixFilePermissions.fromString("--x------"))
    }

    private fun restorePermissions(root: File, permissions: Set<PosixFilePermission>) {
        if (root.exists()) Files.setPosixFilePermissions(root.toPath(), permissions)
    }
}
