package com.pim.app.mobile.diagnostics

import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.activity.ComponentActivity
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.junit4.createAndroidComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.room.Room
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.data.AppDatabase
import com.pim.app.data.MobileLocationPointEntity
import com.pim.app.forensics.CrashTraceStore
import com.pim.app.location.service.ForegroundLocationRuntimeState
import com.pim.app.location.sprint.SprintCountDisplay
import com.pim.app.location.sprint.SprintSummary
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.settings.TrackingSettings
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.ConnectionProbeStore
import com.pim.app.status.PermissionStatusSnapshot
import com.pim.app.status.StatusCenterState
import com.pim.app.ui.status.DiagnosticExportUiState
import com.pim.app.ui.status.StatusCenterContent
import com.pim.app.ui.theme.PimTheme
import java.io.File
import java.util.zip.ZipFile
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Q05 本端诊断导出验收：复用真实 CrashForensics 文件格式、
 * DiagnosticExportRepository ZIP 与 StatusCenter 二次确认入口。
 *
 * 只使用隔离 cache 目录、内存数据库和合成错误/凭据，不读取或删除
 * 设备上已有的诊断材料；导出文件不自动上传。
 */
@RunWith(AndroidJUnit4::class)
class Q05DiagnosticExportAcceptanceTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val context: Context = instrumentation.targetContext

    @get:Rule
    val composeRule = createAndroidComposeRule<ComponentActivity>()

    @Test
    fun q05SyntheticCredentialErrorMarksLegacyVersionBehindAndRedacts() = runBlocking {
        val root = isolatedRoot()
        val isolatedContext = IsolatedFilesContext(context, root)
        val db = openDatabase()
        try {
            val redactor = DiagnosticRedactor()
            val tracking = newTrackingStore(isolatedContext, "q05-manifest")
            val logs = StructuredLogRepository(isolatedContext, tracking)
            val crashStore = CrashTraceStore(isolatedContext, redactor)
            val crashFile = File(isolatedContext.filesDir, "forensics/crash-traces.jsonl")
            crashFile.parentFile?.mkdirs()
            val legacyOccurredAt = EXPORT_NOW - 2L * 24L * 3600_000L
            crashFile.writeText(
                JSONObject()
                    .put("version", 1)
                    .put("occurredAtUtc", legacyOccurredAt)
                    .put("threadName", "main")
                    .put("threadId", 1)
                    .put(
                        "exceptionType",
                        "com.pim.app.q05.Q05SyntheticCredentialException"
                    )
                    .put(
                        "message",
                        "Authorization: Bearer $BEARER_MARKER; " +
                            "Cookie: session=$COOKIE_MARKER; " +
                            "X-Api-Key: $API_KEY_MARKER"
                    )
                    .put(
                        "stackTrace",
                        "Caused by: java.io.IOException: password=$PASSWORD_MARKER\n" +
                            "\tat com.pim.app.q05.Q05SyntheticCredentialException.access\n" +
                            "\tat access_token=$ACCESS_MARKER"
                    )
                    .put("authorization", "Bearer $AUTHORIZATION_MARKER")
                    .put("jwt", "eyJhbGciOiJIUzI1NiJ9.$JWT_MARKER.c2lnbmF0dXJl")
                    .toString() + "\n",
                Charsets.UTF_8
            )
            val productionCrash = IllegalStateException(
                "q05-current-build Authorization: Bearer $BEARER_MARKER"
            ).apply {
                stackTrace = arrayOf(
                    StackTraceElement(
                        "com.pim.app.q05.Q05CurrentCapture",
                        "explode",
                        "Q05CurrentCapture.kt",
                        7
                    )
                )
            }
            assertTrue(crashStore.record(Thread.currentThread(), productionCrash))
            val appVersion = installedAppVersion()
            logs.info(
                "q05-synthetic",
                "Authorization: Bearer $BEARER_MARKER Cookie: session=$COOKIE_MARKER " +
                    "api_key=$API_KEY_MARKER"
            )
            val repository = newRepository(
                repositoryContext = isolatedContext,
                db = db,
                logs = logs,
                redactor = redactor,
                crashStore = crashStore,
                appVersion = appVersion,
                runtimeState = ForegroundLocationRuntimeState(
                    currentPolicyReason = "Authorization: Bearer $AUTHORIZATION_MARKER"
                )
            )

            val result = repository.export(includeRecentLocations = false)

            ZipFile(result.file).use { zip ->
                val names = zip.entries().asSequence().map { it.name }.toList()
                assertEquals(names.toSet().size, names.size)
                assertFalse(names.contains("locations.jsonl"))

                val manifest = JSONObject(zip.readEntry("manifest.json")!!)
                val crashTraces = manifest.getJSONObject("crashTraces")
                assertEquals(2, crashTraces.getInt("count"))
                assertTrue(crashTraces.getBoolean("versionBehind"))
                assertEquals("mixed", crashTraces.getString("versionStatus"))
                assertEquals(1, crashTraces.getInt("versionBehindCount"))
                assertEquals(1, crashTraces.getInt("versionCurrentCount"))
                assertEquals(0, crashTraces.getInt("versionUnverifiedCount"))
                val records = crashTraces.getJSONArray("records")
                val legacy = records.getJSONObject(0)
                assertEquals(1, legacy.getInt("recordFormatVersion"))
                assertEquals(legacyOccurredAt, legacy.getLong("occurredAtUtc"))
                assertEquals("behind", legacy.getString("versionStatus"))
                assertEquals("app-version-not-recorded", legacy.getString("versionReason"))
                assertTrue(legacy.isNull("appVersionName"))
                assertTrue(legacy.isNull("appVersionCode"))
                val current = records.getJSONObject(1)
                assertEquals(2, current.getInt("recordFormatVersion"))
                assertEquals("current", current.getString("versionStatus"))
                assertEquals("matches-exporting-app", current.getString("versionReason"))
                assertEquals(appVersion.versionName, current.getString("appVersionName"))
                assertEquals(appVersion.versionCode, current.getLong("appVersionCode"))
                assertEquals(2, manifest.getJSONObject("coreExport").getInt("crashTraceCount"))

                var crashRedacted = false
                var statusRedacted = false
                for (name in names) {
                    val content = zip.readEntry(name)!!
                    for (marker in SECRET_MARKERS) {
                        assertFalse("synthetic credential leaked in $name", content.contains(marker))
                    }
                    if (name == "crash-traces.jsonl") {
                        assertTrue(content.contains("Q05SyntheticCredentialException"))
                        assertTrue(content.contains("q05-current-build"))
                        assertTrue(content.contains("\"appVersionName\""))
                        crashRedacted = content.contains("[REDACTED]")
                    }
                    if (name == "status.json") {
                        val reason = JSONObject(content).getString("currentPolicyReason")
                        statusRedacted = reason.contains("[REDACTED]") &&
                            !reason.contains(AUTHORIZATION_MARKER)
                    }
                }
                assertTrue("crash trace must be redacted, not dropped", crashRedacted)
                assertTrue("status JSON must be redacted", statusRedacted)
            }
        } finally {
            db.close()
            root.deleteOwnedTree()
        }
    }

    @Test
    fun q05UnconfirmedExportOmitsRawLocationsAndConfirmedKeepsOnlyRecent24h() = runBlocking {
        val root = isolatedRoot()
        val isolatedContext = IsolatedFilesContext(context, root)
        val db = openDatabase()
        try {
            val redactor = DiagnosticRedactor()
            val tracking = newTrackingStore(isolatedContext, "q05-locations")
            val logs = StructuredLogRepository(isolatedContext, tracking)
            db.mobileDataDao().insertLocationPoint(
                MobileLocationPointEntity(
                    latitude = 31.2304,
                    longitude = 121.4737,
                    recordedAtUtc = EXPORT_NOW - 3600_000L,
                    source = "q05-recent",
                    collectedAtUtc = EXPORT_NOW,
                    rawJson = "{}"
                )
            )
            db.mobileDataDao().insertLocationPoint(
                MobileLocationPointEntity(
                    latitude = 39.9042,
                    longitude = 116.4074,
                    recordedAtUtc = EXPORT_NOW - 25L * 3600_000L,
                    source = "q05-old",
                    collectedAtUtc = EXPORT_NOW,
                    rawJson = "{}"
                )
            )

            val unconfirmed = newRepository(
                repositoryContext = isolatedContext,
                db = db,
                logs = logs,
                redactor = redactor
            ).export(includeRecentLocations = false)

            ZipFile(unconfirmed.file).use { zip ->
                assertFalse(zip.entryNames().contains("locations.jsonl"))
                val manifest = JSONObject(zip.readEntry("manifest.json")!!)
                assertFalse(manifest.getBoolean("includeRecentLocations"))
                assertEquals(0, manifest.getInt("coordinateCount"))
            }

            val confirmed = newRepository(
                repositoryContext = isolatedContext,
                db = db,
                logs = logs,
                redactor = redactor,
                nowMillis = EXPORT_NOW + 1L
            ).export(includeRecentLocations = true)

            ZipFile(confirmed.file).use { zip ->
                val locations = zip.readEntry("locations.jsonl")!!
                    .lineSequence()
                    .filter { it.isNotBlank() }
                    .map { JSONObject(it) }
                    .toList()
                assertEquals(1, locations.size)
                assertEquals("q05-recent", locations[0].getString("source"))
                val manifest = JSONObject(zip.readEntry("manifest.json")!!)
                assertTrue(manifest.getBoolean("includeRecentLocations"))
                assertEquals(1, manifest.getInt("coordinateCount"))
                assertEquals(
                    EXPORT_NOW + 1L - 24L * 3600_000L,
                    manifest.getLong("coordinateRangeStartUtc")
                )
                assertEquals(EXPORT_NOW + 1L, manifest.getLong("coordinateRangeEndUtc"))
            }
        } finally {
            db.close()
            root.deleteOwnedTree()
        }
    }

    @Test
    fun q05LocationConfirmationDialogShowsWarningAndKeepsActionsSeparate() {
        var state by mutableStateOf(
            DiagnosticExportUiState(
                includeRecentLocations = true,
                showLocationConfirmation = true
            )
        )
        var confirmed = false
        var dismissed = false
        composeRule.setContent {
            PimTheme {
                StatusCenterContent(
                    state = StatusCenterState.empty().copy(isLoading = false),
                    sprintSummary = SprintSummary(
                        enabled = true,
                        count = 0,
                        countDisplay = SprintCountDisplay.Value(0)
                    ),
                    exportState = state,
                    onConfirmLocationExport = {
                        confirmed = true
                        state = state.copy(showLocationConfirmation = false)
                    },
                    onDismissLocationConfirmation = {
                        dismissed = true
                        state = state.copy(showLocationConfirmation = false)
                    }
                )
            }
        }
        composeRule.onNodeWithTag("status-diagnostics-export-confirm").assertIsDisplayed()
        composeRule.onNodeWithText(
            "此诊断包将包含最近 24 小时的原始位置记录，可能暴露精确行程。"
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("status-diagnostics-export-confirm-cancel").performClick()
        composeRule.waitForIdle()
        assertTrue(dismissed)
        assertFalse(confirmed)
        composeRule.onNodeWithTag("status-diagnostics-export-confirm").assertDoesNotExist()

        composeRule.runOnIdle {
            state = state.copy(showLocationConfirmation = true)
        }
        composeRule.onNodeWithTag("status-diagnostics-export-confirm-accept").performClick()
        composeRule.waitForIdle()
        assertTrue(confirmed)
        composeRule.onNodeWithTag("status-diagnostics-export-confirm").assertDoesNotExist()
    }

    private fun newRepository(
        repositoryContext: Context,
        db: AppDatabase,
        logs: StructuredLogRepository,
        redactor: DiagnosticRedactor,
        crashStore: CrashTraceStore? = null,
        appVersion: DiagnosticAppVersion = DiagnosticAppVersion("9.9.9-q05", 909L),
        runtimeState: ForegroundLocationRuntimeState = ForegroundLocationRuntimeState(),
        nowMillis: Long = EXPORT_NOW
    ): DiagnosticExportRepository {
        val suffix = "${nowMillis}_${System.nanoTime()}"
        val tracking = newTrackingStore(repositoryContext, "q05-repo-$suffix")
        val probe = ConnectionProbeStore(
            repositoryContext.getSharedPreferences(
                "pim_probe_q05_$suffix",
                Context.MODE_PRIVATE
            ),
            Json { ignoreUnknownKeys = true }
        )
        return DiagnosticExportRepository(
            context = repositoryContext,
            db = db,
            structuredLogRepository = logs,
            trackingSettingsStore = tracking,
            redactor = redactor,
            connectionProbeStore = probe,
            permissionSnapshot = {
                PermissionStatusSnapshot(
                    notificationGranted = false,
                    preciseLocationGranted = false,
                    backgroundLocationGranted = false,
                    usageAccessGranted = false,
                    activityRecognitionGranted = false,
                    batteryOptimizationGranted = false
                )
            },
            serviceRunning = { false },
            dispatcher = Dispatchers.IO,
            nowMillis = { nowMillis },
            availableBytes = { Long.MAX_VALUE / 4 },
            runtimeSnapshot = { runtimeState },
            crashTraceStore = crashStore,
            appVersionSnapshot = { appVersion }
        )
    }

    private fun installedAppVersion(): DiagnosticAppVersion {
        val packageInfo = context.packageManager.getPackageInfo(context.packageName, 0)
        val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            packageInfo.longVersionCode
        } else {
            @Suppress("DEPRECATION")
            packageInfo.versionCode.toLong()
        }
        return DiagnosticAppVersion(packageInfo.versionName ?: "unknown", versionCode)
    }

    private fun newTrackingStore(context: Context, name: String): TrackingSettingsStore {
        val store = TrackingSettingsStore(
            context.getSharedPreferences("pim_tracking_$name", Context.MODE_PRIVATE)
        )
        store.write(TrackingSettings.defaults())
        return store
    }

    private fun openDatabase(): AppDatabase =
        Room.inMemoryDatabaseBuilder(context, AppDatabase::class.java)
            .allowMainThreadQueries()
            .build()

    private fun isolatedRoot(): File =
        File(context.cacheDir, "q05-diagnostic-acceptance-${System.nanoTime()}")
            .apply { mkdirs() }

    private class IsolatedFilesContext(
        base: Context,
        private val root: File
    ) : ContextWrapper(base) {
        override fun getFilesDir(): File = File(root, "files").apply { mkdirs() }
    }

    private fun File.deleteOwnedTree() {
        if (!exists()) return
        val canonical = canonicalFile
        val cacheRoot = context.cacheDir.canonicalFile
        check(canonical.path.startsWith(cacheRoot.path + File.separator))
        deleteRecursively()
    }

    private fun ZipFile.entryNames(): Set<String> =
        entries().asSequence().map { it.name }.toSet()

    private fun ZipFile.readEntry(name: String): String? {
        val entry = getEntry(name) ?: return null
        return getInputStream(entry).reader(Charsets.UTF_8).readText()
    }

    companion object {
        private const val EXPORT_NOW = 1_900_200_000_000L
        private const val BEARER_MARKER = "Q05SYNTHETICBEARER7f3e"
        private const val COOKIE_MARKER = "Q05SYNTHETICCOOKIE52d1"
        private const val API_KEY_MARKER = "Q05SYNTHETICAPIKEY31c9"
        private const val JWT_MARKER = "Q05SYNTHETICJWT9b2d"
        private const val AUTHORIZATION_MARKER = "Q05SYNTHETICAUTH8e4a"
        private const val ACCESS_MARKER = "Q05SYNTHETICTOKEN6c1f"
        private const val PASSWORD_MARKER = "Q05SYNTHETICPASSWORD4a7d"
        private val SECRET_MARKERS = listOf(
            BEARER_MARKER,
            COOKIE_MARKER,
            API_KEY_MARKER,
            JWT_MARKER,
            AUTHORIZATION_MARKER,
            ACCESS_MARKER,
            PASSWORD_MARKER
        )
    }
}
