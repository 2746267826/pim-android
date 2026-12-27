package com.pim.app.notes

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import android.provider.DocumentsContract
import android.util.Log
import android.os.ParcelFileDescriptor
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performScrollToNode
import androidx.test.espresso.intent.Intents
import androidx.test.espresso.intent.matcher.IntentMatchers.hasAction
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.rules.RuleChain

/**
 * L11 single-PNG acceptance. The test clicks the formal note-editor hand-written material
 * action and lets the real CreateDocument(image/png) launcher deliver a provider URI. It never
 * calls InkRendering or NoteFileStore directly; the file is the app's output.
 */
class L11InkPngExportAcceptanceTest {
    private val compose = createAndroidComposeRule<NativeNotesActivity>()
    @get:Rule val rules: RuleChain = RuleChain.outerRule(NoteWorkspacePreferenceResetRule()).around(compose)

    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext
    private val model get() = compose.activity.model
    private fun note() = model.notes.state.value.documents.getValue(model.selectedId.value!!)
    private fun saved() = compose.waitUntil(15_000) {
        model.notes.state.value.savedRevisions[note().id] == note().revision
    }

    @Before
    fun initIntents() {
        Intents.init()
    }

    @After
    fun releaseIntents() {
        Intents.release()
    }

    /** Creates and saves one note holding a two-stroke ink block; returns the ink block id. */
    private fun createSavedInkNote(): String {
        compose.waitUntil(15_000) {
            model.notes.state.value.loaded && model.materials.state.value.loaded
        }
        compose.onNodeWithTag("notes-create").performClick()
        compose.waitUntil(5_000) { model.selectedId.value != null }
        val noteId = model.selectedId.value!!
        val ink = InkData(
            width = 320f,
            height = 240f,
            strokes = listOf(
                InkStroke(
                    points = listOf(InkPoint(40f, 60f), InkPoint(280f, 60f)),
                    width = INK_WIDTH_COARSE,
                    color = INK_COLOR_RED,
                    id = newNoteId(),
                ),
                InkStroke(
                    points = listOf(InkPoint(40f, 180f), InkPoint(280f, 180f)),
                    width = INK_WIDTH_COARSE,
                    color = INK_COLOR_BLUE,
                    id = newNoteId(),
                ),
            ),
        )
        val inkBlock = withInk(inkBlock(320f), ink)
        val blockId = inkBlock.string("id")
        compose.runOnUiThread {
            model.notes.update(noteId) {
                it.withTitle("L11 单张手写 PNG").withBlocks(
                    listOf(markdownBlock("从正式编辑页导出手写 PNG"), inkBlock),
                )
            }
        }
        saved()
        return blockId
    }

