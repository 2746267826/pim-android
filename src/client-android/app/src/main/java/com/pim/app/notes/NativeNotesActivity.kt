package com.pim.app.notes

import android.app.Activity
import android.content.ClipData
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.DocumentsContract
import android.provider.Settings
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.activity.viewModels
import androidx.compose.runtime.getValue
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.pim.app.files.PimBodyPhotoLoader
import com.pim.app.notifications.NotificationForegroundRouter
import com.pim.app.recording.*
import com.pim.app.status.NetworkAvailability
import com.pim.app.ui.theme.AppearancePreference
import com.pim.app.ui.theme.PimAppTheme
import dagger.hilt.android.AndroidEntryPoint
import java.io.File
import java.lang.ref.WeakReference
import javax.inject.Inject
import java.util.UUID
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job

@AndroidEntryPoint
class NativeNotesActivity : ComponentActivity() {
    internal val model: NotesViewModel by viewModels()
    private var uploadHistoryRequestCount by mutableStateOf(0)

    @Inject
    lateinit var appearancePreference: AppearancePreference

    @Inject
    internal lateinit var bodyPhotoLoader: PimBodyPhotoLoader

    @Inject
    lateinit var notificationForegroundRouter: NotificationForegroundRouter

    private val workspacePreferenceStore by lazy { NoteWorkspacePreferenceStore.at(this) }
    private val workspaceDeviceId: String by lazy {
        Settings.Secure.getString(contentResolver, Settings.Secure.ANDROID_ID)
            ?.takeIf(String::isNotBlank)
            ?: packageName
    }

    private val recordingRequests = RecordingRequestGate()
    private var restoredPermissionWait = false
    private var recordingPermissions by mutableStateOf(RecordingPermissions())
    private var storageNotice by mutableStateOf<RecordingStorageNotice?>(null)
    private var storageNoticeNoteId by mutableStateOf<String?>(null)
    private var exportSnapshot: NoteDocument? = null
    private var inkExportSnapshot: NoteDocument? = null
    private var inkExportBlockId: String? = null
    private var inkExportPersistedNoteId: String? = null
    private var inkExportPersistedBlockId: String? = null
    private var inkExportPersistedRevision: Long? = null
    private var cameraUri: Uri? = null
    private var syncedPlaybackJob: Job? = null
    private var localPlaybackUse: AutoCloseable? = null
    private var playbackMediaSession: RecordingPlaybackMediaSession? = null
    private val recordingPlayback = RecordingPlaybackController(
        transportFactory = { listener -> MediaPlayerRecordingPlaybackTransport(listener) },
    )

