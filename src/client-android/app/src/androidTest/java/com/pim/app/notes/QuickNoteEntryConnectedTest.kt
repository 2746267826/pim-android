package com.pim.app.notes

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ShortcutManager
import android.os.Build
import android.widget.FrameLayout
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextReplacement
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import androidx.test.runner.lifecycle.ActivityLifecycleMonitorRegistry
import androidx.test.runner.lifecycle.Stage
import com.pim.app.MainActivity
import com.pim.app.R
import com.pim.app.recording.RecordingRepository
import dagger.hilt.android.EntryPointAccessors
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.runBlocking
import okhttp3.mockwebserver.Dispatcher
import okhttp3.mockwebserver.MockResponse
import okhttp3.mockwebserver.MockWebServer
import okhttp3.mockwebserver.RecordedRequest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class QuickNoteEntryConnectedTest {
    @get:Rule val compose = createEmptyComposeRule()
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context = instrumentation.targetContext

    @Test fun packageExposesOneNewNoteShortcutACompactWidgetAndASystemBoundTile() {
        val pm = context.packageManager
        val launcher = ComponentName(context, MainActivity::class.java)
        val shortcut = context.getSystemService(ShortcutManager::class.java).manifestShortcuts
            .single { it.id == "pim_new_note" }
        assertEquals(launcher, shortcut.activity)
        assertEquals("新建笔记", shortcut.shortLabel.toString())
        assertEquals(QuickNoteEntry.ACTION_CREATE, shortcut.intent?.action)
        assertEquals(ComponentName(context, QuickNoteShortcutActivity::class.java), shortcut.intent?.component)
        val widget = ComponentName(context, QuickNoteWidgetProvider::class.java)
        val receiver = pm.getReceiverInfo(widget, PackageManager.GET_META_DATA)
        assertFalse(receiver.exported)
        assertEquals(R.xml.quick_note_widget_info, receiver.metaData.getInt(AppWidgetManager.META_DATA_APPWIDGET_PROVIDER))
        val provider = AppWidgetManager.getInstance(context).installedProviders.single { it.provider == widget }
        assertEquals(R.layout.quick_note_widget, provider.initialLayout)
        assertEquals(0, provider.updatePeriodMillis)
        val tile = pm.getServiceInfo(ComponentName(context, QuickNoteTileService::class.java), 0)
        assertEquals("新建笔记", tile.loadLabel(pm).toString())
        assertTrue(tile.exported)
        assertEquals("android.permission.BIND_QUICK_SETTINGS_TILE", tile.permission)
        val tileIntent = Intent("android.service.quicksettings.action.QS_TILE").setPackage(context.packageName)
        assertTrue(pm.queryIntentServices(tileIntent, 0).any { it.serviceInfo.name == tile.name })
        val route = QuickNoteEntry.intent(context)
        assertEquals(QuickNoteEntry.ACTION_CREATE, route.action)
        assertFalse(pm.getActivityInfo(checkNotNull(route.component), 0).exported)
        assertNull(route.data)
        assertNull(route.extras)
        if (Build.VERSION.SDK_INT >= 31) assertTrue(QuickNoteEntry.pendingIntent(context).isImmutable)
    }

    @Test fun repeatedEntryDuringLoginRecreatesIntoOneEditorThenWidgetCreatesTheNextNote() {
        val deps = EntryPointAccessors.fromApplication(context, NotesQaEntryPoint::class.java)
        val tokens = deps.tokens()
        val settings = deps.settings()
        val previous = tokens.snapshot()
        val previousUrl = settings.getBaseUrl()
        val logins = AtomicInteger()
        val probes = AtomicInteger()
        var syntheticRecording: RecordingRepository? = null
        var syntheticSessionId: String? = null
        val server = MockWebServer()
        server.dispatcher = object : Dispatcher() {
            override fun dispatch(request: RecordedRequest): MockResponse {
                if (request.path == "/api/version") {
                    probes.incrementAndGet()
                    return MockResponse().setBody("""{"capabilities":["mobileItemResultsV1"]}""")
                }
                if (request.path != "/api/v1/auth/login") return MockResponse().setResponseCode(404)
                logins.incrementAndGet()
                return MockResponse().setHeader("Content-Type", "application/json").setBody(
                    """{"code":0,"message":"OK","timestamp":"2026-11-16T10:00:00Z","data":{
                       "accessToken":"quick-test","refreshToken":"quick-test-refresh","expiresAt":"2099-01-01T00:00:00Z",
                       "user":{"id":"aaaaaaaa-aaaa-4aaa-8aaa-aaaaaaaaa010","username":"quick-test","role":"User"}}}""",
                )
            }
        }
        server.start()
        try {
            check(tokens.clear())
            settings.setBaseUrl("https://old.example/api/v1/")
            val notes = deps.notes()
            runBlocking { notes.initialize() }
            val before = notes.state.value.documents.keys
            ActivityScenario.launch<QuickNoteEntryActivity>(QuickNoteEntry.intent(context)).use { entry ->
                waitForLogin()
                compose.onNodeWithText("更换服务器").performScrollTo().performClick()
                compose.onNodeWithTag("quick-note-server").performTextReplacement(server.url("/api/v1/").toString())
                compose.onNodeWithTag("quick-note-connect").performScrollTo().performClick()
                waitForLogin()
                assertEquals(1, probes.get())
                assertEquals(server.url("/api/v1/").toString(), settings.getBaseUrl())
                entry.recreate()
                waitForLogin()
                val shortcut = context.getSystemService(ShortcutManager::class.java).manifestShortcuts
                    .single { it.id == "pim_new_note" }
                context.startActivity(checkNotNull(shortcut.intent).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
                instrumentation.waitForIdleSync()
                waitForLogin()
                assertEquals(before, notes.state.value.documents.keys)
                compose.onNodeWithTag("quick-note-user").performTextReplacement("quick-test")
                compose.onNodeWithTag("quick-note-secret").performTextReplacement("test-input")
                compose.onNodeWithTag("quick-note-login").performScrollTo().performClick()
                val first = awaitEditor()
                val firstId = checkNotNull(first.model.selectedId.value)
                assertEquals(1, logins.get())
                assertEquals(before + firstId, notes.state.value.documents.keys)
                assertEquals(tokens.snapshot().ownerId, NoteSearchBindingStore(context).read(firstId)?.ownerId)
                assertFalse(first.model.recordings.state.value.active)
                assertFalse(first.model.recordings.state.value.preparing)
                instrumentation.runOnMainSync { first.recreate() }
                val restored = awaitEditor(excluding = first)
                assertEquals(firstId, restored.model.selectedId.value)
                assertEquals(before + firstId, notes.state.value.documents.keys)
                instrumentation.runOnMainSync {
                    val recordings = restored.model.recordings
                    recordings.start(firstId)
                    syntheticRecording = recordings
                    syntheticSessionId = checkNotNull(recordings.state.value.session).id
                    val view = QuickNoteWidgetProvider.views(context).apply(context, FrameLayout(context))
                    assertTrue(view.findViewById<android.view.View>(R.id.quick_note_action).performClick())
                }
                val second = awaitEditor(excluding = restored)
                val nextId = checkNotNull(second.model.selectedId.value)
                assertNotEquals(firstId, nextId)
                assertEquals(before + firstId + nextId, notes.state.value.documents.keys)
                val disk = NoteFileStore(File(context.noBackupFilesDir, "notes"))
                assertNull(disk.read(nextId).source["folderId"])
                val active = second.model.recordings.state.value
                assertTrue(active.active)
                assertEquals(syntheticSessionId, active.session?.id)
                assertEquals(firstId, active.session?.noteId)
                instrumentation.runOnMainSync { notes.update(nextId) { it.withTitle("快捷入口编辑新篇") } }
                compose.waitUntil(10_000) {
                    val current = notes.state.value
                    current.savedRevisions[nextId] == current.documents.getValue(nextId).revision
                }
                assertEquals("快捷入口编辑新篇", disk.read(nextId).title)
                assertEquals(firstId, second.model.recordings.state.value.session?.noteId)

                // QuickNoteTileService uses this same immutable PendingIntent on API 34+.
                QuickNoteEntry.pendingIntent(context).send()
                val tileEditor = awaitEditor(excluding = second)
                val tileNoteId = checkNotNull(tileEditor.model.selectedId.value)
                assertNotEquals(nextId, tileNoteId)
                assertEquals(before + firstId + nextId + tileNoteId, notes.state.value.documents.keys)
                assertNull(disk.read(tileNoteId).source["folderId"])
                assertTrue(tileEditor.model.recordings.state.value.active)
                assertEquals(syntheticSessionId, tileEditor.model.recordings.state.value.session?.id)
                assertEquals(firstId, tileEditor.model.recordings.state.value.session?.noteId)
                assertEquals(1, logins.get())
            }
        } finally {
            instrumentation.runOnMainSync {
                syntheticRecording
                    ?.takeIf { it.state.value.session?.id == syntheticSessionId }
                    ?.finish()
                val registry = ActivityLifecycleMonitorRegistry.getInstance()
                listOf(Stage.RESUMED, Stage.PAUSED, Stage.STOPPED).flatMap(registry::getActivitiesInStage)
                    .filter { it is NativeNotesActivity || it is QuickNoteEntryActivity }
                    .forEach { it.finish() }
            }
            tokens.clear()
            if (previousUrl.isNotBlank()) settings.setBaseUrl(previousUrl)
            else context.getSharedPreferences("pim_server_settings", Context.MODE_PRIVATE)
                .edit().remove("server_base_url").commit()
            previous.tokens?.let { old ->
                val identity = previous.serverIdentity ?: return@let
                val owner = previous.ownerId
                if (owner == null) {
                    tokens.save(old.accessToken, old.refreshToken, old.expiresAtUtcMillis, identity)
                } else {
                    tokens.saveOwned(
                        old.accessToken, old.refreshToken, old.expiresAtUtcMillis, identity, owner, previous.ownerName,
                    )
                }
            }
            server.shutdown()
        }
    }

    private fun waitForLogin() = compose.waitUntil(10_000) {
        compose.onAllNodesWithTag("quick-note-login").fetchSemanticsNodes().size == 1
    }

    private fun awaitEditor(excluding: NativeNotesActivity? = null): NativeNotesActivity {
        var editor: NativeNotesActivity? = null
        compose.waitUntil(15_000) {
            instrumentation.runOnMainSync {
                editor = ActivityLifecycleMonitorRegistry.getInstance().getActivitiesInStage(Stage.RESUMED)
                    .filterIsInstance<NativeNotesActivity>().firstOrNull { it !== excluding }
            }
            editor != null
        }
        return checkNotNull(editor)
    }
}
