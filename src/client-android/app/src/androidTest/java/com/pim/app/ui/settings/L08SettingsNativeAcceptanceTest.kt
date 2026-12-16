package com.pim.app.ui.settings

import android.view.View
import android.view.ViewGroup
import android.webkit.WebView
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsOff
import androidx.compose.ui.test.assertIsOn
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onAllNodes
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNode
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.lifecycle.ViewModelProvider
import androidx.test.espresso.Espresso.closeSoftKeyboard
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.MainActivity
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import java.util.UUID

/**
 * L08 connected acceptance: enters the native settings destination through the real launcher
 * Activity, then asserts the account/server, AI/ASR, sync and list-to-detail user flows.
 * The expected missing UI remains as executable assertions; this test is intentionally RED
 * until the separately authorized product work supplies the native settings list and details.
 *
 * Read-only impact map for the authorized future product slice:
 * - `src/client-android/app/src/main/java/com/pim/app/ui/root/PimRootScreen.kt` routes the
 *   formal shell to `src/client-android/app/src/main/java/com/pim/app/ui/settings/SettingsScreen.kt`;
 *   that screen and `src/client-android/app/src/main/java/com/pim/app/ui/settings/SettingsViewModel.kt`
 *   currently own the long form, API URL/login and device collection network preference, but
 *   have no settings list/details or AI state. Server URL persistence is in
 *   `src/client-android/core/src/main/java/com/pim/core/settings/ServerSettingsStore.kt`.
 * - `src/client-android/app/src/main/java/com/pim/app/notes/NoteAutoSubmitControl.kt`,
 *   `src/client-android/app/src/main/java/com/pim/app/notes/NotesViewModel.kt`,
 *   `src/client-android/app/src/main/java/com/pim/app/notes/NoteUploadRepository.kt` and
 *   `src/client-android/app/src/main/java/com/pim/app/notes/NoteAsrScreen.kt` contain
 *   version-scoped local auto-upload authorization and ASR UI; they do not expose the
 *   server-shared note-organization default or global AI settings.
 * - `src/client-android/core/src/main/java/com/pim/core/network/NativeNotesApi.kt` contains
 *   current note processing and ASR endpoints and `ApiService.kt` composes it. Their current
 *   contract locks are `native-notes` at
 *   `31ace6e7681d4ed5f578ff91f0c3e3a9f6f841e2` and transitive `shared` at
 *   `9a9737f7df4dcd858fcba07de98da874ff892dcf`; note-preference endpoints need a newly
 *   confirmed native-notes contract revision.
 * - Admin AI model/ASR configuration, call logs and statistics have no Android API service
 *   or `ai` contract lock. `src/client-android/core/src/main/java/com/pim/core/contract/ContractModelsAuth.kt`
 *   exposes `UserInfo.role` under the `auth`
 *   lock `f10d70e1dd43b45956b6c26ee81df788d95e1967`; admin credential values must remain
 *   server-side and must not be echoed into Android UI or logs.
 * - `src/client-android/core/src/main/java/com/pim/core/network/FilesApi.kt`,
 *   `src/client-android/app/src/main/java/com/pim/app/files/FilesViewModel.kt` and
 *   `src/client-android/app/src/main/java/com/pim/app/files/FilesScreen.kt` implement read-only browsing under
 *   `files` lock `48726720f1f556eeddb8aff8d373789b3bf632bc`, not automatic file sync.
 *   `src/client-android/app/src/main/java/com/pim/app/mobile/sync/MobileSyncScheduler.kt` uses
 *   the `mobile` lock `f10d70e1dd43b45956b6c26ee81df788d95e1967`
 *   for the device-collection upload network constraint; it cannot stand in for note/file
 *   sync preferences. The L08 workspace consumer pin remains `workspace` lock
 *   `7af64a8b892b066cac7476c8a042ad3ad3b06ec4` (snapshot SHA-256
 *   `8b2a7a8df323583f1d6eaab073b760cc9f924ae128384653508923eca12be1d9`).
 *
 * NOT-VERIFIED（真机未测）: isolated AI/ASR service behavior, physical-device settings flows,
 * and OEM differences. No WebView or Web acceptance substitutes for this Android surface.
 */
