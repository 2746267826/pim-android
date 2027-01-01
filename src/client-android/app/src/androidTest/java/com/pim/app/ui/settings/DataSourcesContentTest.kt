package com.pim.app.ui.settings

import androidx.activity.ComponentActivity
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertDoesNotExist
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodesWithText
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import com.pim.app.files.FilesFailure
import com.pim.app.ui.theme.PimTheme
import com.pim.core.contract.FileProviderDto
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test

class DataSourcesContentTest {
    @get:Rule
    val composeTestRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun connectedAccountsShowProviderAccountConnectionAndDefaultState() {
        var openWebCalls = 0
        composeTestRule.setContent {
            var selectedPlatform by remember { mutableStateOf<String?>(null) }
            PimTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DataSourcesContent(
                        state = DataSourcesUiState(
                            providers = listOf(
                                provider(name = "maria@example.com"),
                                provider(
                                    id = "google-account",
                                    name = "Drive account",
                                    provider = "google",
                                    isDefault = false,
                                ),
                            ),
                            isLoading = false,
                        ),
                        onRefresh = {},
                        onOpenWebAuthorization = { openWebCalls++ },
                        selectedPlatform = selectedPlatform,
                        onSelectPlatform = { selectedPlatform = it },
                        onBackToPlatforms = { selectedPlatform = null },
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("data-sources-platform-microsoft").assertIsDisplayed()
        composeTestRule.onNodeWithTag("data-sources-platform-google").assertIsDisplayed()
        composeTestRule.onNodeWithText("maria@example.com").assertDoesNotExist()
        composeTestRule.onNodeWithTag("data-sources-platform-microsoft").performClick()
        composeTestRule.onNodeWithTag("data-sources-platform-detail").assertIsDisplayed()
        composeTestRule.onNodeWithText("Microsoft OneDrive").assertIsDisplayed()
        composeTestRule.onNodeWithText("账号：maria@example.com").assertIsDisplayed()
        composeTestRule.onAllNodesWithText("连接状态：已连接").assertCountEquals(1)
        composeTestRule.onNodeWithText("默认状态：默认来源").assertIsDisplayed()
        composeTestRule.onNodeWithText("Drive account").assertDoesNotExist()
        composeTestRule.onNodeWithTag("data-sources-platform-back").performClick()
        composeTestRule.onNodeWithTag("data-sources-platform-google").performClick()
        composeTestRule.onNodeWithTag("data-sources-provider-google-account").assertIsDisplayed()
        composeTestRule.onNodeWithText("账号：Drive account").assertIsDisplayed()
        composeTestRule.onNodeWithText("默认状态：非默认来源").assertIsDisplayed()
        composeTestRule.onNodeWithTag("data-sources-open-web").assertIsDisplayed().performClick()
        assertEquals(1, openWebCalls)
    }

    @Test
    fun providerLoadFailureOffersRetryWithoutNetwork() {
        var refreshCalls = 0
        composeTestRule.setContent {
            PimTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    DataSourcesContent(
                        state = DataSourcesUiState(
                            isLoading = false,
                            failure = FilesFailure("服务暂不可用", httpStatus = 503),
                        ),
                        onRefresh = { refreshCalls++ },
                        onOpenWebAuthorization = {},
                    )
                }
            }
        }

        composeTestRule.onNodeWithTag("data-sources-error")
            .assertIsDisplayed()
            .assertTextContains("服务暂不可用")
        composeTestRule.onNodeWithTag("data-sources-retry").performClick()

        assertEquals(1, refreshCalls)
    }

    private fun provider(
        id: String = "onedrive-account",
        name: String,
        provider: String = "onedrive",
        isDefault: Boolean? = true,
    ) = FileProviderDto(
        id = id,
        provider = provider,
        status = "connected",
        createdAt = "2026-12-20T00:00:00Z",
        updatedAt = "2026-12-20T00:00:00Z",
        accountName = name,
        isDefault = isDefault,
    )
}
