package com.pim.app.notes

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredHeight
import androidx.compose.foundation.layout.requiredWidth
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertTextEquals
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.unit.dp
import com.pim.app.recording.RecordingPermissions
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteEditorResponsiveUiTest {
    @get:Rule val compose = createComposeRule()

    @Test fun wideLayoutKeepsOneContinuousDocumentWithTheMaterialRailAndTopRightFinish() {
        val note = NoteDocument.create().withTitle("宽屏讲义").withBlocks(listOf(
            markdownBlock("前段正文"),
            inkBlock(320f),
            markdownBlock("后段正文"),
        ))
        compose.setContent {
            PimTheme {
                Box(Modifier.requiredWidth(1100.dp).requiredHeight(900.dp)) {
                    NativeNotesScreen(
                        state = NotesState(
                            loaded = true,
                            entries = listOf(NoteEntry(note.id, note.title)),
                            documents = mapOf(note.id to note),
                            savedRevisions = mapOf(note.id to note.revision),
                        ),
                        selectedId = note.id,
                        recording = RecordingState(),
                        busy = false,
                        message = null,
                        playing = null,
                        recordingPermissions = RecordingPermissions(),
                        materials = NoteMaterialsState(loaded = true),
                        onCreate = {},
                        onOpen = {},
                        readDocument = { note },
                        onProblem = {},
                        onChange = { _, _ -> },
                        onRetry = {},
                        photoFile = { _, _ -> error("No photo") },
                        onInsertPhoto = { _, _, _ -> },
                        onRecord = {},
                        onPauseResume = {},
                        onFinish = {},
                        onPlay = { _, _ -> },
                        onExport = {},
                        onRetryMaterial = {},
                        onExportMaterial = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("note-materials-rail").assertExists()
        compose.onNodeWithTag("note-document").performScrollToIndex(2)
        compose.onNodeWithTag("note-document-editor").assertExists()
        assertEquals("wide layout must host exactly one continuous Tiptap surface", 1,
            compose.onAllNodesWithTag("note-document-editor").fetchSemanticsNodes().size)
        compose.onNodeWithTag("note-top-title", useUnmergedTree = true).assertTextEquals("宽屏讲义")
        compose.onNodeWithTag("note-finish").assertExists()
    }
}
