package com.pim.app.notes

import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput

import com.pim.app.ui.theme.PimTheme

import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class NoteBulkSearchUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun selectedSearchHitsAndCompleteServerScopeCanBeAddedToTheMixedList() {
        val toggledIds = mutableListOf<String>()
        var fullScopeRequests = 0
        val noteId = "00000000-0000-0000-0000-000000000111"

        compose.setContent {
            PimTheme {
                NoteFullTextSearchSection(
                    state = NoteSearchUiState(
                        visible = true,
                        hasSearched = true,
                        query = "roadmap",
                        items = listOf(
                            NoteSearchHit(
                                noteId = noteId,
                                title = "Roadmap",
                                snippet = "",
                                fields = emptyList(),
                                field = null,
                                index = null,
                                updatedAt = null,
                            ),
                        ),
                    ),
                    onClose = {},
                    onSearch = { _, _, _ -> },
                    onLoadMore = {},
                    onRetry = {},
                    onOpenResult = {},
                    selectionMode = true,
                    selectionCount = 2,
                    onToggleSelection = { toggledIds += it },
                    onAddSearchScope = { fullScopeRequests++ },
                )
            }
        }

        compose.onNodeWithTag("note-fulltext-select-" + noteId).performClick()
        compose.onNodeWithTag("note-fulltext-select-all-matches").assertIsEnabled().performClick()

        compose.runOnIdle {
            assertEquals(listOf(noteId), toggledIds)
            assertEquals(1, fullScopeRequests)
        }
    }

    @Test
    fun fullSearchScopeRequiresTheCurrentSubmittedQuery() {
        compose.setContent {
            PimTheme {
                NoteFullTextSearchSection(
                    state = NoteSearchUiState(
                        visible = true,
                        hasSearched = true,
                        query = "roadmap",
                    ),
                    onClose = {},
                    onSearch = { _, _, _ -> },
                    onLoadMore = {},
                    onRetry = {},
                    onOpenResult = {},
                    selectionMode = true,
                    onToggleSelection = {},
                    onAddSearchScope = {},
                )
            }
        }

        compose.onNodeWithTag("note-fulltext-select-all-matches").assertIsEnabled()
        compose.onNodeWithTag("note-fulltext-search-query").performTextInput(" updated")
        compose.onNodeWithTag("note-fulltext-select-all-matches").assertIsNotEnabled()
    }
}