    @Test
    fun formalInkActionExportsExactlyOnePngWithWhitePaperAndTwoStrokeColors() {
        val blockId = createSavedInkNote()

        val exportDir = File(context.filesDir, "l11-export-test").apply {
            deleteRecursively()
            check(mkdirs())
        }
        val target = File(exportDir, "PIM-ink-$blockId.png")
        val output = Uri.parse("content://${context.packageName}.l11-export/${target.name}")
        Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(
                Activity.RESULT_OK,
                Intent().apply {
                    data = output
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                },
            ),
        )

        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("ink-card-$blockId"))
        compose.onNodeWithTag("ink-export-$blockId").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            target.isFile && target.length() > 0 && !model.busy.value
        }
        val files = checkNotNull(exportDir.listFiles()).filter { it.isFile }
        assertEquals("export action must create exactly one file", 1, files.size)
        assertEquals(target.name, files.single().name)
        val bytes = target.readBytes()
        assertArrayEquals(
            byteArrayOf(
                0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
                0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte(),
            ),
            bytes.copyOfRange(0, 8),
        )
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(320, bitmap.width)
            assertEquals(240, bitmap.height)
            listOf(1 to 1, 318 to 1, 1 to 238, 318 to 238).forEach { (x, y) ->
                assertEquals("paper at $x,$y", Color.WHITE, bitmap.getPixel(x, y))
            }
            assertEquals(Color.parseColor(INK_COLOR_RED), bitmap.getPixel(160, 60))
            assertEquals(Color.parseColor(INK_COLOR_BLUE), bitmap.getPixel(160, 180))
        } finally {
            bitmap.recycle()
        }

        val createIntents = Intents.getIntents().filter { it.action == Intent.ACTION_CREATE_DOCUMENT }
        assertEquals("one formal launcher invocation", 1, createIntents.size)
        assertEquals("image/png", createIntents.single().type)
        assertEquals(target.name, createIntents.single().getStringExtra(Intent.EXTRA_TITLE))

        val evidence = JSONObject()
            .put("producer", "formal NativeNotesActivity ink material action")
            .put("fileName", target.name)
            .put("exportedFileCount", files.size)
            .put("bytes", bytes.size)
            .put("sha256", sha256(bytes))
            .put("pngSignature", "89504E470D0A1A0A")
            .put("width", 320)
            .put("height", 240)
            .put("paperCorners", "1,1=#FFFFFFFF;318,1=#FFFFFFFF;1,238=#FFFFFFFF;318,238=#FFFFFFFF")
            .put("redStroke", "#%08X".format(Color.parseColor(INK_COLOR_RED)))
            .put("blueStroke", "#%08X".format(Color.parseColor(INK_COLOR_BLUE)))
            .put("intentType", createIntents.single().type)
            .put("intentTitle", createIntents.single().getStringExtra(Intent.EXTRA_TITLE))
            .put("message", model.message.value)
        val evidenceFile = File(context.filesDir, "l11-acceptance/ink-export-evidence.json")
        evidenceFile.parentFile?.mkdirs()
        evidenceFile.writeText(evidence.toString(2))
        Log.i("PimL11Evidence", "exported ink evidence=${evidenceFile.absolutePath} $evidence")
    }

    /**
     * Delayed-picker regression: the stubbed picker result is only produced after the notes
     * Activity has been recreated, so delivery lands on the new Activity instance. The export
     * must still write the original saved ink block to the URI the picker created.
     */
    @Test
    fun delayedPickerResultAfterActivityRecreateStillExportsOriginalInkPng() {
        val blockId = createSavedInkNote()

        val exportDir = File(context.filesDir, "l11-export-test").apply {
            deleteRecursively()
            check(mkdirs())
        }
        val target = File(exportDir, "PIM-ink-$blockId.png")
        val output = Uri.parse("content://${context.packageName}.l11-export/${target.name}")
        lateinit var activityAtLaunch: NativeNotesActivity
        // Observed at delivery entry (see NativeNotesActivity callback marker below).
        NativeNotesCallbackMarker.clear()
        Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWithFunction {
            activityAtLaunch = compose.activity
            // Synchronous recreate() inside the stub: the ActivityManager transaction is queued
            // before this function returns, so the stubbed result is delivered afterwards to the
            // recreated instance. Posting an extra hop would let the old instance win the race.
            activityAtLaunch.recreate()
            Instrumentation.ActivityResult(
                Activity.RESULT_OK,
                Intent().apply {
                    data = output
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                },
            )
        }

        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("ink-card-$blockId"))
        compose.onNodeWithTag("ink-export-$blockId").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            target.isFile && target.length() > 0 && !model.busy.value
        }
        val receiving = NativeNotesCallbackMarker.receivingActivityOrNull()
        assertTrue(
            "export must complete on the recreated Activity instance",
            compose.activity !== activityAtLaunch && receiving != null && receiving !== activityAtLaunch,
        )
        val files = checkNotNull(exportDir.listFiles()).filter { it.isFile }
        assertEquals("export action must create exactly one file", 1, files.size)
        assertEquals(target.name, files.single().name)
        val bytes = target.readBytes()
        assertArrayEquals(
            byteArrayOf(
                0x89.toByte(), 0x50.toByte(), 0x4E.toByte(), 0x47.toByte(),
                0x0D.toByte(), 0x0A.toByte(), 0x1A.toByte(), 0x0A.toByte(),
            ),
            bytes.copyOfRange(0, 8),
        )
        val bitmap = checkNotNull(BitmapFactory.decodeByteArray(bytes, 0, bytes.size))
        try {
            assertEquals(320, bitmap.width)
            assertEquals(240, bitmap.height)
            listOf(1 to 1, 318 to 1, 1 to 238, 318 to 238).forEach { (x, y) ->
                assertEquals("paper at $x,$y", Color.WHITE, bitmap.getPixel(x, y))
            }
            assertEquals(Color.parseColor(INK_COLOR_RED), bitmap.getPixel(160, 60))
            assertEquals(Color.parseColor(INK_COLOR_BLUE), bitmap.getPixel(160, 180))
        } finally {
            bitmap.recycle()
        }

        val createIntents = Intents.getIntents().filter { it.action == Intent.ACTION_CREATE_DOCUMENT }
        assertEquals("one formal launcher invocation", 1, createIntents.size)
        assertEquals("image/png", createIntents.single().type)
        assertEquals(target.name, createIntents.single().getStringExtra(Intent.EXTRA_TITLE))

        val evidence = JSONObject()
            .put("producer", "delivery to recreated NativeNotesActivity after delayed picker result")
            .put("recreatedBeforeDelivery", receiving != null && receiving !== activityAtLaunch)
            .put("fileName", target.name)
            .put("exportedFileCount", files.size)
            .put("bytes", bytes.size)
            .put("sha256", sha256(bytes))
            .put("pngSignature", "89504E470D0A1A0A")
            .put("width", 320)
            .put("height", 240)
            .put("paperCorners", "1,1=#FFFFFFFF;318,1=#FFFFFFFF;1,238=#FFFFFFFF;318,238=#FFFFFFFF")
            .put("redStroke", "#%08X".format(Color.parseColor(INK_COLOR_RED)))
            .put("blueStroke", "#%08X".format(Color.parseColor(INK_COLOR_BLUE)))
            .put("intentType", createIntents.single().type)
            .put("intentTitle", createIntents.single().getStringExtra(Intent.EXTRA_TITLE))
            .put("message", model.message.value)
        val evidenceFile = File(context.filesDir, "l11-acceptance/ink-export-recreate-evidence.json")
        evidenceFile.parentFile?.mkdirs()
        evidenceFile.writeText(evidence.toString(2))
        Log.i("PimL11Evidence", "recreated ink evidence=${evidenceFile.absolutePath} $evidence")
    }

    /**
     * Marker lifetime regression (review 6313930205): the production ink-export callback records
     * the receiving Activity through a WeakReference and clears it when that Activity is
     * destroyed. After a real export result has been delivered, destroying the Activity must
     * leave no reachable instance behind the production static entry.
     */
    @Test
    fun destroyedNotesActivityIsNotReachableFromProductionCallbackMarkerAfterExportDelivery() {
        NativeNotesCallbackMarker.clear()
        val blockId = createSavedInkNote()
        val exportDir = File(context.filesDir, "l11-export-test").apply {
            deleteRecursively()
            check(mkdirs())
        }
        val target = File(exportDir, "PIM-ink-$blockId.png")
        val output = Uri.parse("content://${context.packageName}.l11-export/${target.name}")
        Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(
                Activity.RESULT_OK,
                Intent().apply {
                    data = output
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                },
            ),
        )

        val activity = compose.activity
        val notesModel = model
        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("ink-card-$blockId"))
        compose.onNodeWithTag("ink-export-$blockId").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            target.isFile && target.length() > 0 && !notesModel.busy.value
        }

        // The callback entry must still expose the actual receiving instance to the test.
        val receiving = NativeNotesCallbackMarker.receivingActivityOrNull()
        assertTrue(
            "callback entry must record the actual receiving Activity (receiving=$receiving activity=$activity)",
            receiving === activity,
        )
        val files = checkNotNull(exportDir.listFiles()).filter { it.isFile }
        assertEquals("export action must create exactly one file", 1, files.size)
        assertEquals(target.name, files.single().name)
        val messageBeforeDestroy = notesModel.message.value

        // Destroy the Activity for real; onDestroy must clear the production static entry.
        compose.activityRule.scenario.close()
        val afterDestroy = NativeNotesCallbackMarker.receivingActivityOrNull()
        assertTrue(
            "destroyed Activity must not be reachable through the production static entry (after=$afterDestroy)",
            afterDestroy == null,
        )

        val evidence = JSONObject()
            .put("producer", "formal NativeNotesActivity ink material action (Activity destruction)")
            .put("callbackReceiverIdentity", System.identityHashCode(receiving))
            .put("destroyedActivityIdentity", System.identityHashCode(activity))
            .put("callbackReceiverWasActivity", receiving === activity)
            .put("markerNonEmptyBeforeDestroy", receiving != null)
            .put("markerEmptyAfterDestroy", afterDestroy == null)
            .put("destroyedInstanceReachable", afterDestroy != null)
            .put("fileName", target.name)
            .put("exportedFileCount", files.size)
            .put("message", messageBeforeDestroy)
        val evidenceFile = File(context.filesDir, "l11-acceptance/ink-export-marker-destroy-evidence.json")
        evidenceFile.parentFile?.mkdirs()
        evidenceFile.writeText(evidence.toString(2))
        Log.i("PimL11Evidence", "marker destroy evidence=${evidenceFile.absolutePath} $evidence")
    }

    /**
     * Write-failure cleanup regression (review 6310576747): the picker-created
     * document already exists in the (DocumentsProvider) parent directory before
     * the export runs. When the output stream fails, the app must delete that
     * just-created empty document via DocumentsContract.deleteDocument and must
     * not touch the original note or any sibling file.
     */
    @Test
    fun formalInkExportWriteFailureDeletesPickerCreatedEmptyDocumentViaDocumentsContract() {
        val blockId = createSavedInkNote()
        val noteId = model.selectedId.value!!
        val original = note().source.toString()
        val exportDir = File(context.filesDir, "l11-export-test").apply {
            deleteRecursively()
            check(mkdirs())
        }
        // Sibling that must survive the cleanup untouched.
        val sibling = File(exportDir, "sibling-keep.txt").apply { writeText("keep-me") }
        val target = File(exportDir, "PIM-ink-$blockId.png")
        // The picker has already created the (empty) target document.
        check(target.createNewFile()) { "picker-created target must start empty" }
        assertEquals(0L, target.length())
        val originalRevision = note().revision
        val modelBefore = model
        val resolver = context.contentResolver
        val output = Uri.parse("content://${context.packageName}.l11-export/${target.name}")
        // The URI is a document URI in this provider's documents tree.
        val documentUri = DocumentsContract.buildDocumentUri(
            "${context.packageName}.l11-export", target.name,
        )

        // Read back the picker-created empty document through the provider.
        val rowsBefore = mutableListOf<String>()
        resolver.query(documentUri, arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null)
            ?.use { cursor -> while (cursor.moveToNext()) rowsBefore.add(cursor.getString(0)) }
        assertEquals(listOf(target.name), rowsBefore)

        Intents.intending(hasAction(Intent.ACTION_CREATE_DOCUMENT)).respondWith(
            Instrumentation.ActivityResult(
                Activity.RESULT_OK,
                Intent().apply {
                    data = documentUri
                    addFlags(Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
                },
            ),
        )

        // Old-entry contrast: plain ContentResolver.delete is rejected by this provider
        // (like a real DocumentsProvider) and must leave the empty target in place.
        val oldDeleteError = runCatching { resolver.delete(documentUri, null, null) }.exceptionOrNull()
        assertTrue("old plain delete must be rejected", oldDeleteError is UnsupportedOperationException)
        assertTrue("old plain delete must leave the empty target", target.isFile && target.length() == 0L)

        // Arm the provider so the app's very next write-open to this document fails.
        File(exportDir, "fail-${target.name}").writeText("L11 simulated provider write failure")

        compose.onNodeWithTag("note-document").performScrollToNode(hasTestTag("ink-card-$blockId"))
        compose.onNodeWithTag("ink-export-$blockId").performScrollTo().assertIsDisplayed().performClick()
        compose.waitUntil(20_000) {
            !modelBefore.busy.value && modelBefore.message.value != null &&
                modelBefore.message.value!!.contains("导出失败")
        }

        val rowsAfter = mutableListOf<String>()
        runCatching {
            resolver.query(
                DocumentsContract.buildChildDocumentsUri("${context.packageName}.l11-export", "root"),
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null,
            )?.use { cursor -> while (cursor.moveToNext()) rowsAfter.add(cursor.getString(0)) }
        }
        // The just-created document must no longer be readable back through the provider.
        val readBackAfter = runCatching {
            resolver.query(
                documentUri,
                arrayOf(DocumentsContract.Document.COLUMN_DOCUMENT_ID), null, null, null,
            )?.use { cursor -> mutableListOf<String>().apply { while (cursor.moveToNext()) add(cursor.getString(0)) } }
        }.getOrNull()
        assertTrue(
            "empty target must be deleted after write failure (rowsAfter=$rowsAfter readBackAfter=$readBackAfter)",
            target.name !in rowsAfter && (readBackAfter == null || readBackAfter.isEmpty()),
        )
        // Sibling and original note are untouched.
        assertEquals("keep-me", sibling.readText())
        val after = note()
        assertEquals(original, after.source.toString())
        assertEquals(originalRevision, after.revision)

        val receivedIds = L11ExportTestProvider.DELETE_DOCUMENT_IDS.toList()
        assertTrue(
            "deleteDocument must receive the selected document id (received=$receivedIds)",
            receivedIds.any { it?.substringAfterLast('/') == target.name },
        )

        val evidence = JSONObject()
            .put("producer", "formal NativeNotesActivity ink material action (write failure)")
            .put("plainDeleteRejected", oldDeleteError is UnsupportedOperationException)
            .put("deleteDocumentReceivedIds", JSONObject.wrap(receivedIds))
            .put("fileName", target.name)
            .put("pickerCreatedEmptyReadBack", rowsBefore)
            .put("emptyDocumentDeleted", target.name !in rowsAfter)
            .put("documentReadBackAfter", readBackAfter)
            .put("parentDocumentsAfter", rowsAfter)
            .put("siblingKeptIntact", sibling.readText() == "keep-me")
            .put("originalNoteUnchanged", after.source.toString() == original && after.revision == originalRevision)
            .put("message", modelBefore.message.value)
        val evidenceFile = File(context.filesDir, "l11-acceptance/ink-export-write-failure-evidence.json")
        evidenceFile.parentFile?.mkdirs()
        evidenceFile.writeText(evidence.toString(2))
        Log.i("PimL11Evidence", "write-failure ink evidence=${evidenceFile.absolutePath} $evidence")
    }

    private fun sha256(value: ByteArray) =
        MessageDigest.getInstance("SHA-256").digest(value).joinToString("") { "%02x".format(it) }
}
