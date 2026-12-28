package com.pim.app.notes

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.unit.dp
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.ui.theme.PimMotionSettings
import com.pim.app.ui.theme.PimTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteWorkspaceChromeTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun sidebarShowsActiveModeAndCanCollapse() {
        var mode by mutableStateOf(NoteWorkspaceSidebarMode.Notes)
        var collapsed by mutableStateOf(false)

        compose.setContent {
            PimTheme {
                if (!collapsed) NoteWorkspaceSidebar(
                    width = 300.dp,
                    availableWidth = 1200.dp,
                    mode = mode,
                    onModeChange = { mode = it },
                    onWidthChange = {},
                    onResetWidth = {},
                    onCollapse = { collapsed = true },
                    motion = PimMotionSettings(enabled = false, durationScale = 0f),
                ) {
                    androidx.compose.material3.Text("内容")
                }
            }
        }

        compose.onNodeWithTag("workspace-notes-tab").assertIsSelected()
        compose.onNodeWithTag("workspace-materials-tab").performClick()
        assertEquals(NoteWorkspaceSidebarMode.Materials, mode)
        compose.onNodeWithTag("workspace-materials-tab").assertIsSelected()
        compose.onNodeWithTag("workspace-collapse").performClick()
        assertTrue(collapsed)
    }
}
