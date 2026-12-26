package com.pim.app.notes

import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import com.pim.app.ui.theme.PimTheme
import org.junit.Rule
import org.junit.Test

class A04OfflineSearchUiTest {
    @get:Rule val compose = createComposeRule()

    @Test
    fun offlineStateShowsExactBannerAndPendingSyncBadge() {
        compose.setContent {
            PimTheme {
                NoteFullTextSearchSection(
                    state = NoteSearchUiState(
                        visible = true,
                        query = "梯度",
                        hasSearched = true,
                        offline = true,
                        cacheOnly = true,
                        items = listOf(
                            NoteSearchHit(
                                noteId = "11111111-1111-4111-8111-111111111111",
                                title = "梯度实验记录",
                                snippet = "周五复核",
                                fields = listOf(NoteSearchField("body", "正文", 1)),
                                field = "body",
                                index = 1,
                                updatedAt = null,
                                syncState = NoteSearchSyncState.Syncing,
                                localCache = true,
                            ),
                            NoteSearchHit(
                                noteId = "22222222-2222-4222-8222-222222222222",
                                title = "梯度冲突记录",
                                snippet = "周五冲突稿",
                                fields = listOf(NoteSearchField("body", "正文", 1)),
                                field = "body",
                                index = 1,
                                updatedAt = null,
                                syncState = NoteSearchSyncState.Conflict,
                                localCache = true,
                            ),
                        ),
                        totalCount = 2,
                        page = 1,
                        totalPages = 1,
                    ),
                    onClose = {},
                    onSearch = { _, _, _, _ -> },
                    onLoadMore = {},
                    onRetry = {},
                    onOpenResult = {},
                )
            }
        }

        compose.onNodeWithText("已断网 · 仅搜索本机缓存").assertIsDisplayed()
        compose.onNodeWithText("正在同步").assertExists()
        compose.onNodeWithText("冲突待确认").assertExists()
        compose.onNodeWithText("梯度实验记录").assertExists()
    }
}
