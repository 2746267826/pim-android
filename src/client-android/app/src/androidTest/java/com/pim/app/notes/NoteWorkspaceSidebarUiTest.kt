package com.pim.app.notes

import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.width
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.getValue
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.unit.dp
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertExists
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.platform.testTag
import com.pim.app.ui.theme.PimAppTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.concurrent.atomic.AtomicReference

class NoteWorkspaceSidebarUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun switchingBetweenNotesAndMaterialsKeepsTheSelectedWorkspaceSectionVisible() {
        compose.setContent {
            var section by remember { mutableStateOf(NoteWorkspaceSection.Notes) }
            PimAppTheme {
                NoteWorkspaceSidebar(
                    modifier = Modifier.width(280.dp).height(700.dp),
                    section = section,
                    onSectionChange = { section = it },
                    notesContent = {
                        var folder by rememberSaveable { mutableStateOf("根目录") }
                        Column(it) {
                            Text("笔记列表内容")
                            Text("当前位置：$folder")
                            TextButton(onClick = { folder = "课程" }) { Text("进入课程") }
                        }
                    },
                    materialsContent = { Text("本篇材料内容", it) },
                )
            }
        }

        compose.onNodeWithTag("note-workspace-sidebar").assertIsDisplayed()
        compose.onNodeWithText("笔记列表内容").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-tab-materials").performClick()
        compose.onNodeWithText("本篇材料内容").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-tab-notes").performClick()
        compose.onNodeWithText("笔记列表内容").assertIsDisplayed()
        compose.onNodeWithText("当前位置：课程").assertIsDisplayed()
    }

    @Test
    fun resizeHandleChangesTheSharedSidebarWidthAndCollapsedLayoutHidesTheSidebar() {
        val observedFraction = AtomicReference(0f)
        compose.setContent {
            var expanded by remember { mutableStateOf(true) }
            var fraction by remember { mutableStateOf(NativeNoteWorkspacePreferences.DEFAULT_SIDEBAR_FRACTION) }
            SideEffect { observedFraction.set(fraction) }
            PimAppTheme {
                Column(Modifier.fillMaxSize().height(700.dp)) {
                    TextButton(onClick = { expanded = false }) { Text("收起列表") }
                    NoteWorkspaceSplitLayout(
                        sidebarVisible = expanded,
                        sidebarWidthDp = noteWorkspaceSidebarWidth(1000f, fraction),
                        onFractionChange = { fraction = it },
                        onResizeFinished = { fraction = it },
                        workspaceWidthDp = 1000f,
                        fraction = fraction,
                        sidebar = {
                            if (expanded) Box(Modifier.fillMaxSize().testTag("workspace-sidebar-content")) {
                                Text("侧栏")
                            } else Box(Modifier)
                        },
                        editor = { Box(Modifier.fillMaxSize().testTag("workspace-editor-content")) { Text("编辑区") } },
                    )
                    Text("比例：$fraction", Modifier.testTag("workspace-fraction"))
                }
            }
        }

        compose.onNodeWithTag("workspace-sidebar-content").assertIsDisplayed()
        compose.onNodeWithTag("workspace-editor-content").assertExists()
        compose.onNodeWithTag("note-workspace-resize-handle").performTouchInput {
            down(center)
            moveTo(center + Offset(60f, 0f))
            up()
        }
        compose.waitForIdle()
        assertTrue(observedFraction.get() > NativeNoteWorkspacePreferences.DEFAULT_SIDEBAR_FRACTION)
        compose.onNodeWithText("收起列表").performClick()
        compose.onNodeWithTag("workspace-sidebar-content").assertDoesNotExist()
        compose.onNodeWithTag("workspace-editor-content").assertExists()
    }

    @Test
    fun emptyWideWorkspaceOffersLibraryAndCreateActions() {
        var created = false
        compose.setContent {
            var expanded by remember { mutableStateOf(false) }
            PimAppTheme {
                NoteWorkspaceEmptySelection(
                    sidebarExpanded = expanded,
                    onToggleSidebar = { expanded = true },
                    onCreate = { created = true },
                )
            }
        }

        compose.onNodeWithTag("note-workspace-empty-selection").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-show-library").performClick()
        compose.onNodeWithTag("note-workspace-create-note").performClick()
        assertTrue(created)
    }
}
