package com.pim.app.notes

import androidx.compose.runtime.saveable.SaverScope
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.assertEquals
import org.junit.Test

class NoteEditorCoordinatorTest {
    @Test
    fun saveableStateRestoresSelectedBlockAndRetainedRichInsertionAnchor() {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Unconfined)
        try {
            val source = "alpha **bold** omega"
            val note = NoteDocument.create(newNoteId()).let { document ->
                val firstBlock = document.blocks.single()
                document.withBlocks(
                    listOf(
                        JsonObject(firstBlock + ("text" to JsonPrimitive(source))),
                        markdownBlock("later block"),
                    )
                )
            }
            val blockId = note.blocks.first().string("id")
            val anchor = NoteInsertion(
                blockId = blockId,
                offset = 8,
                expectedText = source,
                before = "alpha **",
                after = "bold** omega",
            )
            var retained: NoteInsertion? = null
            val saver = NoteEditorCoordinator.saver(
                scope = scope,
                onInsertionChanged = { retained = it },
                restoreInsertion = { retained },
            )
            val editor = NoteEditorCoordinator(scope, onInsertionChanged = { retained = it })
            editor.remember(anchor, focused = true, marks = setOf("bold"))

            val saverScope = object : SaverScope {
                override fun canBeSaved(value: Any): Boolean = true
            }
            val saved = with(saver) { with(saverScope) { save(editor) } }
            val restored = saver.restore(checkNotNull(saved))

            assertEquals(anchor, retained)
            assertEquals(blockId, restored?.selectedBlock)
            assertEquals(anchor, restored?.insertion(note))
            restored?.remember(
                NoteInsertion(blockId, 0, source, before = "", after = source),
                focused = false,
                marks = emptySet(),
            )
            assertEquals(anchor, restored?.insertion(note))
            val selectedOnly = NoteEditorCoordinator.saver(scope, restoreInsertion = { null })
                .restore(checkNotNull(saved))
            assertEquals(blockId, selectedOnly?.selectedBlock)
            assertEquals(NoteInsertion(blockId, source.length), selectedOnly?.insertion(note))

            val changedNote = note.replaceBlock(blockId) {
                JsonObject(it + ("text" to JsonPrimitive("short")))
            }
            assertEquals(
                NoteInsertion(blockId, "short".length),
                restored?.insertion(changedNote),
            )
            val legacyReviewId = newNoteId()
            val legacyRestored = NoteEditorCoordinator.saver(scope, restoreInsertion = { null })
                .restore(arrayListOf(legacyReviewId))
            assertEquals(listOf(legacyReviewId), legacyRestored?.reviewIds)
        } finally {
            scope.cancel()
        }
    }
}
