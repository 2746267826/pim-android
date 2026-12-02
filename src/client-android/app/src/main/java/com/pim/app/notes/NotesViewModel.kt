package com.pim.app.notes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.app.recording.RecordingRepository
import com.pim.core.contract.NoteAsrDestinationDto
import dagger.hilt.android.lifecycle.HiltViewModel
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

data class NoteCompletion(
    val noteId: String,
    val versionId: String,
    val skippedRecordings: Int = 0,
    val unattributableArchives: Int = 0,
)

@HiltViewModel
class NotesViewModel @Inject constructor(
    val notes: NoteRepository,
    val recordings: RecordingRepository,
    val materials: NoteMaterialRepository,
    private val saved: SavedStateHandle,
    val uploads: NoteUploadRepository,
    val asr: NoteAsrRepository,
    val artifacts: NoteArtifactRepository,
    val processing: NoteProcessingRepository,
    val taskSuggestions: NoteTaskSuggestionRepository,
    val legacyQuickNoteMigration: LegacyQuickNoteMigrationRepository,
    val cloudNotes: CloudNoteRepository,
    val noteSearch: NoteSearchRepository,
) : ViewModel() {
    val selectedId = saved.getStateFlow<String?>("noteId", null)
    private val mutableMessage = MutableStateFlow<String?>(null)
    val message = mutableMessage.asStateFlow()
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val libraryLaunches = NoteLibraryLaunchGate {
        if (busy.value) null else notes.create()
    }
    private val mutableCompletion = MutableStateFlow<NoteCompletion?>(null)
    val completion = mutableCompletion.asStateFlow()
    private val mutableArtifactEntry = MutableStateFlow<NoteArtifactEntry?>(null)
    val artifactEntry = mutableArtifactEntry.asStateFlow()
    private val mutableArtifactConsentDone = MutableStateFlow(false)
    val artifactConsentDone = mutableArtifactConsentDone.asStateFlow()
    private val mutableArtifactStarting = MutableStateFlow(false)
    val artifactStarting = mutableArtifactStarting.asStateFlow()
    private val mutableArtifactKind = MutableStateFlow(NoteArtifactKind.FullRecord)
    val artifactKind = mutableArtifactKind.asStateFlow()
    private val mutableArtifactPendingSelections = MutableStateFlow<Map<NoteArtifactKind, String?>>(emptyMap())
    val artifactPendingSelections = mutableArtifactPendingSelections.asStateFlow()
    private val mutableArtifactViews = MutableStateFlow<Map<NoteArtifactKind, String?>>(emptyMap())
    val artifactViews = mutableArtifactViews.asStateFlow()
    private val mutableArtifactContentViews =
        MutableStateFlow<Map<NoteArtifactKind, NoteArtifactContentView>>(emptyMap())
    val artifactContentViews = mutableArtifactContentViews.asStateFlow()
    private val mutableTaskSuggestionsSource = MutableStateFlow<NoteTaskSuggestionSource?>(null)
    val taskSuggestionsSource = mutableTaskSuggestionsSource.asStateFlow()
    val legacyQuickNoteMigrationState = legacyQuickNoteMigration.state
    val cloudNotesState = cloudNotes.state
    private val mutableNoteSearch = MutableStateFlow(NoteSearchUiState())
    val noteSearchState = mutableNoteSearch.asStateFlow()
    private val mutableSearchTarget = MutableStateFlow<NativeNoteSearchTarget?>(null)
    val searchTarget = mutableSearchTarget.asStateFlow()
    private var noteSearchGeneration = 0L
    internal var restoreFromSearchOverrideForTests:
        (suspend (String, BoundNoteSearchTarget) -> NoteDocument)? = null

    init {
        viewModelScope.launch {
            notes.initialize()
            try { kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { recordings.initialize() } }
            catch (_: Exception) { tell("录音材料暂时无法读取，原始文件保留") }
            materials.initialize()
            uploads.initialize()
            asr.initialize()
            artifacts.initialize()
            cloudNotes.refresh()
        }
    }

    fun refreshCloudNotes() {
        viewModelScope.launch {
            cloudNotes.refresh()
            cloudNotes.state.value.problem?.let(::tell)
        }
    }

    fun openNoteSearch() {
        revalidateNoteSearchSession()
        mutableNoteSearch.value = mutableNoteSearch.value.copy(visible = true)
    }

    fun closeNoteSearch() {
        mutableNoteSearch.value = mutableNoteSearch.value.copy(visible = false)
    }

    /**
     * Results are scoped to the account/server that produced them. Rechecking on
     * screen resume prevents a query from account A remaining visible after a
     * sign-in or server switch.
     */
    fun revalidateNoteSearchSession() {
        val current = mutableNoteSearch.value
        val expected = current.target ?: return
        if (noteSearch.currentSearchTarget() == expected) return
        resetSearchAfterSessionChange("账号或服务器已切换，旧搜索结果已清除；请重新搜索。")
    }

    fun searchNotes(query: String, match: NoteSearchMatch, sort: NoteSearchSort) {
        startSearch(noteSearch.currentSearchTarget(), query, match, sort)
    }

    private fun startSearch(
        expected: BoundNoteSearchTarget?,
        query: String,
        match: NoteSearchMatch,
        sort: NoteSearchSort,
    ) {
        val normalized = query.trim()
        if (normalized.isEmpty()) return
        mutableSearchTarget.value = null
        if (expected == null) {
            noteSearchGeneration += 1
            mutableNoteSearch.value = NoteSearchUiState(
                visible = mutableNoteSearch.value.visible,
                query = normalized,
                match = match,
                sort = sort,
                hasSearched = true,
                error = NoteSearchFailure("请登录后搜索服务器笔记", retryable = false),
            )
            return
        }
        val generation = ++noteSearchGeneration
        mutableNoteSearch.value = mutableNoteSearch.value.copy(
            query = normalized,
            match = match,
            sort = sort,
            loading = true,
            loadingMore = false,
            hasSearched = true,
            items = emptyList(),
            totalCount = 0,
            page = 0,
            totalPages = 0,
            error = null,
            retryPage = null,
            target = expected,
            searchGeneration = generation,
        )
        viewModelScope.launch {
            try {
                val result = noteSearch.search(expected, normalized, match, sort, 1)
                if (!retainSearchRequest(expected, generation)) return@launch
                mutableNoteSearch.value = mutableNoteSearch.value.copy(
                    loading = false,
                    items = mergeNoteSearchHits(emptyList(), result.items),
                    totalCount = result.totalCount,
                    page = result.page,
                    totalPages = result.totalPages,
                    error = null,
                    retryPage = null,
                    target = expected,
                    searchGeneration = generation,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: NoteSearchRequestException) {
                if (!retainSearchRequest(expected, generation)) return@launch
                mutableNoteSearch.value = mutableNoteSearch.value.copy(
                    loading = false,
                    error = error.failure,
                    retryPage = 1,
                )
            } catch (error: NoteSearchSessionChangedException) {
                if (!retainSearchRequest(expected, generation)) return@launch
                resetSearchAfterSessionChange(error.message)
            } catch (error: Exception) {
                if (!retainSearchRequest(expected, generation)) return@launch
                mutableNoteSearch.value = mutableNoteSearch.value.copy(
                    loading = false,
                    error = NoteSearchFailure(error.message ?: "搜索失败，请重试", retryable = true),
                    retryPage = 1,
                )
            }
        }
    }

    fun loadMoreNoteSearch() {
        val current = mutableNoteSearch.value
        if (current.loading || current.loadingMore || !current.hasMore) return
        val expected = current.target ?: return
        val generation = current.searchGeneration
        if (!retainSearchRequest(expected, generation)) return
        val nextPage = current.page + 1
        mutableNoteSearch.value = current.copy(loadingMore = true, error = null, retryPage = null)
        viewModelScope.launch {
            try {
                val result = noteSearch.search(expected, current.query, current.match, current.sort, nextPage)
                if (!retainSearchRequest(expected, generation)) return@launch
                val published = mutableNoteSearch.value
                mutableNoteSearch.value = published.copy(
                    loadingMore = false,
                    items = mergeNoteSearchHits(published.items, result.items),
                    totalCount = result.totalCount,
                    page = result.page,
                    totalPages = result.totalPages,
                    error = null,
                    retryPage = null,
                    target = expected,
                    searchGeneration = generation,
                )
            } catch (error: CancellationException) {
                throw error
            } catch (error: NoteSearchRequestException) {
                if (!retainSearchRequest(expected, generation)) return@launch
                mutableNoteSearch.value = mutableNoteSearch.value.copy(
                    loadingMore = false,
                    error = error.failure,
                    retryPage = nextPage,
                )
            } catch (error: NoteSearchSessionChangedException) {
                if (!retainSearchRequest(expected, generation)) return@launch
                resetSearchAfterSessionChange(error.message)
            } catch (error: Exception) {
                if (!retainSearchRequest(expected, generation)) return@launch
                mutableNoteSearch.value = mutableNoteSearch.value.copy(
                    loadingMore = false,
                    error = NoteSearchFailure(error.message ?: "加载更多失败，请重试", retryable = true),
                    retryPage = nextPage,
                )
            }
        }
    }

    fun retryNoteSearch() {
        val current = mutableNoteSearch.value
        if (current.retryPage != null && current.retryPage > 1) loadMoreNoteSearch()
        else startSearch(current.target, current.query, current.match, current.sort)
    }

    fun openNoteSearchResult(hit: NoteSearchHit, onOpened: (NativeNoteSearchTarget) -> Unit) {
        if (busy.value) return
        val search = mutableNoteSearch.value
        val expected = search.target
        if (expected == null || noteSearch.currentSearchTarget() != expected) {
            resetSearchAfterSessionChange("账号或服务器已切换，旧搜索结果已清除；请重新搜索。")
            tell("账号或服务器已切换，未打开旧搜索结果")
            return
        }
        val generation = search.searchGeneration
        val target = NativeNoteSearchTarget(
            noteId = hit.noteId,
            query = search.query,
            field = hit.field,
            index = hit.index,
        )
        viewModelScope.launch {
            var opened: NativeNoteSearchTarget? = null
            mutableBusy.value = true
            try {
                if (!notes.state.value.documents.containsKey(hit.noteId)) {
                    restoreFromSearchOverrideForTests?.invoke(hit.noteId, expected)
                        ?: cloudNotes.restoreFromSearch(hit.noteId, expected)
                    if (!retainSearchRequest(expected, generation)) return@launch
                    notes.reload()
                    if (!retainSearchRequest(expected, generation)) return@launch
                } else {
                    tell("本机已有这篇笔记，已打开本机副本；服务器最新内容不会自动覆盖本机。")
                }
                if (retainSearchRequest(expected, generation)) {
                    opened = target
                } else {
                    return@launch
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                if (retainSearchRequest(expected, generation)) {
                    tell(error.message ?: "云端笔记安全校验未通过，未安装空白或损坏内容")
                }
            } finally {
                mutableBusy.value = false
            }
            opened?.let(onOpened)
        }
    }

    /**
     * A page is publishable only while the exact immutable owner/server identity
     * and search generation that started it are still current. An identity switch
     * clears every old title, excerpt, page cursor and open target instead of
     * merging the late response into the new account.
     */
    private fun retainSearchRequest(expected: BoundNoteSearchTarget, generation: Long): Boolean {
        if (generation != noteSearchGeneration) return false
        if (noteSearch.currentSearchTarget() != expected) {
            resetSearchAfterSessionChange("账号或服务器已切换，旧搜索结果已清除；请重新搜索。")
            return false
        }
        val current = mutableNoteSearch.value
        return current.searchGeneration == generation && current.target == expected
    }

    private fun resetSearchAfterSessionChange(message: String?) {
        noteSearchGeneration += 1
        mutableNoteSearch.value = NoteSearchUiState(
            visible = mutableNoteSearch.value.visible,
            error = NoteSearchFailure(
                message = message ?: "账号或服务器已切换，已停止旧搜索请求",
                retryable = false,
            ),
        )
        mutableSearchTarget.value = null
    }

    fun openSearchTarget(target: NativeNoteSearchTarget) {
        if (busy.value) return
        saved["noteId"] = target.noteId
        mutableSearchTarget.value = target
        mutableMessage.value = null
        dismissCompletion()
    }

    fun openCloudNote(noteId: String, onRestored: (String) -> Unit) {
        if (busy.value) return
        val expected = cloudNotes.target()
        if (expected == null) {
            tell("请登录后打开云端笔记")
            return
        }
        viewModelScope.launch {
            mutableBusy.value = true
            try {
                val restored = cloudNotes.restore(noteId, expected)
                if (cloudNotes.target() != expected) {
                    tell("账号或服务器已切换，未打开旧身份下载的云端笔记")
                    return@launch
                }
                notes.reload()
                if (cloudNotes.target() != expected) {
                    tell("账号或服务器已切换，未打开旧身份下载的云端笔记")
                    return@launch
                }
                open(restored.id)
                onRestored(restored.id)
                if (cloudNotes.hasReadOnlyRecordingArchive(noteId)) {
                    tell("笔记正文、照片和手写已恢复；录音原件已安全归档，但当前版本不支持编辑或在笔记内播放录音。")
                }
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) { tell(error.message ?: "云端笔记安全校验未通过，未安装空白或损坏内容") }
            finally { mutableBusy.value = false }
        }
    }

    fun open(id: String?) {
        if (!busy.value) {
            saved["noteId"] = id
            mutableSearchTarget.value = null
            mutableMessage.value = null
            dismissCompletion()
        }
    }

    @Synchronized
    fun create(): String? {
        if (busy.value) return null
        val selected = selectedId.value
        if (selected != null && notes.state.value.documents.containsKey(selected)) return null
        val id = notes.create()
        open(id)
        return id
    }

    fun createForLibraryLaunch(): String? = libraryLaunches.launch()

    fun finishLibraryLaunch() = libraryLaunches.finish()

    fun openLegacyQuickNoteMigration() { viewModelScope.launch { legacyQuickNoteMigration.open() } }
    fun refreshLegacyQuickNoteMigration() {
        viewModelScope.launch { legacyQuickNoteMigration.open(legacyQuickNoteMigration.state.value.page) }
    }
    fun loadLegacyQuickNoteMigrationPage(page: Int) {
        viewModelScope.launch { legacyQuickNoteMigration.loadPage(page) }
    }
    fun selectLegacyQuickNote(id: String) { viewModelScope.launch { legacyQuickNoteMigration.select(id) } }
    fun confirmLegacyQuickNoteMigration() {
        viewModelScope.launch {
            try { legacyQuickNoteMigration.confirm() }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { /* The repository exposes a bounded user-facing error. */ }
        }
    }
    fun dismissLegacyQuickNotePreview() = legacyQuickNoteMigration.dismissPreview()
    fun closeLegacyQuickNoteMigration() = legacyQuickNoteMigration.close()
    fun revokeLegacyQuickNoteMigration(id: String, session: com.pim.app.nativework.NativeWorkbenchSession) {
        viewModelScope.launch {
            try { legacyQuickNoteMigration.revokeLink(id, session) }
            catch (error: CancellationException) { throw error }
            catch (failure: Exception) { tell(failure.message ?: "未能撤回映射；两端记录均保留。") }
        }
    }
    fun openMappedLegacyQuickNoteNote(id: String, openNote: (String) -> Unit) {
        viewModelScope.launch {
            try {
                val noteId = legacyQuickNoteMigration.reopenMappedNote(id)
                legacyQuickNoteMigration.close()
                openNote(noteId)
            } catch (error: CancellationException) { throw error }
            catch (failure: Exception) { tell(failure.message ?: "该本机副本不属于当前账号和服务器。") }
        }
    }
    fun tell(text: String) { mutableMessage.value = text }
    fun dismissMessage(text: String) { if (mutableMessage.value == text) mutableMessage.value = null }
    fun dismissCompletion() { mutableCompletion.value = null }

    fun enableAutoSubmit(versionId: String, target: NoteUploadTarget) {
        viewModelScope.launch {
            try {
                val result = uploads.authorizeAutoSubmitForVersion(versionId, target)
                tell(when {
                    !result.authorized -> "账号或服务器已变化，未保存自动上传授权；请重新核对当前目标"
                    result.scheduled -> "持续授权已保存；此版本材料齐备后会加入后台上传队列，转写与 AI 分析仍需单独确认"
                    else -> "持续授权已保存，但此版本的后台安排尚未确认；材料版本仍保留，可重试准备或上传"
                })
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("未能确认自动上传授权或后台安排，请重试；没有启动 AI 分析") }
        }
    }

    fun enableAutoSubmit(target: NoteUploadTarget) {
        viewModelScope.launch {
            try {
                if (uploads.authorizeAutoSubmit(target)) tell("持续授权已保存；之后固定的完整材料会自动上传到此账号和服务器，转写与 AI 分析仍需单独确认")
                else tell("账号或服务器已变化，未保存自动上传授权；请重新核对当前目标")
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("未能确认自动上传授权已保存，请重试") }
        }
    }

    fun revokeAutoSubmit() {
        viewModelScope.launch {
            try {
                if (uploads.revokeAutoSubmitDurably()) tell("已撤销持续授权；已加入上传队列的任务仍会继续")
                else tell("未能确认撤销成功；授权状态可能仍有效，请重试")
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("未能确认撤销成功；授权状态可能仍有效，请重试") }
        }
    }

    fun submitUpload(versionId: String, target: NoteUploadTarget) {
        viewModelScope.launch {
            try {
                val id = uploads.submit(versionId, target)
                tell(when (uploads.state.value.jobs.firstOrNull { it.id == id }?.phase) {
                    NoteUploadPhase.Uploaded -> "服务器已接收该版本，本次没有创建重复上传"
                    NoteUploadPhase.Conflict -> "该版本已保存服务器但存在冲突，双方材料保留"
                    else -> "固定材料已加入上传队列；编辑或补录不会改变此版本"
                })
            }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("未能确认上传队列。请核对账号、服务器、材料和空间；未改用当前新稿，请重新打开上传确认。") }
        }
    }

    fun resumeUpload(id: String) { viewModelScope.launch {
        try { uploads.resume(id) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { tell("请登录任务原绑定的账号与服务器后继续；原材料与已传分块保留") }
    } }

    fun pauseUpload(id: String) { viewModelScope.launch {
        try { uploads.pause(id) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { tell("未确认暂停成功，请重新核对上传状态") }
    } }

    fun refreshUploadReceipt(id: String) { viewModelScope.launch {
        try { tell(uploads.refreshReceipt(id)) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { tell("未能读取服务器回执；本机材料与上次回执保留") }
    } }

    fun promoteUploadConflict(jobId: String, versionId: String) { viewModelScope.launch {
        try { tell(uploads.promoteConflict(jobId, versionId)) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { tell("未能确认保留版本；双方材料与本机回执仍保留") }
    } }

    fun refreshProcessing(noteId: String, versionId: String, target: NoteUploadTarget) {
        viewModelScope.launch {
            try { processing.refresh(noteId, versionId, target.binding, target.generation) }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) {
                tell("未能读取服务器处理状态；材料回执与本机任务保留")
            }
        }
    }

    fun refreshAsr() { viewModelScope.launch { asr.refresh() } }
    fun refreshAsrTask(id: String) { viewModelScope.launch { asr.refreshTask(id) } }
    fun loadAsrSegments(id: String) { viewModelScope.launch { asr.loadSegments(id) } }
    fun stopAsr(id: String) { viewModelScope.launch { asr.stop(id) } }
    fun retryAsr(id: String, indexes: List<Int>) { viewModelScope.launch { asr.retry(id, indexes, true) } }
    fun startAsr(versionId: String, destination: NoteAsrDestinationDto, language: String) {
        viewModelScope.launch {
            try {
                asr.start(versionId, destination, freshlyConfirmed = true, language = language)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                tell(error.message ?: "未能确认 ASR 目标或任务；固定材料保留")
            }
        }
    }
    fun replayAsrStart(id: String) { viewModelScope.launch { asr.replayStart(id, true) } }
    fun replayAsrRetry(id: String) { viewModelScope.launch { asr.replayRetry(id, true) } }

    fun openArtifacts(versionId: String, noteId: String, asrTaskId: String?, title: String) {
        closeTaskSuggestions()
        mutableArtifactEntry.value = NoteArtifactEntry(noteId, versionId, asrTaskId, title)
        mutableArtifactPendingSelections.value = emptyMap()
        mutableArtifactViews.value = emptyMap()
        mutableArtifactContentViews.value = emptyMap()
        viewModelScope.launch {
            artifacts.refresh(noteId, versionId)
            mutableArtifactConsentDone.value = artifacts.state.value.tasks.any {
                it.materialVersionId == versionId && it.noteId == noteId
            }
        }
    }

    fun closeArtifacts() {
        closeTaskSuggestions()
        mutableArtifactEntry.value = null
        mutableArtifactConsentDone.value = false
        mutableArtifactStarting.value = false
        artifacts.clearMessage()
    }

    fun refreshArtifacts() {
        val entry = mutableArtifactEntry.value ?: return
        viewModelScope.launch {
            artifacts.refresh(
                noteId = entry.noteId,
                materialVersionId = entry.materialVersionId,
                selectedTaskId = artifacts.state.value.selectedTaskId,
            )
        }
    }

    fun confirmArtifactStart(destination: NoteArtifactDestination, kinds: Set<NoteArtifactKind>) {
        val entry = mutableArtifactEntry.value ?: return
        if (kinds.isEmpty() || mutableArtifactStarting.value) return
        mutableArtifactStarting.value = true
        mutableArtifactKind.value = kinds.minBy { it.ordinal }
        viewModelScope.launch {
            try {
                artifacts.start(
                    noteId = entry.noteId,
                    materialVersionId = entry.materialVersionId,
                    asrTaskId = entry.asrTaskId,
                    destination = destination,
                    freshlyConfirmed = true,
                )
                mutableArtifactConsentDone.value = true
                artifacts.refresh(entry.noteId, entry.materialVersionId)
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                tell(error.message ?: "未能确认派生任务；固定材料与本机稿保留")
            } finally {
                mutableArtifactStarting.value = false
            }
        }
    }

    fun selectArtifactKind(kind: NoteArtifactKind) {
        mutableArtifactKind.value = kind
    }

    fun stageArtifactText(request: NoteArtifactDraftEditRequest) {
        viewModelScope.launch {
            artifacts.stageText(request.localDraftId, request.expectedLocalRevision, request.text)
        }
    }

    fun saveArtifactLocalDraft(request: NoteArtifactDraftSaveRequest) {
        viewModelScope.launch {
            artifacts.saveLocalDraft(request.localDraftId, request.expectedLocalRevision, request.text)
        }
    }

    fun saveArtifactServerRevision(request: NoteArtifactDraftSaveRequest) {
        val entry = mutableArtifactEntry.value ?: return
        val draft = artifacts.state.value.drafts.firstOrNull {
            it.localDraftId == request.localDraftId && it.kind == request.kind
        } ?: return
        if (draft.noteId != entry.noteId || draft.materialVersionId != entry.materialVersionId) {
            tell("本机稿属于其他笔记或固定材料；未发送人工稿到服务端。本机稿保留。")
            return
        }
        val artifact = artifacts.state.value.artifactRefs[request.kind] ?: run {
            tell("尚无可保存的服务端结果；本机稿继续保留。")
            return
        }
        val expectedHeadRevision = artifact.revision ?: run {
            tell("尚未读取到服务端当前版本基线；请刷新后再保存，本机稿保留。")
            return
        }
        val expectedHeadVersionId = artifact.headVersionId ?: run {
            tell("服务端尚未确认当前版本；请先在候选列表明确选择此稿，选择成功后再保存人工稿。本机稿保留。")
            return
        }
        val confirmedHead = artifacts.state.value.versions[request.kind].orEmpty().firstOrNull {
            it.versionId == expectedHeadVersionId && it.isHead
        }
        if (confirmedHead == null ||
            confirmedHead.sourceVersionId != entry.materialVersionId ||
            artifact.headVersionId != expectedHeadVersionId
        ) {
            tell("服务端 head 尚未确认或无匹配版本；请先显式选择此稿并刷新。本机稿保留。")
            return
        }
        val state = artifacts.state.value
        val scopedBinding = state.taskBinding
        if (scopedBinding == null || state.noteId != entry.noteId ||
            state.materialVersionId != entry.materialVersionId || draft.binding != scopedBinding
        ) {
            tell("账号、服务器或固定材料上下文已变化；未发送人工稿。本机稿保留。")
            return
        }
        if (draft.dirty) {
            tell("请先保存本机稿，再同步服务端；未保存的输入不会被发送。")
            return
        }
        viewModelScope.launch {
            artifacts.saveManualRevisionToServer(
                kind = request.kind,
                artifactId = artifact.artifactId,
                localDraftId = draft.localDraftId,
                expectedLocalRevision = draft.localRevision,
                expectedHeadRevision = expectedHeadRevision,
                expectedHeadVersionId = expectedHeadVersionId,
                contentMarkdown = draft.text,
            )
            if (artifacts.state.value.noteId == null) artifacts.refresh(entry.noteId, entry.materialVersionId)
        }
    }

    fun viewArtifactCandidate(kind: NoteArtifactKind, candidateId: String) {
        mutableArtifactViews.value = mutableArtifactViews.value + (kind to candidateId)
        mutableArtifactContentViews.value =
            mutableArtifactContentViews.value + (kind to NoteArtifactContentView.ServerOriginal)
    }

    fun openTaskSuggestions(kind: NoteArtifactKind, candidateId: String) {
        val entry = mutableArtifactEntry.value ?: return
        val version = artifacts.state.value.versions[kind].orEmpty().singleOrNull {
            it.versionId == candidateId && it.artifactId == artifacts.state.value.artifactRefs[kind]?.artifactId &&
                it.sourceVersionId == entry.materialVersionId
        } ?: run {
            tell("只可从当前固定材料对应的已加载服务端版本提取；材料或版本不匹配。")
            return
        }
        if (version.contentMarkdown.isBlank() || !version.contentSha256.matches(Regex("[a-fA-F0-9]{64}")) ||
            !version.inputSha256.matches(Regex("[a-fA-F0-9]{64}")) ||
            !version.manifestSha256.matches(Regex("[a-fA-F0-9]{64}"))
        ) {
            tell("固定版本内容或摘要不完整；未打开付费提取流程。")
            return
        }
        val source = NoteTaskSuggestionClient.sourceFrom(
            noteId = entry.noteId,
            materialVersionId = entry.materialVersionId,
            version = version,
            title = entry.title,
        )
        mutableTaskSuggestionsSource.value = source
        taskSuggestions.selectSource(source)
        viewModelScope.launch { taskSuggestions.open(source) }
    }

    fun refreshTaskSuggestions() {
        val source = mutableTaskSuggestionsSource.value ?: return
        viewModelScope.launch { taskSuggestions.refresh(source) }
    }

    fun revalidateTaskSuggestionSession() = taskSuggestions.invalidateIfTargetChanged()

    fun extractTaskSuggestions(
        scope: NoteTaskSuggestionActionScope,
        destination: NoteTaskSuggestionDestination,
        chargeAcknowledged: Boolean,
    ) {
        viewModelScope.launch { taskSuggestions.extract(scope, destination, chargeAcknowledged) }
    }

    fun editTaskSuggestion(
        scope: NoteTaskSuggestionActionScope,
        suggestionId: String,
        edit: NoteTaskSuggestionEdit,
    ) {
        viewModelScope.launch {
            taskSuggestions.stageDraft(scope, suggestionId, edit)
        }
    }

    fun saveTaskSuggestion(scope: NoteTaskSuggestionActionScope, suggestionId: String) {
        viewModelScope.launch { taskSuggestions.saveDraft(scope, suggestionId) }
    }

    fun discardTaskSuggestionDraft(scope: NoteTaskSuggestionActionScope, suggestionId: String) {
        viewModelScope.launch { taskSuggestions.discardDraft(scope, suggestionId) }
    }

    fun rebaseTaskSuggestionDraft(scope: NoteTaskSuggestionActionScope, suggestionId: String) {
        viewModelScope.launch { taskSuggestions.rebaseDraftAfterConflict(scope, suggestionId) }
    }

    fun dismissTaskSuggestion(scope: NoteTaskSuggestionActionScope, suggestionId: String) {
        viewModelScope.launch { taskSuggestions.dismiss(scope, suggestionId) }
    }

    fun confirmTaskSuggestion(scope: NoteTaskSuggestionActionScope, suggestionId: String) {
        viewModelScope.launch { taskSuggestions.confirm(scope, suggestionId) }
    }

    fun closeTaskSuggestions() {
        mutableTaskSuggestionsSource.value = null
        taskSuggestions.close()
    }

    fun changeArtifactContentView(kind: NoteArtifactKind, view: NoteArtifactContentView) {
        mutableArtifactContentViews.value = mutableArtifactContentViews.value + (kind to view)
    }

    fun selectArtifactCandidate(kind: NoteArtifactKind, candidateId: String) {
        if (mutableArtifactPendingSelections.value[kind] != null) return
        val artifact = artifacts.state.value.artifactRefs[kind] ?: run {
            tell("尚无可选的服务端结果或完整元数据；请刷新后重试，本机稿保留。")
            return
        }
        val revision = artifact.revision ?: run {
            tell("尚未读取到服务端当前版本基线；请刷新后重试，本机稿保留。")
            return
        }
        mutableArtifactPendingSelections.value =
            mutableArtifactPendingSelections.value + (kind to candidateId)
        viewModelScope.launch {
            try {
                artifacts.selectCandidate(artifact.artifactId, revision, candidateId)
            } finally {
                mutableArtifactPendingSelections.value =
                    mutableArtifactPendingSelections.value - kind
            }
        }
    }

    fun regenerateArtifact(kind: NoteArtifactKind) {
        val entry = mutableArtifactEntry.value ?: return
        viewModelScope.launch { artifacts.regenerate(kind, entry.materialVersionId) }
    }

    fun stopArtifact(kind: NoteArtifactKind) {
        latestArtifactTask(kind)?.let { task ->
            viewModelScope.launch { artifacts.stop(task.taskId) }
        }
    }

    fun recoverArtifact(kind: NoteArtifactKind) {
        val task = latestArtifactTask(kind) ?: return
        viewModelScope.launch {
            when {
                task.pendingRetry?.requiresExplicitReplay() == true ->
                    artifacts.replayRetry(task.taskId, freshlyConfirmed = true)
                task.remote == null && task.localPhase in setOf(
                    NoteArtifactIntentPhase.Prepared,
                    NoteArtifactIntentPhase.Submitting,
                    NoteArtifactIntentPhase.VerificationPending,
                ) -> artifacts.replayStart(task.taskId, freshlyConfirmed = true)
                else -> artifacts.verifyTask(task.taskId)
            }
        }
    }

    fun retryArtifactSteps(kind: NoteArtifactKind, stepKeys: List<String>, duplicateChargeConfirmed: Boolean) {
        if (!duplicateChargeConfirmed) return
        val entry = mutableArtifactEntry.value ?: return
        val task = latestArtifactTask(kind) ?: run {
            tell("未找到当前固定材料的原任务；不会另建任务。")
            return
        }
        if (stepKeys.isEmpty() || stepKeys.size > 20 || stepKeys.distinct().size != stepKeys.size) {
            tell("所选恢复步骤无效；原任务与已有结果保留。")
            return
        }
        viewModelScope.launch {
            artifacts.retrySelectedSteps(
                taskId = task.taskId,
                noteId = entry.noteId,
                materialVersionId = entry.materialVersionId,
                stepKeys = stepKeys,
                duplicateChargeConfirmed = true,
            )
        }
    }

    private fun latestArtifactTask(kind: NoteArtifactKind): NoteArtifactTaskRecord? {
        val entry = mutableArtifactEntry.value ?: return null
        return artifacts.state.value.tasks
            .filter {
                it.supports(kind) && it.noteId == entry.noteId &&
                    it.materialVersionId == entry.materialVersionId
            }
            .maxByOrNull { it.updatedAtMillis }
    }

    fun prepareMaterial(noteId: String, anchor: NoteInsertion, cameraToken: String? = null) {
        cancelMaterial()
        // A formatted caret may need two complete Markdown fragments. Keep them out of the Activity Bundle.
        val token = notes.saveInsertion(anchor)
        saved["materialNote"] = noteId; saved["materialBlock"] = anchor.blockId; saved["materialOffset"] = anchor.offset
        saved["materialInsertionToken"] = token
        saved["cameraToken"] = cameraToken
    }
    fun cameraToken(): String? = saved["cameraToken"]
    fun cancelMaterial() {
        saved.remove<String>("materialInsertionToken")?.let(notes::removeInsertion)
        saved.remove<String>("materialNote"); saved.remove<String>("materialBlock")
        saved.remove<Int>("materialOffset"); saved.remove<String>("cameraToken")
    }

    fun importPhoto(open: () -> java.io.InputStream, onImported: () -> Unit = {}) {
        val id = saved.get<String>("materialNote") ?: return
        val anchor = try {
            saved.get<String>("materialInsertionToken")?.let(notes::readInsertion)
                ?: NoteInsertion(saved.get<String>("materialBlock") ?: return, saved["materialOffset"] ?: 0)
        } catch (_: Exception) { tell("插入位置无法恢复，原材料保留；请重新选择插入位置"); return }
        if (busy.value) return
        mutableBusy.value = true
        viewModelScope.launch {
            try {
                notes.insertPhoto(id, anchor, open)
                cancelMaterial(); onImported(); tell("照片已插入笔记")
            } catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("照片导入失败或插入位置已变化，没有插入占位图片；原材料保留。请重选位置，并检查空间及图片格式（JPEG/PNG/WebP，单张不超过32 MB）") }
            finally { mutableBusy.value = false }
        }
    }

    fun export(note: NoteDocument, open: () -> java.io.OutputStream) {
        mutableBusy.value = true
        viewModelScope.launch {
            try { notes.exportDocument(note, open); tell("文档包已导出：正文、照片、可编辑笔迹及预览图；不含录音") }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("导出失败，目标可能是不完整文件；原材料保留在本机。请重试，不要将该文件视为完整备份") }
            finally { mutableBusy.value = false }
        }
    }

    fun importDocument(open: () -> java.io.InputStream, onImported: (String) -> Unit = {}) {
        if (busy.value) return
        mutableBusy.value = true
        viewModelScope.launch {
            try {
                val imported = notes.importDocument(open)
                onImported(imported.id)
                tell("文档包已安全导入为新笔记；原始文件未被替换。")
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                tell("文档包导入失败；未发布不完整笔记。请检查压缩包、照片校验和及本机空间。")
            } finally {
                mutableBusy.value = false
            }
        }
    }

    fun prepareMaterialExport(id: String) { saved["exportMaterialVersionId"] = id }
    fun consumeMaterialExport(): String? = saved.remove("exportMaterialVersionId")

    fun exportMaterial(id: String, open: () -> java.io.OutputStream) {
        if (busy.value) return
        mutableBusy.value = true
        viewModelScope.launch {
            try { materials.export(id, open); tell("固定材料包已导出，含该版本全部录音、正文、照片和笔迹；仅本机，未上传") }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("完整材料包导出失败，目标可能不完整；固定输入及原材料保留，请检查空间和材料后重试") }
            finally { mutableBusy.value = false }
        }
    }

    fun finishLocal(id: String, sessionId: String?) {
        if (busy.value) return
        mutableBusy.value = true
        viewModelScope.launch {
            try {
                if (sessionId != null) withTimeout(10_000) {
                    recordings.state.first { it.session?.id != sessionId || !it.active }
                }
                notes.update(id) { note ->
                    if (note.source.containsKey("endedAtMillis")) note
                    else note.copy(source = JsonObject(note.source + ("endedAtMillis" to JsonPrimitive(System.currentTimeMillis()))))
                }
                val snapshot = notes.checkpoint(id)
                val plan = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { recordings.materialPlan(id) }
                val versionId = materials.freeze(snapshot, plan.included)
                val registration = try { uploads.submitIfAuthorized(versionId) }
                catch (error: CancellationException) { throw error }
                catch (_: Exception) { NoteAutoSubmitRegistration(authorized = false, scheduled = false) }
                mutableCompletion.value = NoteCompletion(
                    id,
                    versionId,
                    skippedRecordings = plan.skippedRecordings,
                    unattributableArchives = plan.unattributableArchives,
                )
                val skippedNotice = if (plan.skippedRecordings > 0) {
                    "；${plan.skippedRecordings} 条失败或无法归属的录音未纳入本版，原始材料仍保留"
                } else ""
                tell(when {
                    !registration.authorized -> "完整材料已保存在本机；未自动上传。可在材料版本中核对目标后上传"
                    registration.scheduled -> "完整材料已保存；持续授权已按结束时账号和服务器锁定，材料齐备后加入后台上传队列"
                    else -> "完整材料已保存；自动上传授权有效，但后台安排未确认，请检查材料版本后重试"
                } + skippedNotice)
            } catch (error: CancellationException) {
                if (error is kotlinx.coroutines.TimeoutCancellationException) tell("录音尚未确认停止，请检查状态并重试") else throw error
            } catch (_: Exception) {
                tell("本机记录保留，但未能安排完整材料准备；请检查保存、录音及存储状态后再次结束。没有上传或启动云处理")
            } finally { mutableBusy.value = false }
        }
    }
}
