package com.pim.app.notes

import android.content.Context
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.Text
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.StateRestorationTester
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.pim.app.recording.RecordingPermissions
import com.pim.app.recording.RecordingPhase
import com.pim.app.recording.RecordingSession
import com.pim.app.recording.RecordingState
import com.pim.app.ui.theme.PimTheme
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class NoteWorkspaceA08Test {
    @get:Rule val compose = createComposeRule()

    @Before fun clearWorkspacePreferences() = clearDefaultWorkspacePreferencesFile()

    @After fun restoreWorkspacePreferences() = clearDefaultWorkspacePreferencesFile()

    @Test fun wideWorkspaceShowsListAndEditorAndSelectionChangesTheEditor() {
        val first = note("第一讲 · 样本")
        val second = note("第二讲 · 推断")
        var selected by mutableStateOf<String?>(null)
        setWorkspace(first, second, { selected }, onOpen = { selected = it })

        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("notes-library").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-empty").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("notes-top-more").assertIsDisplayed()

        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-${first.id}"))
        compose.onNodeWithTag("note-open-${first.id}").performClick()
        compose.runOnIdle { assertEquals(first.id, selected) }
        compose.onNodeWithTag("note-open-${first.id}").assertIsSelected()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(first.title, substring = true)
        compose.onNodeWithTag("note-workspace-empty").assertDoesNotExist()

        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-${second.id}"))
        compose.onNodeWithTag("note-open-${second.id}").performClick()
        compose.runOnIdle { assertEquals(second.id, selected) }
        compose.onNodeWithTag("note-open-${second.id}").assertIsSelected()
        compose.onNodeWithTag("note-open-${first.id}").assertIsNotSelected()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(second.title, substring = true)
    }

    @Test fun collapseKeepsEditorAndExpandRestoresTheList() {
        val first = note("折叠后仍可编辑")
        var selected by mutableStateOf<String?>(first.id)
        val preferences = store("a08_collapse")
        val restored = StateRestorationTester(compose)
        restored.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(first, null, selected, preferences, onOpen = { selected = it })
                }
            }
        }

        compose.onNodeWithTag("note-workspace-list-collapse").performClick()
        compose.onNodeWithTag("note-workspace-list").assertDoesNotExist()
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(first.title, substring = true)
        assertTrue(preferences.load().listCollapsed)

        restored.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()

        compose.onNodeWithTag("note-workspace-list-expand").performClick()
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-collapsed").assertDoesNotExist()
        assertTrue(!preferences.load().listCollapsed)
    }

    @Test fun dividerDragChangesListWidthAndPersistsAcrossRecreation() {
        val first = note("可调栏宽")
        var selected by mutableStateOf<String?>(first.id)
        val preferences = store("a08_divider")
        val restored = StateRestorationTester(compose)
        restored.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(first, null, selected, preferences, onOpen = { selected = it })
                }
            }
        }

        val before = compose.onNodeWithTag("note-workspace-list").fetchSemanticsNode().boundsInRoot.width
        val divider = compose.onNodeWithTag("note-workspace-divider").fetchSemanticsNode().boundsInRoot
        compose.onNodeWithTag("note-workspace-divider").performTouchInput {
            down(center)
            moveBy(Offset(divider.width + 40f, 0f), 50)
            moveBy(Offset(120f, 0f), 200)
            up()
        }
        compose.waitForIdle()
        val stored = preferences.load().listFraction
        assertTrue("drag right must increase the persisted list fraction", stored > NOTE_WORKSPACE_DEFAULT_FRACTION)
        val after = compose.onNodeWithTag("note-workspace-list").fetchSemanticsNode().boundsInRoot.width
        assertTrue("list pane must widen after dragging the divider", after > before)

        restored.emulateSavedInstanceStateRestore()
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        val restoredWidth = compose.onNodeWithTag("note-workspace-list").fetchSemanticsNode().boundsInRoot.width
        assertEquals(after, restoredWidth, 2f)
        assertEquals(stored, preferences.load().listFraction, 0.001f)
    }

    @Test fun workspacePreferenceIsScopedToTheCurrentAccountAndServer() {
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val preferences = context.getSharedPreferences("a08_scope", Context.MODE_PRIVATE).also {
            it.edit().clear().commit()
        }
        val first = NoteWorkspacePreferenceStore(preferences, "owner-a:server-one")
        val second = NoteWorkspacePreferenceStore(preferences, "owner-a:server-two")

        first.save(NoteWorkspacePreference(listFraction = 0.41f, listCollapsed = true))

        assertEquals(0.41f, first.load().listFraction, 0.001f)
        assertTrue(first.load().listCollapsed)
        assertEquals(NOTE_WORKSPACE_DEFAULT_FRACTION, second.load().listFraction, 0.001f)
        assertTrue(!second.load().listCollapsed)
    }

    @Test fun switchingWorkspaceScopeReloadsInsteadOfCarryingTheOldLayout() {
        val first = note("作用域切换")
        var selected by mutableStateOf<String?>(first.id)
        val accountA = store("a08_scope_switch_a").apply {
            save(NoteWorkspacePreference(listCollapsed = true))
        }
        val accountB = store("a08_scope_switch_b")
        var active by mutableStateOf(accountA)
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(first, null, selected, active, onOpen = { selected = it })
                }
            }
        }

        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()

        compose.runOnIdle { active = accountB }
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-collapsed").assertDoesNotExist()
    }

    @Test fun desktopSelectionSurvivesWindowWidthRoundTripAndCompactFallsBackToSinglePane() {
        val first = note("窗口尺寸变化")
        var selected by mutableStateOf<String?>(first.id)
        var wide by mutableStateOf(true)
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = wide) {
                    workspaceContent(first, null, selected, null) { selected = it }
                }
            }
        }

        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-list-collapse").performClick()
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()

        compose.runOnIdle { wide = false }
        compose.onNodeWithTag("note-workspace-list").assertDoesNotExist()
        compose.onNodeWithTag("note-workspace-collapsed").assertDoesNotExist()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(first.title, substring = true)

        compose.runOnIdle { wide = true }
        compose.onNodeWithTag("note-workspace-collapsed").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-list-expand").performClick()
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
    }

    @Test fun searchFiltersTheListWithoutDroppingTheCurrentEditor() {
        val first = note("统计学课堂")
        val second = note("产品复盘")
        var selected by mutableStateOf<String?>(first.id)
        setWorkspace(first, second, { selected }, onOpen = { selected = it })

        compose.onNodeWithTag("notes-search").performTextInput("复盘")
        compose.onNodeWithTag("note-open-${second.id}").assertIsDisplayed()
        compose.onNodeWithTag("note-open-${first.id}").assertDoesNotExist()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(first.title, substring = true)
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()

        compose.onNodeWithTag("notes-search").performTextReplacement("不存在")
        compose.onNodeWithText("没有匹配的本机笔记").assertExists()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
    }

    @Test fun offlineCloudProblemStillAllowsOpeningAndEditingALocalNote() {
        val local = note("离线仍可编辑")
        var selected by mutableStateOf<String?>(null)
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(
                        local, null, selected, null,
                        cloudNotes = CloudNotesState(
                            loaded = true,
                            problem = "当前离线，云端笔记暂不可用",
                        ),
                        onOpen = { selected = it },
                    )
                }
            }
        }

        compose.onNodeWithText("当前离线，云端笔记暂不可用").assertExists()
        compose.onNodeWithTag("notes-library").performScrollToNode(hasTestTag("note-open-${local.id}"))
        compose.onNodeWithTag("note-open-${local.id}").performClick()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(local.title, substring = true)
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
    }

    @Test fun loadFailureRetryIsInPlaceAndEmptyLibraryStillShowsTheEditorRegion() {
        var retries = 0
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    NoteWorkspace(
                        preference = NoteWorkspacePreference(),
                        onPreferenceChange = {},
                        onPreferencePersist = {},
                        hasSelection = false,
                        onCreate = {},
                        list = { modifier, embedded, collapse ->
                            NoteLibraryScreen(
                                state = NotesState(loaded = false, loadFailed = true),
                                selectedId = null,
                                recording = RecordingState(),
                                busy = false,
                                onCreate = {},
                                onOpen = {},
                                onExit = null,
                                modifier = modifier,
                                embedded = embedded,
                                onCollapse = collapse,
                                onRetryLoad = { retries++ },
                            )
                        },
                        materials = { modifier -> NoteMaterialsRail(note("材料"), emptyList(), {}, {}, {}, modifier) },
                        editor = { modifier, _, _ -> Text("unexpected editor", modifier) },
                        emptyEditor = { modifier -> NoteWorkspaceEmptyEditor({}, modifier) },
                    )
                }
            }
        }

        compose.onNodeWithTag("notes-retry-load").assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(1, retries) }
        compose.onNodeWithTag("note-workspace-empty").assertIsDisplayed()
    }

    @Test fun loadingAndEmptyLibraryStatesKeepTheEmptyEditorRegion() {
        var loaded by mutableStateOf(false)
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    NoteWorkspace(
                        preference = NoteWorkspacePreference(),
                        onPreferenceChange = {},
                        onPreferencePersist = {},
                        hasSelection = false,
                        onCreate = {},
                        list = { modifier, embedded, collapse ->
                            NoteLibraryScreen(
                                state = NotesState(loaded = loaded),
                                selectedId = null,
                                recording = RecordingState(),
                                busy = false,
                                onCreate = {},
                                onOpen = {},
                                onExit = null,
                                modifier = modifier,
                                embedded = embedded,
                                onCollapse = collapse,
                            )
                        },
                        materials = { modifier -> NoteMaterialsRail(note("材料"), emptyList(), {}, {}, {}, modifier) },
                        editor = { modifier, _, _ -> Text("unexpected editor", modifier) },
                        emptyEditor = { modifier -> NoteWorkspaceEmptyEditor({}, modifier) },
                    )
                }
            }
        }

        compose.onNodeWithTag("notes-loading").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-empty").assertIsDisplayed()
        compose.runOnIdle { loaded = true }
        compose.onNodeWithTag("notes-loading").assertDoesNotExist()
        compose.onNodeWithText("从一页空白开始").assertExists()
        compose.onNodeWithTag("note-workspace-empty").assertIsDisplayed()
    }

    @Test fun compactEditorKeepsMaterialsReachableThroughTheDocumentMenu() {
        val first = note("材料入口")
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = false) {
                    workspaceContent(first, null, first.id, null, onOpen = {})
                }
            }
        }

        compose.onNodeWithTag("note-workspace-list").assertDoesNotExist()
        compose.onNodeWithTag("note-materials-rail").assertDoesNotExist()
        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-material-versions").assertIsDisplayed().performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("material-version-sheet").fetchSemanticsNodes().isNotEmpty()
        }
    }

    @Test fun compactMaterialsEntryKeepsTheSameEditorAndSelection() {
        val first = note("窄屏材料侧栏")
        var selected by mutableStateOf<String?>(first.id)
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = false) {
                    workspaceContent(first, null, selected, null, onOpen = { selected = it })
                }
            }
        }

        compose.onNodeWithTag("note-material-status", useUnmergedTree = true).assertDoesNotExist()
        compose.onNodeWithContentDescription("更多文档操作").performClick()
        compose.onNodeWithTag("note-material-versions").performClick()
        compose.waitUntil(5_000) {
            compose.onAllNodesWithTag("material-version-sheet").fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText("还没有固定版本，点击右上角“结束”后准备。").assertExists()
        compose.runOnIdle { assertEquals(first.id, selected) }
    }

    @Test fun wideEditorShowsMaterialsRailOnlyWhenTheEditorPaneCanAffordIt() {
        val first = note("材料侧栏")
        var selected by mutableStateOf<String?>(first.id)
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(first, null, selected, null, onOpen = { selected = it })
                }
            }
        }
        compose.onNodeWithTag("note-workspace-materials-tab").performClick()
        compose.onNodeWithTag("note-materials-rail").assertExists()
        compose.onNodeWithTag("notes-library").assertDoesNotExist()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(first.title, substring = true)

        compose.onNodeWithTag("note-workspace-notes-tab").performClick()
        compose.onNodeWithTag("notes-library").assertExists()
        compose.onNodeWithTag("note-materials-rail").assertDoesNotExist()

        compose.onNodeWithTag("note-workspace-list-collapse").performClick()
        compose.onNodeWithTag("note-workspace-collapsed").assertExists()
        compose.onNodeWithTag("note-workspace-collapsed-materials").performClick()
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("note-materials-rail").assertExists()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(first.title, substring = true)
    }

    @Test fun materialsSidebarKeepsItsWidthAndTheEditorRemainsEditable() {
        val first = note("侧栏宽度与编辑")
        var selected by mutableStateOf<String?>(first.id)
        var edits = 0
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    var documents by remember { mutableStateOf(state(first)) }
                    NativeNotesScreen(
                        state = documents,
                        selectedId = selected,
                        recording = RecordingState(),
                        busy = false,
                        message = null,
                        playing = null,
                        recordingPermissions = RecordingPermissions(),
                        materials = NoteMaterialsState(loaded = true),
                        onCreate = {},
                        onOpen = { selected = it },
                        readDocument = { documents.documents[it] },
                        onProblem = {},
                        onChange = { id, update ->
                            edits++
                            documents = documents.copy(
                                documents = documents.documents + (id to update(documents.documents.getValue(id))),
                            )
                        },
                        onRetry = {},
                        photoFile = { _, _ -> java.io.File("/dev/null") },
                        onInsertPhoto = { _, _, _ -> },
                        onRecord = {},
                        onPauseResume = {},
                        onFinish = {},
                        onPlay = { _, _ -> },
                        onExport = {},
                        onRetryMaterial = {},
                        onExportMaterial = {},
                        onRequestRecordingPermissions = {},
                        onOpenRecordingSettings = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("note-workspace-materials-tab").performClick()
        compose.onNodeWithTag("note-materials-rail").assertIsDisplayed()
        val (sidebarWidth, editorWidth) = compose.runOnIdle {
            compose.onNodeWithTag("note-workspace-list").fetchSemanticsNode().boundsInRoot.width to
                compose.onNodeWithTag("note-workspace-editor").fetchSemanticsNode().boundsInRoot.width
        }
        assertTrue("materials sidebar must keep a usable width", sidebarWidth > 0f)
        assertTrue("materials sidebar must leave the editor usable", editorWidth > sidebarWidth)
        compose.onNodeWithTag("note-title", useUnmergedTree = true).performTextReplacement("侧栏打开时仍可编辑")
        compose.waitUntil(5_000) { edits > 0 }
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
    }

    @Test fun materialsRailJumpsToTheReferencedPhotoWithoutReplacingTheSelection() {
        val base = note("材料跳转")
        val photo = buildJsonObject {
            put("id", newNoteId())
            put("kind", "photo")
            put("assetId", newNoteId())
        }
        val first = base.withBlocks(listOf(markdownBlock("第一段"), photo, markdownBlock("最后一段")))
        var selected by mutableStateOf<String?>(first.id)
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(first, null, selected, null, onOpen = { selected = it })
                }
            }
        }

        compose.onNodeWithTag("note-workspace-materials-tab").performClick()
        compose.onNodeWithTag("note-materials-rail").assertIsDisplayed()
        compose.onNodeWithText("照片 1").performClick()
        compose.runOnIdle { assertEquals(first.id, selected) }
        compose.onNodeWithTag("note-workspace-materials-tab").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithTag("note-document").assertIsDisplayed()
    }

    @Test fun permissionAndSaveFailureRemainActionableNextToTheLiveEditor() {
        val first = note("权限与保存失败")
        var saveRetries = 0
        var settings = 0
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(
                        first, null, first.id, null,
                        stateOverride = state(first).copy(
                            errors = setOf(first.id),
                            saveProblems = mapOf(first.id to "磁盘已满"),
                        ),
                        permissions = RecordingPermissions(microphoneGranted = false),
                        onRetrySave = { saveRetries++ },
                        onSettings = { settings++ },
                        onOpen = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
        compose.onNodeWithTag("note-workspace-editor").assertIsDisplayed()
        compose.onNodeWithText("重试本地保存").performClick()
        compose.runOnIdle { assertEquals(1, saveRetries) }
        compose.onNodeWithTag("recording-permission-microphone-settings").performClick()
        compose.runOnIdle { assertEquals(1, settings) }
    }

    @Test fun anotherRecordingNotesConflictDoesNotReplaceTheSelectedDocument() {
        val selectedNote = note("当前编辑")
        val recordingNote = note("其他录音")
        val session = RecordingSession(
            id = newNoteId(),
            createdAtMillis = 1,
            phase = RecordingPhase.Recording,
            noteId = recordingNote.id,
        )
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(
                        selectedNote, recordingNote, selectedNote.id, null,
                        recording = RecordingState(session = session),
                        onOpen = {},
                    )
                }
            }
        }

        compose.onNodeWithTag("note-start-recording").assertTextContains("其他录音", substring = true)
        compose.onNodeWithTag("note-start-recording").performClick()
        compose.onNodeWithTag("recording-conflict-open").assertIsDisplayed()
        compose.onNodeWithTag("recording-conflict-continue").performClick()
        compose.onNodeWithTag("note-title", useUnmergedTree = true)
            .assertTextContains(selectedNote.title, substring = true)
        compose.onNodeWithTag("note-workspace-list").assertIsDisplayed()
    }

    private fun note(title: String): NoteDocument = NoteDocument.create()
        .withTitle(title)
        .withBlocks(listOf(markdownBlock("$title 的正文，保存在本机。")))

    private fun state(vararg documents: NoteDocument) = NotesState(
        loaded = true,
        entries = documents.map { NoteEntry(it.id, it.title) },
        documents = documents.associateBy { it.id },
        savedRevisions = documents.associate { it.id to it.revision },
    )

    private fun setWorkspace(
        first: NoteDocument,
        second: NoteDocument?,
        selected: () -> String?,
        preferences: NoteWorkspacePreferenceStore? = null,
        onOpen: (String?) -> Unit = {},
    ) {
        compose.setContent {
            PimTheme {
                WorkspaceHost(wide = true) {
                    workspaceContent(first, second, selected(), preferences, onOpen = onOpen)
                }
            }
        }
    }

    @Composable
    private fun WorkspaceHost(wide: Boolean, content: @Composable () -> Unit) {
        val base = LocalDensity.current
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val targetWidth = if (wide) 1280f else 360f
            CompositionLocalProvider(
                LocalDensity provides Density(
                    density = base.density * (maxWidth.value / targetWidth),
                    fontScale = base.fontScale,
                ),
            ) {
                Box(Modifier.fillMaxSize()) { content() }
            }
        }
    }

    @Composable
    private fun workspaceContent(
        first: NoteDocument,
        second: NoteDocument?,
        selected: String?,
        preferences: NoteWorkspacePreferenceStore?,
        stateOverride: NotesState? = null,
        permissions: RecordingPermissions = RecordingPermissions(),
        recording: RecordingState = RecordingState(),
        cloudNotes: CloudNotesState = CloudNotesState(),
        onRetrySave: () -> Unit = {},
        onSettings: () -> Unit = {},
        onOpen: (String?) -> Unit,
    ) {
        val notes = stateOverride ?: state(*listOfNotNull(first, second).toTypedArray())
        NativeNotesScreen(
            state = notes,
            selectedId = selected,
            recording = recording,
            busy = false,
            message = null,
            playing = null,
            recordingPermissions = permissions,
            materials = NoteMaterialsState(loaded = true),
            onCreate = {},
            onOpen = onOpen,
            readDocument = { notes.documents[it] },
            onProblem = {},
            onChange = { _, _ -> },
            onRetry = { onRetrySave() },
            photoFile = { _, _ -> java.io.File("/dev/null") },
            onInsertPhoto = { _, _, _ -> },
            onRecord = {},
            onPauseResume = {},
            onFinish = {},
            onPlay = { _, _ -> },
            onExport = {},
            onRetryMaterial = {},
            onExportMaterial = {},
            onRequestRecordingPermissions = {},
            onOpenRecordingSettings = { onSettings() },
            cloudNotes = cloudNotes,
            workspacePreferenceStore = preferences,
        )
    }

    private fun store(name: String) = NoteWorkspacePreferenceStore(
        InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences(name, Context.MODE_PRIVATE).also {
            it.edit().clear().commit()
        },
    )

    private fun clearDefaultWorkspacePreferencesFile() {
        InstrumentationRegistry.getInstrumentation().targetContext
            .getSharedPreferences(NoteWorkspacePreferenceStore.PREFERENCES, Context.MODE_PRIVATE)
            .edit().clear().commit()
    }
}
