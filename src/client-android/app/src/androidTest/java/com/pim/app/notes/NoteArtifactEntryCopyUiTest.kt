package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.pim.app.ui.theme.PimTheme
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteArtifactEntryCopyUiTest {
    @get:Rule
    val compose = createComposeRule()

    @Test
    fun sourceAndServiceIdentifiersAreAvailableOnlyAfterOpeningTheirDetails() {
        val noteId = "11111111-1111-4111-8111-111111111111"
        val materialId = "22222222-2222-4222-8222-222222222222"
        val modelId = "third-party-model"
        compose.setContent {
            PimTheme {
                NoteArtifactEntrySheet(
                    state = NoteArtifactRepositoryState(
                        destinations = listOf(
                            NoteArtifactDestination(
                                modelId = modelId,
                                modelRevision = "revision-12",
                                displayName = "测试整理服务",
                                model = "中文整理模型",
                                endpoint = "https://models.example/process",
                                capabilities = listOf("完整记录", "独立分析"),
                                backgroundProcessingAvailable = true,
                            ),
                        ),
                    ),
                    entry = NoteArtifactEntry(
                        noteId = noteId,
                        materialVersionId = materialId,
                        asrTaskId = "33333333-3333-4333-8333-333333333333",
                        title = "会议记录",
                    ),
                    starting = false,
                    actions = NoteArtifactEntryActions(),
                )
            }
        }

        compose.onNodeWithText("会议记录").assertIsDisplayed()
        assertTrue(compose.onAllNodesWithText("笔记标识：$noteId", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
        assertTrue(compose.onAllNodesWithText("模型标识：$modelId", useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())
        assertTrue(compose.onAllNodesWithText("https://models.example/process", substring = true, useUnmergedTree = true)
            .fetchSemanticsNodes(atLeastOneRootRequired = false).isEmpty())

        compose.onNodeWithTag("note-artifact-entry-source-details", useUnmergedTree = true)
            .performClick()
        compose.onNodeWithText("笔记标识：$noteId", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("材料标识：$materialId", useUnmergedTree = true).assertIsDisplayed()

        compose.onNodeWithTag("note-artifact-entry-list")
            .performScrollToNode(hasTestTag("note-artifact-entry-destination-$modelId"))
        compose.onNodeWithTag("note-artifact-entry-destination-details-$modelId", useUnmergedTree = true)
            .performClick()
        compose.onNodeWithTag("note-artifact-entry-destination-details-$modelId", useUnmergedTree = true)
            .assertTextContains("收起服务详情")
        compose.onNodeWithTag("note-artifact-entry-list")
            .performScrollToNode(hasText("https://models.example/process", substring = true))
        compose.onNodeWithText("https://models.example/process", substring = true, useUnmergedTree = true)
            .assertIsDisplayed()
        compose.onNodeWithText("模型标识：$modelId", useUnmergedTree = true).assertIsDisplayed()
        compose.onNodeWithText("模型版本：revision-12", useUnmergedTree = true).assertIsDisplayed()
    }
}
