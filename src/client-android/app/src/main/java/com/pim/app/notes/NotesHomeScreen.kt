package com.pim.app.notes

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.material3.*
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Modifier
import androidx.compose.ui.Alignment
import androidx.compose.ui.platform.LocalContext
import androidx.hilt.navigation.compose.hiltViewModel
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.status.NetworkAvailability
import kotlinx.coroutines.launch

@Composable
fun NotesHomeScreen(modifier: Modifier = Modifier, model: NotesViewModel = hiltViewModel()) {
    val context = LocalContext.current
    val notes by model.notes.state.collectAsStateWithLifecycle()
    val cloudNotes by model.cloudNotesState.collectAsStateWithLifecycle()
    val noteSearch by model.noteSearchState.collectAsStateWithLifecycle()
    val openSearchEditor = rememberLauncherForActivityResult(ActivityResultContracts.StartActivityForResult()) {
        model.refreshNoteSearchAfterReading()
    }
    val recordings by model.recordings.state.collectAsStateWithLifecycle()
    val busy by model.busy.collectAsStateWithLifecycle()
    val uploads by model.uploads.state.collectAsStateWithLifecycle()
    val network by model.networkAvailability.collectAsStateWithLifecycle(
        NetworkAvailability.Restricted,
    )
    val autoSubmitAuthorization by model.uploads.autoSubmitAuthorization.collectAsStateWithLifecycle()
    val asr by model.asr.state.collectAsStateWithLifecycle()
    val artifacts by model.artifacts.state.collectAsStateWithLifecycle()
    val processing by model.processing.state.collectAsStateWithLifecycle()
    val artifactEntry by model.artifactEntry.collectAsStateWithLifecycle()
    val artifactConsentDone by model.artifactConsentDone.collectAsStateWithLifecycle()
    val artifactStarting by model.artifactStarting.collectAsStateWithLifecycle()
    val artifactKind by model.artifactKind.collectAsStateWithLifecycle()
    val artifactPendingSelections by model.artifactPendingSelections.collectAsStateWithLifecycle()
    val artifactViews by model.artifactViews.collectAsStateWithLifecycle()
    val artifactContentViews by model.artifactContentViews.collectAsStateWithLifecycle()
    val taskSuggestions by model.taskSuggestions.state.collectAsStateWithLifecycle()
    val legacyMigration by model.legacyQuickNoteMigrationState.collectAsStateWithLifecycle()
    val legacyMigrationActions = remember(model, context) {
        legacyQuickNoteMigrationActions(model) { id ->
            context.startActivity(NativeNotesActivity.intent(context, id, true))
        }
    }
    val target = rememberUploadTarget(model.uploads)
    var cloudNotesBinding by remember(model) { mutableStateOf(target?.binding) }
    LaunchedEffect(model, target?.binding) {
        if (cloudNotesBinding != target?.binding) {
            cloudNotesBinding = target?.binding
            model.refreshCloudNotes()
        }
    }
    val visibleNotes = remember(notes, target?.binding) { notes.visibleTo(target?.binding) }
    var showAsr by remember { mutableStateOf(false) }
    var showOrganizationLibrary by rememberSaveable { mutableStateOf(false) }
    var launchingNote by remember { mutableStateOf(false) }
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                launchingNote = false
                model.finishLibraryLaunch()
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    val asrActions = remember(model) {
        NoteAsrActions(
            refresh = model::refreshAsr,
            refreshTask = model::refreshAsrTask,
            loadSegments = model::loadAsrSegments,
            stop = model::stopAsr,
            retry = model::retryAsr,
            start = model::startAsr,
            replayStart = model::replayAsrStart,
            replayRetry = model::replayAsrRetry,
            openDerived = { versionId, noteId, asrTaskId ->
                model.openArtifacts(versionId, noteId, asrTaskId, "")
            },
        )
    }
    val message by model.message.collectAsStateWithLifecycle()
    val snackbar = remember { SnackbarHostState() }
    LaunchedEffect(message) { message?.let { snackbar.showSnackbar(it, withDismissAction = true); model.dismissMessage(it) } }
    Surface(modifier) {
      Box(Modifier.fillMaxSize()) {
        NoteLibraryScreen(visibleNotes, null, recordings, busy,
            onCreate = {
                if (!launchingNote) {
                    model.createForLibraryLaunch()?.let { id ->
                        launchingNote = true
                        try { context.startActivity(NativeNotesActivity.intent(context, id, true)) }
                        catch (_: Exception) {
                            launchingNote = false
                            model.finishLibraryLaunch()
                            model.tell("无法打开笔记编辑页，笔记已保存在本机")
                        }
                    }
                }
            },
            onOpen = { id -> if (id != null) context.startActivity(NativeNotesActivity.intent(context, id, true)) },
            onExit = null, uploads = uploads, currentTarget = target, autoSubmitAuthorization = autoSubmitAuthorization,
            deviceOffline = network == NetworkAvailability.Unavailable,
            onEnableAutoSubmit = model::enableAutoSubmit, onRevokeAutoSubmit = model::revokeAutoSubmit,
            onResumeUpload = model::resumeUpload, onPauseUpload = model::pauseUpload,
            asr = asr, artifacts = artifacts, processing = processing,
            onRefreshProcessing = model::refreshProcessing,
            asrTaskCount = asr.tasks.size, onAsr = { showAsr = true },
            onLegacyQuickNotes = legacyMigrationActions.open,
            onReloadUploads = model::retryUploadsLoad,
            cloudNotes = cloudNotes, onRefreshCloudNotes = model::refreshCloudNotes,
            onOpenCloudNote = { id -> model.openCloudNote(id) { restoredId ->
                context.startActivity(NativeNotesActivity.intent(context, restoredId, true))
            } },
            onRetryLoad = model::retryLibraryLoad, onRetryReadNote = model::retryReadNote,
            onRefreshNotes = model::refreshLibrary,
            onOpenOrganizationLibrary = { showOrganizationLibrary = true },
            noteSearch = noteSearch,
            onOpenNoteSearch = model::openNoteSearch,
            onCloseNoteSearch = model::closeNoteSearch,
            onSearchNotes = model::searchNotes,
            onNoteSearchLoadMore = model::loadMoreNoteSearch,
            onRetryNoteSearch = model::retryNoteSearch,
            onNoteSearchReturnFocus = model::consumeNoteSearchReturnFocus,
            onOpenNoteSearchResult = { hit ->
                model.openNoteSearchResult(hit) { target ->
                    openSearchEditor.launch(
                        NativeNotesActivity.intent(
                            context,
                            target.noteId,
                            true,
                            searchQuery = target.query,
                            searchField = target.field,
                            searchIndex = target.index,
                        ),
                    )
                }
            })
        if (showOrganizationLibrary) {
            NoteOrganizationDialog(
                repository = model.noteOrganization,
                onDismiss = { showOrganizationLibrary = false },
                onMarkersChanged = model::refreshCloudNotes,
                onOpenNote = { noteId ->
                    model.openOrganizationNote(noteId) { readyId ->
                        context.startActivity(NativeNotesActivity.intent(context, readyId, true))
                    }
                },
            )
        }
        SnackbarHost(snackbar, Modifier.align(Alignment.BottomCenter).padding(com.pim.app.ui.theme.PimTheme.dimensions.spaceLarge)
            .padding(bottom = com.pim.app.ui.theme.PimTheme.dimensions.noteDockClearance))
        if (showAsr) NoteAsrSurface(
            state = asr,
            currentTarget = target,
            initialVersionId = null,
            onOpenTask = { task ->
                context.startActivity(
                    NativeNotesActivity.intent(
                        context,
                        task.noteId,
                        fromLibrary = true,
                        initialAsr = true,
                        initialAsrTaskId = task.taskId,
                    ),
                )
            },
            onDismiss = { showAsr = false },
            actions = asrActions,
        )
        artifactEntry?.let { entry ->
            NoteArtifactOverlay(
                state = artifacts,
                entry = entry,
                consentDone = artifactConsentDone,
                starting = artifactStarting,
                selectedKind = artifactKind,
                pendingSelections = artifactPendingSelections,
                viewedCandidates = artifactViews,
                contentViews = artifactContentViews,
                suggestionsState = taskSuggestions,
                entryActions = noteArtifactEntryActions(model),
                screenActions = noteArtifactScreenActions(model),
                suggestionActions = noteTaskSuggestionsActions(model),
            )
        }
        if (legacyMigration.visible) LegacyQuickNoteMigrationScreen(
            state = legacyMigration,
            onRefresh = legacyMigrationActions.refresh,
            onPage = legacyMigrationActions.page,
            onSelect = legacyMigrationActions.select,
            onConfirm = legacyMigrationActions.confirm,
            onRevoke = legacyMigrationActions.revoke,
            onDismissPreview = legacyMigrationActions.dismissPreview,
            onOpenNote = legacyMigrationActions.openNote,
            onClose = legacyMigrationActions.close,
        )
      }
    }
}

@Composable
internal fun rememberUploadTarget(repository: NoteUploadRepository): NoteUploadTarget? {
    val lifecycle = androidx.compose.ui.platform.LocalLifecycleOwner.current.lifecycle
    val scope = rememberCoroutineScope()
    var target by remember(repository) { mutableStateOf(repository.target()) }
    LaunchedEffect(repository) {
        repository.sessionIdentityChanges.collect { target = repository.target() }
    }
    DisposableEffect(lifecycle, repository) {
        val observer = androidx.lifecycle.LifecycleEventObserver { _, event ->
            if (event == androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
                target = repository.target()
                scope.launch { repository.resumeAutoSubmits() }
            }
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return target
}