class L08SettingsNativeAcceptanceTest {
    @get:Rule
    val compose = createAndroidComposeRule<MainActivity>()

    @Test
    fun formalSettingsEntryOpensAccountAndServerDetailsFromTheNativeList() {
        openNativeSettings()

        compose.onNodeWithTag("settings-root").assertIsDisplayed()
        assertNoWebViewInWindow("L08 设置验收必须读取 Android 原生页面")

        compose.onNodeWithText("账号与服务器")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithText("账号与服务器详情").assertIsDisplayed()
        compose.onNodeWithText("服务器地址").assertIsDisplayed()
        compose.onNodeWithText("账号状态").assertIsDisplayed()
    }

    @Test
    fun regularAiDetailsShowSharedDefaultAndAllowAutomaticProcessingAndAsrRouting() {
        withAuthenticatedRole("User") {
            openNativeSettings()

            compose.onNodeWithText("AI 与 ASR")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            compose.onNodeWithText("AI 与 ASR 设置").assertIsDisplayed()
            compose.onNodeWithText("服务器共享的笔记整理默认").assertIsDisplayed()
            compose.onNodeWithTag("settings-ai-auto-process").assertIsDisplayed()
            compose.onNodeWithTag("settings-ai-asr-route").assertIsDisplayed()

            toggleAndRestore("settings-ai-auto-process")
            compose.onNodeWithTag("settings-ai-asr-route").performClick()
            compose.onNodeWithText("ASR 路由").assertIsDisplayed()

            compose.onAllNodes(hasText("Provider", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasText("API Key", substring = true)).assertCountEquals(0)
            compose.onAllNodes(hasText("密钥", substring = true)).assertCountEquals(0)
        }
    }

    @Test
    fun adminAiDetailsExposeModelAsrCallsAndStatisticsWithoutEchoingCredentials() {
        withAuthenticatedRole("Admin") {
            openNativeSettings()

            compose.onNodeWithText("AI 与 ASR")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()
            compose.onNodeWithText("管理员 AI 配置")
                .performScrollTo()
                .assertIsDisplayed()
                .performClick()

            compose.onNodeWithText("模型设置").assertIsDisplayed()
            compose.onNodeWithText("ASR 配置").assertIsDisplayed()
            compose.onNodeWithText("调用记录").assertIsDisplayed()
            compose.onNodeWithText("统计").assertIsDisplayed()
            compose.onNodeWithText("凭据由服务器保存，客户端不会回显", substring = true).assertIsDisplayed()
            compose.onAllNodes(hasText("sk-", substring = true)).assertCountEquals(0)
        }
    }

    @Test
    fun syncDetailsKeepNoteAndFileSyncSeparateFromDeviceCollectionNetworkPolicy() {
        openNativeSettings()

        compose.onNodeWithText("同步")
            .performScrollTo()
            .assertIsDisplayed()
            .performClick()
        compose.onNodeWithText("同步设置").assertIsDisplayed()
        compose.onNodeWithText("笔记有网络时自动同步").assertIsDisplayed()
        compose.onNodeWithText("文件有网络时自动同步").assertIsDisplayed()
        compose.onNodeWithText("非流量网络偏好仅限制设备采集上传", substring = true).assertIsDisplayed()
        compose.onNodeWithTag("settings-sync-notes-auto").assertIsOn()
        compose.onNodeWithTag("settings-sync-files-auto").assertIsOn()

        toggleAndRestore("settings-device-sync-unmetered-only")
        compose.onNodeWithTag("settings-sync-notes-auto").assertIsOn()
        compose.onNodeWithTag("settings-sync-files-auto").assertIsOn()
    }

    private fun openNativeSettings() {
        compose.onNodeWithTag("pim-nav-settings").performClick()
        compose.waitUntil(timeoutMillis = 20_000) {
            compose.onAllNodes(hasText("设置")).fetchSemanticsNodes().isNotEmpty() &&
                compose.onAllNodesWithTag("settings-root").fetchSemanticsNodes().isNotEmpty()
        }
    }

    private fun withAuthenticatedRole(role: String, assertion: () -> Unit) {
        openNativeSettings()
        val settingsViewModel = compose.runOnIdle {
            ViewModelProvider(compose.activity)[SettingsViewModel::class.java]
        }
        compose.waitUntil(timeoutMillis = 10_000) {
            settingsViewModel.state.value.apiAddress.isNotBlank()
        }
        val originalApiAddress = settingsViewModel.state.value.apiAddress

        MockWebServer().use { server ->
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    if (request.method != "POST" || request.path != "/api/v1/auth/login") {
                        return MockResponse().setResponseCode(404).setBody("{}")
                    }
                    val login = JSONObject(request.body.readUtf8())
                    val username = login.getString("username")
                    val userId = UUID.nameUUIDFromBytes("l08-$role".toByteArray()).toString()
                    val auth = JSONObject()
                        .put("accessToken", "l08-access-$role")
                        .put("refreshToken", "l08-refresh-$role")
                        .put("expiresAt", "2099-01-01T00:00:00Z")
                        .put("user", JSONObject()
                            .put("id", userId)
                            .put("username", username)
                            .put("role", role))
                    return MockResponse()
                        .setHeader("Content-Type", "application/json")
                        .setBody(JSONObject()
                            .put("code", 0)
                            .put("message", "OK")
                            .put("timestamp", "2026-01-01T00:00:00Z")
                            .put("data", auth)
                            .toString())
                }
            }
            server.start()
            try {
                val apiAddress = server.url("/api/v1/").toString()
                compose.onNode(hasSetTextAction() and hasText("API 地址"))
                    .performScrollTo()
                    .performTextReplacement(apiAddress)
                closeSoftKeyboard()
                compose.onNodeWithText("保存", useUnmergedTree = true)
                    .performScrollTo()
                    .performClick()
                compose.waitUntil(timeoutMillis = 10_000) {
                    settingsViewModel.state.value.apiAddress == apiAddress
                }

                val username = "l08-${role.lowercase()}"
                compose.onNode(hasSetTextAction() and hasText("用户名"))
                    .performScrollTo()
                    .performTextReplacement(username)
                compose.onNode(hasSetTextAction() and hasText("密码"))
                    .performScrollTo()
                    .performTextReplacement("l08-isolated-password")
                closeSoftKeyboard()
                compose.onNodeWithText("登录", useUnmergedTree = true)
                    .performScrollTo()
                    .performClick()
                compose.waitUntil(timeoutMillis = 20_000) {
                    settingsViewModel.state.value.isLoggedIn
                }

                assertion()
            } finally {
                compose.runOnUiThread {
                    settingsViewModel.logout()
                    settingsViewModel.updateApiAddress(originalApiAddress)
                    settingsViewModel.saveApiAddress()
                }
            }
        }
    }

    private fun toggleAndRestore(tag: String) {
        val initiallyOn = isOn(tag)
        val toggle = compose.onNodeWithTag(tag)
        toggle.performClick()
        if (initiallyOn) toggle.assertIsOff() else toggle.assertIsOn()
        toggle.performClick()
        if (initiallyOn) toggle.assertIsOn() else toggle.assertIsOff()
    }

    private fun isOn(tag: String): Boolean {
        val toggle = compose.onNodeWithTag(tag)
        return runCatching {
            toggle.assertIsOn()
            true
        }.getOrElse {
            toggle.assertIsOff()
            false
        }
    }

    private fun assertNoWebViewInWindow(message: String) {
        compose.waitForIdle()
        val found = arrayOfNulls<WebView>(1)
        InstrumentationRegistry.getInstrumentation().runOnMainSync {
            found[0] = findWebView(compose.activity.window.decorView)
        }
        assertTrue("$message：窗口层级存在 WebView", found[0] == null)
    }

    private fun findWebView(view: View): WebView? {
        if (view is WebView) return view
        if (view is ViewGroup) {
            for (index in 0 until view.childCount) {
                findWebView(view.getChildAt(index))?.let { return it }
            }
        }
        return null
    }
}