    private val permissions = registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        refreshRecordingPermissions()
        when (
            RecordingPermissionResultPolicy.decide(
                result = result,
                hasPendingRequest = recordingRequests.pending() != null,
                permissions = recordingPermissions,
            )
        ) {
            RecordingPermissionResultDecision.Ignore -> Unit
            RecordingPermissionResultDecision.Reject -> {
                recordingRequests.cancel()
                model.tell(recordingPermissions.message)
            }
            RecordingPermissionResultDecision.ContinueToDocument -> {
                if (recordingRequests.onPermissionResult() != null) {
                    // Permission completion only moves the request to document confirmation.
                    // The user must tap the recording action again before the microphone opens.
                    attemptPendingRecording()
                }
            }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                launch {
                    model.selectedId.collect { noteId ->
                        notificationForegroundRouter.setActiveNote(this@NativeNotesActivity, noteId)
                    }
                }
                launch {
                    notificationForegroundRouter.noteUpdates.collect(
                        model::applyForegroundNotificationUpdate
                    )
                }
            }
        }
    }
    private val gallery = registerForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri == null) { model.cancelMaterial(); model.tell("已取消插入照片") }
        else model.importPhoto({ contentResolver.openInputStream(uri) ?: error("Cannot read photo") })
    }
    private val camera = registerForActivityResult(object : ActivityResultContracts.TakePicture() {
        override fun createIntent(context: Context, input: Uri): Intent = super.createIntent(context, input).apply {
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION)
            clipData = ClipData.newRawUri("camera-output", input)
        }
    }) { success ->
        val file = model.cameraToken()?.let(::cameraFile)
        val uri = cameraUri ?: file?.let { FileProvider.getUriForFile(this, "$packageName.note-camera", it) }
        uri?.let { revokeUriPermission(it, Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_GRANT_WRITE_URI_PERMISSION) }
        cameraUri = null
        if (success && file != null) model.importPhoto({ file.inputStream() }, onImported = { file.delete() })
        else {
            file?.delete(); model.cancelMaterial(); model.tell("拍照已取消，没有插入照片")
        }
    }
    private val export = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val snapshot = exportSnapshot
        exportSnapshot = null
        if (uri != null && snapshot != null) model.export(snapshot) { contentResolver.openOutputStream(uri, "wt") ?: error("Cannot write export") }
        else if (uri != null) model.tell("页面已重建，导出未开始；请重新导出（不会替换为另一份文档）")
    }
    private val exportInk = registerForActivityResult(ActivityResultContracts.CreateDocument("image/png")) { uri ->
        NativeNotesCallbackMarker.noteReceiving(this)
        val snapshot = inkExportSnapshot
        inkExportSnapshot = null
        inkExportBlockId = null
        inkExportPersistedNoteId = null
        inkExportPersistedBlockId = null
        inkExportPersistedRevision = null
        if (uri != null) {
            model.exportInkPngPrepared(
                open = { contentResolver.openOutputStream(uri, "wt") },
                fallback = snapshot,
                deleteCreated = { deleteCreatedDocument(uri) },
            )
        } else {
            model.clearPreparedInkExport()
        }
    }

    /**
     * Deletes a just-created picker document. Plain ContentResolver.delete is backed by the
     * provider's delete(), which system DocumentsProviders reject (final on Android 14), so
     * results go through DocumentsContract.deleteDocument and the result is checked. Returns
     * true only when the created document is confirmed gone.
     */
    private fun deleteCreatedDocument(uri: Uri): Boolean {
        val result = runCatching { DocumentsContract.deleteDocument(contentResolver, uri) }
            .onFailure { error -> android.util.Log.e("PimL11Delete", "deleteDocument failed: ${error.javaClass.simpleName}") }
        val deleted = result.getOrDefault(false)
        android.util.Log.i("PimL11Delete", "deleteDocument outcome=${if (deleted) "deleted" else "not-deleted"}")
        return deleted
    }
    private val exportMaterials = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val id = model.consumeMaterialExport()
        if (uri != null && id != null) model.exportMaterial(id) { contentResolver.openOutputStream(uri, "wt") ?: error("Cannot write material export") }
        else if (uri != null) model.tell("无法确认已保存材料，未导出；不会改用当前新稿，请重新选择材料")
    }
    private val exportAsrTask = registerForActivityResult(ActivityResultContracts.CreateDocument("application/zip")) { uri ->
        val taskId = model.consumeAsrExport()
        if (uri != null && taskId != null) {
            model.exportAsrTask(taskId) { contentResolver.openOutputStream(uri, "wt") ?: error("Cannot write ASR export") }
        } else if (uri != null) {
            model.tell("无法确认固定转写任务，未导出；请重新打开原任务")
        }
    }
    private val importPackage = registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri == null) model.tell("已取消导入文档包")
        else model.importDocument(
            open = { contentResolver.openInputStream(uri) ?: error("Cannot read document package") },
            onImported = model::open,
        )
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        playbackMediaSession = RecordingPlaybackMediaSession(this, recordingPlayback)
        restorePreparedInkExport(savedInstanceState)
        restorePendingRecordingRequest(savedInstanceState)
        refreshRecordingPermissions()
        observeNotesForPendingRecording()
        if (intent.getBooleanExtra(OPEN_UPLOAD_HISTORY, false)) {
            uploadHistoryRequestCount++
            model.openUploadHistory()
        } else if (savedInstanceState == null) {
            openFromIntent(intent)
        }
        setContent {
            val notes by model.notes.state.collectAsStateWithLifecycle()
            val recording by model.recordings.state.collectAsStateWithLifecycle()
            val playback by recordingPlayback.state.collectAsStateWithLifecycle()
            LaunchedEffect(Unit) {
                recordingPlayback.state.collect { playbackMediaSession?.publish(it) }
            }
            val selected by model.selectedId.collectAsStateWithLifecycle()
            val searchTarget by model.searchTarget.collectAsStateWithLifecycle()
            val noteSearch by model.noteSearchState.collectAsStateWithLifecycle()
            val organization by model.organizationState.collectAsStateWithLifecycle()
            val noteBulk by model.noteBulkState.collectAsStateWithLifecycle()
            val message by model.message.collectAsStateWithLifecycle()
            val busy by model.busy.collectAsStateWithLifecycle()
            val materials by model.materials.state.collectAsStateWithLifecycle()
            val completion by model.completion.collectAsStateWithLifecycle()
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
            val appearance by appearancePreference.mode.collectAsStateWithLifecycle()
            val legacyMigrationActions = remember(model) {
                legacyQuickNoteMigrationActions(model, model::open)
            }
            val organizationActions = remember(model) {
                NoteOrganizationActions(
                    refresh = model::refreshOrganization,
                    refreshFavorites = model::refreshOrganizationFavorites,
                    setMarkers = model::setOrganizationMarkers,
                    openFolder = model::openOrganizationFolder,
                    setIncludeDescendants = model::setOrganizationDescendants,
                    createFolder = model::createOrganizationFolder,
                    renameFolder = model::renameOrganizationFolder,
                    moveFolder = model::moveOrganizationFolder,
                    previewDeleteFolder = model::previewDeleteOrganizationFolder,
                    deleteFolder = model::deleteOrganizationFolder,
                    openNote = { item ->
                        model.openOrganizationNote(item, model::open)
                    },
                    moveNote = model::moveOrganizationNote,
                    saveTags = model::saveOrganizationTags,
                    refreshTags = model::refreshOrganizationTags,
                    browseTag = model::browseOrganizationTag,
                    renameTag = model::renameOrganizationTag,
                    deleteTag = model::deleteOrganizationTag,
                    refreshRecycleBin = model::refreshOrganizationRecycleBin,
                    previewRestoreRecycleItem = model::previewOrganizationRecycleItem,
                    restoreRecycleItem = model::restoreOrganizationRecycleItem,
                    purgeRecycleItems = model::purgeOrganizationRecycleItems,
                    recycleNote = { noteId ->
                        val current = model.recordings.state.value
                        val session = current.session?.takeIf { it.noteId == noteId && it.active }
                        when {
                            current.preparing -> model.tell("录音正在开启，请先完成或取消录音后再回收笔记")
                            current.active && session == null -> model.tell("另一篇笔记正在录音，请先结束录音后再回收")
                            session == null -> model.recycleOrganizationNote(noteId)
                            else -> {
                                val error = RecordingController.finish(this@NativeNotesActivity, session.id)
                                if (error != null) model.tell(error.message)
                                else model.finishLocal(noteId, session.id) { saved ->
                                    if (saved) model.recycleOrganizationNote(noteId)
                                }
                            }
                        }
                    },
                    enterBulkSelection = model::enterBulkSelection,
                    exitBulkSelection = model::exitBulkSelection,
                    toggleBulkSelection = model::toggleBulkSelection,
                    addBulkScope = model::addBulkScope,
                    previewBulk = model::previewBulk,
                    executeBulk = model::executeBulkPreview,
                    refreshBulkReceipt = model::refreshBulkReceipt,
                    retryFailedBulk = model::retryFailedBulkItems,
                    renameBulkFolder = model::renameBulkFolder,
                    setDirectorySort = model::setOrganizationDirectorySort,
                    setFavoritesSort = model::setOrganizationFavoritesSort,
                    setTagSort = model::setOrganizationTagSort,
                )
            }
            val uploadTarget = rememberUploadTarget(model.uploads)
            var workspacePreference by remember(uploadTarget?.binding) {
                mutableStateOf(workspacePreferenceStore.load(uploadTarget?.binding, workspaceDeviceId))
            }
            fun updateWorkspacePreference(next: NoteWorkspacePreference) {
                workspacePreference = next
                workspacePreferenceStore.save(uploadTarget?.binding, workspaceDeviceId, next)
            }
            val visibleNotes = remember(notes, uploadTarget?.binding) { notes.visibleTo(uploadTarget?.binding) }
            var attemptedWorkspaceRestore by remember(uploadTarget?.binding) { mutableStateOf(false) }
            LaunchedEffect(uploadTarget?.binding, visibleNotes.loaded, visibleNotes.loadFailed) {
                if (attemptedWorkspaceRestore || !visibleNotes.loaded || visibleNotes.loadFailed) return@LaunchedEffect
                attemptedWorkspaceRestore = true
                if (selected != null || intent.getStringExtra(NOTE_ID) != null) return@LaunchedEffect
                val lastNoteId = workspacePreference.lastNoteId ?: return@LaunchedEffect
                if (visibleNotes.entries.any { it.id == lastNoteId && !it.damaged }) {
                    model.open(lastNoteId)
                } else {
                    updateWorkspacePreference(workspacePreference.copy(lastNoteId = null))
                    model.tell("上次打开的笔记已不可用，已返回笔记库。")
                }
            }
            var observedPlaybackBinding by remember { mutableStateOf(uploadTarget?.binding) }
            LaunchedEffect(uploadTarget?.binding) {
                val currentBinding = uploadTarget?.binding
                if (observedPlaybackBinding != null && observedPlaybackBinding != currentBinding) stopPlayback()
                observedPlaybackBinding = currentBinding
            }
            val selectedNote = selected
            if (selectedNote != null && selectedNote in notes.documents && selectedNote !in visibleNotes.documents) {
                LaunchedEffect(selected) { finish() }
                return@setContent
            }
            val asrActions = remember(model) {
                NoteAsrActions(
                    refresh = model::refreshAsr,
                    refreshTask = model::refreshAsrTask,
                    loadSegments = model::loadAsrSegments,
                    stop = model::stopAsr,
                    retry = model::retryAsr,
                    retranscribeSegment = model::retranscribeAsrSegment,
                    replayRetranscription = model::replayAsrRetranscription,
                    markNoContent = model::markAsrSegmentNoContent,
                    restoreNoContent = model::restoreAsrSegmentNoContent,
                    start = model::startAsr,
                    replayStart = model::replayAsrStart,
                    replayRetry = model::replayAsrRetry,
                    resolveTranscriptResult = model::resolveAsrTranscriptResult,
                    replayTranscriptResult = model::replayAsrTranscriptResult,
                    exportTask = { taskId ->
                        model.prepareAsrExport(taskId)
                        try { exportAsrTask.launch("PIM-ASR-$taskId.zip") }
                        catch (_: Exception) {
                            model.consumeAsrExport()
                            model.tell("没有可用的转写导出位置；原转写和录音保留")
                        }
                    },
                    openDerived = { versionId, noteId, asrTaskId ->
                        model.openArtifacts(versionId, noteId, asrTaskId, "")
                    },
                )
            }
            val captureActive = RecordingPlaybackController.captureActive(recording)
            LaunchedEffect(captureActive) {
                if (captureActive) stopPlayback()
            }
            LaunchedEffect(playback.playing) {
                while (recordingPlayback.state.value.playing) {
                    recordingPlayback.tick()
                    delay(50)
                }
            }
            LaunchedEffect(playback.phase) {
                if (!playback.active) releaseLocalPlaybackUse()
            }
            PimAppTheme(appearance = appearance) {
                NativeNotesScreen(visibleNotes, selected, recording, playback, busy, message, recordingPermissions, materials,
                    onCreate = { model.create()?.let { id ->
                        updateWorkspacePreference(workspacePreference.copy(lastNoteId = id))
                    } }, onOpen = { id ->
                        if (id == null && intent.getBooleanExtra(FROM_LIBRARY, false)) finish()
                        else model.open(id)
                        if (id != null) updateWorkspacePreference(workspacePreference.copy(lastNoteId = id))
                    },
                    readDocument = { model.notes.state.value.documents[it] }, onProblem = model::tell,
                    onChange = { id, change -> model.notes.update(id, change) },
                    onRetry = model.notes::retry, photoFile = model.notes::photoFile, bodyPhotoLoader = bodyPhotoLoader,
                    onRememberEditorInsertion = model::retainEditorInsertion,
                    restoreEditorInsertion = model::editorInsertion,
                    onInsertPhoto = { id, anchor, capture ->
                        if (capture) takePhoto(id, anchor) else {
                            try { model.prepareMaterial(id, anchor); gallery.launch("image/*") }
                            catch (_: Exception) { model.cancelMaterial(); model.tell("无法保存插入位置或没有可用的照片选择器，原材料保留") }
                        }
                    },
                    onRecord = { id -> stopPlayback(); requestRecording(id) },
                    onContinueRecording = { session ->
                        stopPlayback()
                        val noteId = session.noteId
                        if (noteId == null) model.tell("这条录音没有关联笔记，无法继续")
                        else requestRecording(noteId, session)
                    },
                    onPauseResume = {
                        recording.session?.let {
                            val error = if (it.phase == RecordingPhase.Paused) {
                                stopPlayback()
                                RecordingController.resume(this, it.id)
                            } else {
                                RecordingController.pause(this, it.id)
                            }
                            error?.let { problem -> model.tell(problem.message) }
                        }
                    },
                    onFinish = { id ->
                        val session = recording.session?.takeIf { it.noteId == id && it.active }
                        val error = session?.let { RecordingController.finish(this, it.id) }
                        if (error != null) model.tell(error.message) else model.finishLocal(id, session?.id)
                    },
                    onPlaybackToggle = { session ->
                        val sameActivePlayback = recordingPlayback.state.value.sessionId == session.id &&
                            recordingPlayback.state.value.active
                        if (!sameActivePlayback) retainLocalPlayback(session.id)
                        val started = recordingPlayback.toggle(
                            session,
                            model.recordings.audioFiles(session),
                            captureActive = RecordingPlaybackController.captureActive(recording),
                        )
                        if (!started) releaseLocalPlaybackUse()
                        if (!started) {
                            val failure = recordingPlayback.state.value
                                .takeIf { it.phase == RecordingPlaybackPhase.Failed }
                                ?.problem
                            model.tell(failure ?: "录音进行中，暂不能回放已有录音")
                        }
                    },
                    onPlaybackPlayFrom = { session, samples ->
                        val currentRecording = model.recordings.state.value
                        val sameActivePlayback = recordingPlayback.state.value.sessionId == session.id &&
                            recordingPlayback.state.value.active
                        if (!sameActivePlayback) retainLocalPlayback(session.id)
                        val started = recordingPlayback.playFrom(
                            session,
                            model.recordings.audioFiles(session),
                            samples,
                            captureActive = RecordingPlaybackController.captureActive(currentRecording),
                        )
                        if (!started) releaseLocalPlaybackUse()
                        if (!started) {
                            val failure = recordingPlayback.state.value
                                .takeIf { it.phase == RecordingPlaybackPhase.Failed }
                                ?.problem
                            model.tell(failure ?: "这条录音当前无法从所选位置播放")
                        }
                    },
                    onSyncedRecordingPlayFrom = { record, recordingId, samples ->
                        val sourceIdentity = record.syncedPlaybackIdentity(recordingId)
                        syncedPlaybackJob?.cancel()
                        syncedPlaybackJob = lifecycleScope.launch {
                            var prepared: NoteAsrSyncedPlayback? = null
                            try {
                                val currentPlayback = recordingPlayback.state.value
                                val captureActive = RecordingPlaybackController.captureActive(model.recordings.state.value)
                                if (captureActive) {
                                    model.tell("录音进行中，暂不能回放已同步录音")
                                    return@launch
                                }
                                if (currentPlayback.sessionId == recordingId &&
                                    currentPlayback.sourceIdentity == sourceIdentity && currentPlayback.active &&
                                    currentPlayback.totalSamples > 0L) {
                                    val activeSession = record.syncedPlaybackPlaceholder(
                                        recordingId,
                                        currentPlayback.totalSamples,
                                    )
                                    if (activeSession != null) {
                                        recordingPlayback.playFrom(
                                            activeSession,
                                            emptyList(),
                                            samples,
                                            captureActive = RecordingPlaybackController.captureActive(
                                                model.recordings.state.value,
                                            ),
                                            sourceIdentity = sourceIdentity,
                                        )
                                    }
                                    return@launch
                                }
                                if (currentPlayback.active) recordingPlayback.stop()
                                val remotePlayback = model.asr.prepareSyncedPlayback(
                                    record,
                                    recordingId,
                                    lifecycleScope,
                                )
                                prepared = remotePlayback
                                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) {
                                    remotePlayback.source.release()
                                    return@launch
                                }
                                if (!record.isBoundTo(model.uploads.target())) {
                                    remotePlayback.source.release()
                                    model.tell("账号或服务器已切换，已停止读取这份已保存材料中的录音")
                                    return@launch
                                }
                                val latestCaptureActive = RecordingPlaybackController.captureActive(
                                    model.recordings.state.value,
                                )
                                val started = recordingPlayback.playFrom(
                                    remotePlayback.session,
                                    remotePlayback.source,
                                    samples,
                                    captureActive = latestCaptureActive,
                                    sourceIdentity = sourceIdentity,
                                )
                                if (!started) {
                                    val failure = recordingPlayback.state.value
                                        .takeIf { it.phase == RecordingPlaybackPhase.Failed }
                                        ?.problem
                                    model.tell(failure ?: "这条已同步录音当前无法从所选位置播放")
                                }
                            } catch (error: CancellationException) {
                                prepared?.source?.release()
                                throw error
                            } catch (error: Exception) {
                                prepared?.source?.release()
                                model.tell(error.message?.takeIf(String::isNotBlank) ?: "无法读取已保存材料中的已同步录音")
                            }
                        }
                    },
                    onPlaybackSeek = recordingPlayback::seekTo,
                    onPlaybackRate = recordingPlayback::setRate,
                    onExport = { note ->
                        exportSnapshot = note
                        try { export.launch("PIM-document.zip") } catch (_: Exception) { exportSnapshot = null; model.tell("没有可用的文档导出位置") }
                    },
                    onExportInk = { note, blockId ->
                        inkExportSnapshot = note
                        inkExportBlockId = blockId
                        inkExportPersistedNoteId = note.id
                        inkExportPersistedBlockId = blockId
                        inkExportPersistedRevision = note.revision
                        model.prepareInkExport(note, blockId)
                        try { exportInk.launch("PIM-ink-$blockId.png") } catch (_: Exception) {
                            inkExportSnapshot = null
                            inkExportBlockId = null
                            inkExportPersistedNoteId = null
                            inkExportPersistedBlockId = null
                            inkExportPersistedRevision = null
                            model.clearPreparedInkExport()
                            model.tell("没有可用的手写 PNG 导出位置")
                        }
                    },
                    onImport = {
                        try { importPackage.launch(arrayOf("application/zip", "application/octet-stream")) }
                        catch (_: Exception) { model.tell("没有可用的文档包选择器") }
                    }, onRetryMaterial = model.materials::retry,
                    onExportMaterial = { id ->
                        model.prepareMaterialExport(id)
                        try { exportMaterials.launch("PIM-material-${id.take(8)}.zip") }
                        catch (_: Exception) { model.consumeMaterialExport(); model.tell("没有可用的材料包导出位置") }
                    }, onUndo = model.notes::undo, onRedo = model.notes::redo, onExit = ::finish,
                    onStopRecording = {
                        recording.session?.takeIf { it.active && it.noteId == selected }?.let { session ->
                            RecordingController.finish(this, session.id)?.let { model.tell(it.message) }
                        }
                    }, completion = completion, onDismissCompletion = model::dismissCompletion, onDismissMessage = model::dismissMessage,
                    uploads = uploads, uploadTarget = uploadTarget, autoSubmitAuthorization = autoSubmitAuthorization,
                    deviceOffline = network == NetworkAvailability.Unavailable,
                    onAuthorizeAutoSubmit = model::enableAutoSubmit, onRevokeAutoSubmit = model::revokeAutoSubmit,
                    onEnableAutoSubmit = model::enableAutoSubmit, onUpload = model::submitUpload,
                    onResumeUpload = model::resumeUpload, onPauseUpload = model::pauseUpload,
                    onRefreshUploadReceipt = model::refreshUploadReceipt,
                    onPromoteUploadConflict = model::promoteUploadConflict,
                    asr = asr, asrActions = asrActions, artifacts = artifacts,
                    processing = processing, onRefreshProcessing = model::refreshProcessing,
                    legacyMigration = legacyMigration,
                    legacyMigrationActions = legacyMigrationActions,
                    onRequestRecordingPermissions = { model.selectedId.value?.let { requestRecording(it) } },
                    onOpenRecordingSettings = ::openRecordingSettings,
                    storageNotice = storageNotice?.takeIf { storageNoticeNoteId == selected }
                        ?: recording.storageNotice?.takeIf { recording.storageNoticeNoteId == selected },
                    onOpenStorageManagement = ::openStorageManagement,
                    onReloadUploads = model::retryUploadsLoad,
                    onRetryLibraryLoad = model::retryLibraryLoad, onRetryReadNote = model::retryReadNote,
                    onRefreshLibrary = model::refreshLibrary,
                    searchTarget = searchTarget,
                    noteSearch = noteSearch,
                    organization = organization,
                    noteBulk = noteBulk,
                    organizationActions = organizationActions,
                    activeRecordingNoteId = recording.session?.takeIf { it.active }?.noteId,
                    onOpenNoteSearch = model::openNoteSearch,
                    onCloseNoteSearch = model::closeNoteSearch,
                    onSearchNotes = model::searchNotes,
                    onNoteSearchLoadMore = model::loadMoreNoteSearch,
                    onRetryNoteSearch = model::retryNoteSearch,
                    onOpenNoteSearchResult = { hit ->
                        model.openNoteSearchResult(hit) { target ->
                            model.openSearchTarget(target)
                            updateWorkspacePreference(workspacePreference.copy(lastNoteId = target.noteId))
                        }
                    },
                    onNoteSearchReturnFocus = model::consumeNoteSearchReturnFocus,
                    workspacePreference = workspacePreference,
                    onWorkspacePreferenceChange = ::updateWorkspacePreference,
                    initialAsr = intent.getBooleanExtra(OPEN_ASR, false),
                    initialAsrTaskId = intent.getStringExtra(OPEN_ASR_TASK_ID),
                    uploadHistoryRequestCount = uploadHistoryRequestCount,
                    recordingAudioFiles = model.recordings::audioFiles,
                    artifactOverlay = {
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
                    })
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        if (intent.getBooleanExtra(OPEN_UPLOAD_HISTORY, false)) {
            uploadHistoryRequestCount++
            model.openUploadHistory()
        } else {
            openFromIntent(intent)
        }
    }
    override fun onResume() {
        super.onResume()
        refreshRecordingPermissions()
        recoverRestoredPermissionWait()
        // Returning from application or notification settings only refreshes the gate.
        // attemptPendingRecording never starts capture and only issues the explicit re-tap prompt.
        attemptPendingRecording()
    }
    override fun onPause() {
        notificationForegroundRouter.clearActiveNote(this)
        super.onPause()
    }
    override fun onSaveInstanceState(outState: Bundle) {
        val pending = recordingRequests.pending()
        outState.putString(PENDING_PERMISSION_NOTE, pending?.noteId)
        outState.putString(PENDING_PERMISSION_PHASE, pending?.phase?.name)
        outState.putString(PENDING_PERMISSION_SESSION, pending?.sessionId)
        inkExportPersistedNoteId?.let { outState.putString(EXPORT_INK_NOTE, it) }
        inkExportPersistedBlockId?.let { outState.putString(EXPORT_INK_BLOCK, it) }
        inkExportPersistedRevision?.let { outState.putLong(EXPORT_INK_REVISION, it) }
        super.onSaveInstanceState(outState)
    }
    override fun onStop() { super.onStop() }
    override fun onDestroy() {
        notificationForegroundRouter.clearActiveNote(this)
        if (isFinishing) recordingRequests.cancel()
        recordingPlayback.stop()
        playbackMediaSession?.release()
        playbackMediaSession = null
        NativeNotesCallbackMarker.clearIf(this)
        super.onDestroy()
    }
    private fun openFromIntent(intent: Intent) {
        val id = intent.getStringExtra(NOTE_ID)?.takeIf(::validNoteId) ?: return
        model.open(id)
        val query = intent.getStringExtra(SEARCH_QUERY)?.takeIf { it.isNotBlank() } ?: return
        val index = intent.getIntExtra(SEARCH_INDEX, -1).takeIf { it > 0 }
        model.openSearchTarget(
            NativeNoteSearchTarget(
                noteId = id,
                query = query,
                field = intent.getStringExtra(SEARCH_FIELD)?.takeIf { it.isNotBlank() },
                index = index,
            ),
        )
    }

    private fun takePhoto(id: String, anchor: NoteInsertion) {
        try {
            val token = newNoteId()
            val file = cameraFile(token)
            check(file.parentFile!!.isDirectory || file.parentFile!!.mkdirs())
            check(file.createNewFile())
            model.prepareMaterial(id, anchor, token)
            cameraUri = FileProvider.getUriForFile(this, "$packageName.note-camera", file)
            camera.launch(cameraUri!!)
        } catch (_: Exception) { model.cancelMaterial(); model.tell("无法打开相机，没有插入照片；原有材料不变") }
    }
    private fun cameraFile(token: String): File { require(validNoteId(token)); return File(cacheDir, "note-camera/$token.jpg") }

    private fun requestRecording(id: String, continuingSession: RecordingSession? = null) {
        if (model.notes.state.value.savedRevisions[id] != model.notes.state.value.documents[id]?.revision) {
            model.tell("请先等待本地保存完成，再开始录音")
            return
        }
        val currentRecording = model.recordings.state.value
        if (currentRecording.active || currentRecording.preparing) {
            model.tell("已有录音正在开启或进行中，请先返回原笔记或结束该段录音")
            return
        }
        refreshRecordingPermissions()
        val current = recordingPermissions
        if (current.canStart) {
            startRecording(id, continuingSession)
            return
        }
        if (!current.canRequest) { model.tell(current.message); return }
        if (!recordingRequests.begin(id, continuingSession?.id)) return
        val runtimePermissions = current.runtimePermissionsToRequest(Build.VERSION.SDK_INT)
        if (runtimePermissions.isEmpty()) {
            recordingRequests.cancel()
            model.tell(current.message)
            return
        }
        try {
            permissions.launch(runtimePermissions)
        } catch (_: Exception) {
            recordingRequests.cancel()
            model.tell("系统没有打开权限请求；请从上方提示打开应用设置后重试")
        }
    }

    private fun startRecording(id: String, continuingSession: RecordingSession? = null) {
        if (model.selectedId.value != id) {
            model.tell("已切换到其他笔记，未开始此前请求的录音。")
            return
        }
        val notes = model.notes.state.value
        val note = notes.documents[id]
        if (note == null) {
            model.tell(
                if (notes.loadFailed) "本机笔记初始化失败，未开始录音；请重新打开笔记后重试。"
                else "笔记尚未完成初始化，未开始录音；请稍后重试。"
            )
            return
        }
        if (notes.savedRevisions[id] != note.revision) { model.tell("请先等待本地保存完成，再开始录音"); return }
        val currentRecording = model.recordings.state.value
        if (currentRecording.active || currentRecording.preparing) {
            model.tell("已有录音正在开启或进行中，请先返回原笔记或结束该段录音")
            return
        }
        if (continuingSession != null) {
            if (interruptedSession(continuingSession.id, id) == null) {
                model.tell("这条录音状态已变化，未继续；请重新打开「本篇录音」后重试")
                return
            }
        }
        val current = RecordingPermissionsInspector.inspect(this)
        recordingPermissions = current
        if (!current.canStart) { model.tell(current.message); return }
        storageNotice = null
        storageNoticeNoteId = null
        val availableBytes = noBackupFilesDir.usableSpace
        val problem = if (continuingSession == null) RecordingController.start(this, id, availableBytes)
            else RecordingController.continueInterrupted(
                this,
                continuingSession.id,
                availableBytes,
                noteId = id,
            )
        if (problem == RecordingProblem.Storage) {
            storageNotice = RecordingStorageNotice(availableBytes)
            storageNoticeNoteId = id
        }
        problem?.let { if (it != RecordingProblem.Storage) model.tell(it.message) }
    }

    private fun restorePendingRecordingRequest(savedInstanceState: Bundle?) {
        val noteId = savedInstanceState?.getString(PENDING_PERMISSION_NOTE)?.takeIf(::validNoteId) ?: return
        val phase = savedInstanceState.getString(PENDING_PERMISSION_PHASE)
            ?.let { stored -> runCatching { RecordingRequestPhase.valueOf(stored) }.getOrNull() }
            ?: RecordingRequestPhase.AwaitingPermission
        val sessionId = savedInstanceState.getString(PENDING_PERMISSION_SESSION)
            ?.takeIf(::validSessionId)
        recordingRequests.restore(PendingRecordingRequest(noteId, phase, sessionId))
        // A retained non-configuration instance means this is a configuration change, where the
        // pending result is still delivered to the re-registered activity-result callback. Only
        // process recreation loses that delivery and needs the one-time recovery path.
        restoredPermissionWait =
            phase == RecordingRequestPhase.AwaitingPermission && lastNonConfigurationInstance == null
    }

    private fun recoverRestoredPermissionWait() {
        if (!restoredPermissionWait) return
        restoredPermissionWait = false
        when (val decision = RecordingRestorePolicy.decide(recordingRequests.pending(), recordingPermissions)) {
            RecordingRestoreDecision.NothingToRecover -> Unit
            RecordingRestoreDecision.RetryOnce -> {
                if (recordingRequests.claimRestoredPermissionWait() != null) attemptPendingRecording()
            }
            is RecordingRestoreDecision.Discard -> {
                recordingRequests.cancel()
                model.tell(decision.message)
            }
        }
    }

    private fun observeNotesForPendingRecording() {
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.STARTED) {
                combine(model.notes.state, model.recordings.state) { _, _ -> }
                    .collect { attemptPendingRecording() }
            }
        }
    }

    private fun attemptPendingRecording() {
        val request = recordingRequests.pending()
            ?.takeIf { it.phase == RecordingRequestPhase.AwaitingDocument }
            ?: return
        refreshRecordingPermissions()
        val notes = model.notes.state.value
        val document = notes.documents[request.noteId]
        val decision = RecordingStartPolicy.decide(
            requestedNoteId = request.noteId,
            selectedNoteId = model.selectedId.value,
            notesLoaded = notes.loaded,
            notesLoadFailed = notes.loadFailed,
            documentLoaded = document != null,
            noteSaved = document != null && notes.savedRevisions[request.noteId] == document.revision,
            recordingBusy = model.recordings.state.value.let { it.active || it.preparing },
            permissions = recordingPermissions,
            requestedSessionId = request.sessionId,
            recordingsLoaded = model.recordings.state.value.initialized,
        )
        when (decision) {
            RecordingStartDecision.WaitForDocument -> Unit
            is RecordingStartDecision.Confirm ->
                if (recordingRequests.complete(decision.noteId)) model.tell(decision.message)
            is RecordingStartDecision.Stop ->
                if (recordingRequests.complete(request.noteId)) model.tell(decision.message)
        }
    }

    private fun refreshRecordingPermissions() {
        recordingPermissions = RecordingPermissionsInspector.inspect(this)
    }

    private fun openRecordingSettings(setting: RecordingPermissionSetting) {
        try { startActivity(setting.createIntent(this)) }
        catch (_: Exception) { model.tell("没有可用的系统设置页面；请从系统设置打开 PIM 的权限和通知") }
    }

    private fun openStorageManagement() {
        val intents = listOf(
            Intent(Settings.ACTION_INTERNAL_STORAGE_SETTINGS),
            Intent(Settings.ACTION_MANAGE_APPLICATIONS_SETTINGS),
        )
        val opened = intents.any { candidate ->
            runCatching { startActivity(candidate); true }.getOrDefault(false)
        }
        if (!opened) model.tell("没有可用的系统存储管理页面，请从系统设置释放空间后重试")
    }

    private fun restorePreparedInkExport(savedInstanceState: Bundle?) {
        val noteId = savedInstanceState?.getString(EXPORT_INK_NOTE)?.takeIf { it.isNotBlank() } ?: return
        val blockId = savedInstanceState.getString(EXPORT_INK_BLOCK)?.takeIf { it.isNotBlank() } ?: return
        inkExportPersistedNoteId = noteId
        inkExportPersistedBlockId = blockId
        inkExportPersistedRevision = if (savedInstanceState.containsKey(EXPORT_INK_REVISION)) {
            savedInstanceState.getLong(EXPORT_INK_REVISION).takeIf { it >= 0 }
        } else null
        model.prepareInkExportIdentity(noteId, blockId, inkExportPersistedRevision)
    }

    private fun interruptedSession(sessionId: String, noteId: String): RecordingSession? {
        val current = model.recordings.state.value
        return (listOfNotNull(current.session) + current.archives.mapNotNull { it.session })
            .firstOrNull {
                it.id == sessionId && it.noteId == noteId &&
                    it.phase == RecordingPhase.Interrupted && it.problem != RecordingProblem.Damaged
            }
    }

    private fun stopPlayback() {
        syncedPlaybackJob?.cancel()
        syncedPlaybackJob = null
        recordingPlayback.stop()
        releaseLocalPlaybackUse()
    }

    private fun retainLocalPlayback(recordingId: String) {
        if (recordingPlayback.state.value.sessionId != recordingId) releaseLocalPlaybackUse()
        if (localPlaybackUse == null) localPlaybackUse = NoteMaterialUseRegistry.pinRecording(recordingId)
    }

    private fun releaseLocalPlaybackUse() {
        localPlaybackUse?.close()
        localPlaybackUse = null
    }

    companion object {
        private const val NOTE_ID = "native_note_id"
        private const val FROM_LIBRARY = "native_note_from_library"
        private const val PENDING_PERMISSION_NOTE = "native_note_pending_permission"
        private const val PENDING_PERMISSION_PHASE = "native_note_pending_permission_phase"
        private const val PENDING_PERMISSION_SESSION = "native_note_pending_permission_session"
        private const val SEARCH_QUERY = "native_note_search_query"
        private const val SEARCH_FIELD = "native_note_search_field"
        private const val SEARCH_INDEX = "native_note_search_index"
        private const val OPEN_ASR = "native_note_open_asr"
        private const val OPEN_ASR_TASK_ID = "native_note_open_asr_task_id"
        internal const val OPEN_UPLOAD_HISTORY = "native_note_open_upload_history"
        private const val EXPORT_INK_NOTE = "native_note_export_ink_note"
        private const val EXPORT_INK_BLOCK = "native_note_export_ink_block"
        private const val EXPORT_INK_REVISION = "native_note_export_ink_revision"
        private fun validSessionId(id: String) = runCatching { UUID.fromString(id).toString() == id }.getOrDefault(false)
        fun intent(
            context: Context,
            id: String? = null,
            fromLibrary: Boolean = false,
            searchQuery: String? = null,
            searchField: String? = null,
            searchIndex: Int? = null,
            initialAsr: Boolean = false,
            initialAsrTaskId: String? = null,
            openUploadHistory: Boolean = false,
        ) = Intent(context, NativeNotesActivity::class.java)
            .putExtra(NOTE_ID, id).putExtra(FROM_LIBRARY, fromLibrary)
            .putExtra(OPEN_ASR, initialAsr)
            .putExtra(OPEN_UPLOAD_HISTORY, openUploadHistory)
            .apply {
            if (id != null) data = Uri.Builder().scheme("pim-note").authority("local").appendPath(id).build()
            if (!searchQuery.isNullOrBlank()) {
                putExtra(SEARCH_QUERY, searchQuery)
                searchField?.let { putExtra(SEARCH_FIELD, it) }
                searchIndex?.let { putExtra(SEARCH_INDEX, it) }
            }
            initialAsrTaskId?.let { putExtra(OPEN_ASR_TASK_ID, it) }
        }
    }
}


/**
 * Test-observable record of the Activity instance that received the ink-export result.
 * The production process only keeps a WeakReference, and onDestroy clears the record for the
 * destroyed instance, so a finished Activity is never reachable through this entry.
 */
object NativeNotesCallbackMarker {
    @Volatile
    private var receiver: WeakReference<Activity>? = null

    fun noteReceiving(activity: Activity) {
        receiver = WeakReference(activity)
    }

    fun clearIf(activity: Activity) {
        if (receiver?.get() === activity) receiver = null
    }

    fun receivingActivityOrNull(): Activity? = receiver?.get()

    fun clear() {
        receiver = null
    }
}
