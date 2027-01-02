package com.pim.app.notes

import androidx.lifecycle.SavedStateHandle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope

import com.pim.app.recording.RecordingRepository
import com.pim.app.status.NetworkAvailability
import com.pim.app.status.NetworkStatusProvider
import com.pim.core.contract.NativeNoteBulkScopeRequest
import com.pim.core.contract.NativeNoteDirectoryItemDto
import com.pim.core.contract.NoteAsrDestinationDto
import com.pim.core.contract.NotificationDto

import dagger.hilt.android.lifecycle.HiltViewModel

import javax.inject.Inject

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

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
    private val materialSaves: NoteMaterialSaveCoordinator,
    private val saved: SavedStateHandle,
    val uploads: NoteUploadRepository,
    val asr: NoteAsrRepository,
    val artifacts: NoteArtifactRepository,
    val processing: NoteProcessingRepository,
    val taskSuggestions: NoteTaskSuggestionRepository,
    val legacyQuickNoteMigration: LegacyQuickNoteMigrationRepository,
    val cloudNotes: CloudNoteRepository,
    val noteSearch: NoteSearchRepository,
    val organization: NoteOrganizationRepository,
    val noteBulk: NoteBulkRepository,
    networkStatus: NetworkStatusProvider,
    private val searchBindings: NoteSearchBindingStore,
    private val localSearch: NoteLocalSearchRepository,
) : ViewModel() {
    // Keep the active rich-Markdown insertion context across Activity recreation without copying
    // its potentially large before/after source fragments into SavedStateHandle or a Bundle.
    private var retainedEditorInsertion: Pair<String, NoteInsertion>? = null

    @Synchronized
    fun retainEditorInsertion(noteId: String, anchor: NoteInsertion?) {
        require(validNoteId(noteId))
        // A retiring or newly recreated editor can report no selected block while the old
        // coordinator is still being saved. Keep the last validated anchor until a replacement
        // snapshot arrives. NoteEditorCoordinator checks expectedText before using it.
        if (anchor == null) return
        anchor.validate()
        retainedEditorInsertion = noteId to anchor
    }

    @Synchronized
    fun editorInsertion(noteId: String): NoteInsertion? =
        retainedEditorInsertion?.takeIf { it.first == noteId }?.second

    val networkAvailability = networkStatus.availability.stateIn(
        viewModelScope,
        SharingStarted.Eagerly,
        NetworkAvailability.Restricted,
    )
    val selectedId = saved.getStateFlow<String?>("noteId", null)
    private val mutableMessage = MutableStateFlow<String?>(null)
    val message = mutableMessage.asStateFlow()
    private val mutableBusy = MutableStateFlow(false)
    val busy = mutableBusy.asStateFlow()
    private val libraryLaunches = NoteLibraryLaunchGate {
        if (busy.value) null else createLocalNote()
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
    val organizationState = organization.state
    val noteBulkState = noteBulk.state
    private var noteSearchGeneration = noteSearch.sessionIdentityChanges.value
    private val mutableNoteSearch = MutableStateFlow(NoteSearchUiState(sessionGeneration = noteSearchGeneration))
    val noteSearchState = mutableNoteSearch.asStateFlow()
    private val mutableSearchTarget = MutableStateFlow<NativeNoteSearchTarget?>(null)
    val searchTarget = mutableSearchTarget.asStateFlow()
    private var noteSearchJob: Job? = null
    private var noteSearchAccount: BoundNoteSearchTarget? = null
    private var noteSearchReadHit: NoteSearchHit? = null

    init {
        viewModelScope.launch {
            noteSearch.sessionIdentityChanges.collect { keepCurrentNoteSearch() }
        }
        viewModelScope.launch {
            uploads.state.collect { state ->
                // Upload progress can emit many times; only re-read local proofs after a job settles.
                if (state.busyJobIds.isEmpty()) refreshSyncedSearchHits()
            }
        }
        viewModelScope.launch {
            networkAvailability.collect { availability ->
                noteBulk.loadForCurrentAccount()
                if (availability != NetworkAvailability.Unavailable) {
                    organization.reconcilePendingOperations()
                    noteBulk.reconcilePendingAttempt()
                }
            }
        }
        viewModelScope.launch {
            noteSearch.sessionIdentityChanges.collect {
                noteBulk.loadForCurrentAccount()
                if (networkAvailability.value != NetworkAvailability.Unavailable) {
                    noteBulk.reconcilePendingAttempt()
                }
            }
        }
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

    fun refreshOrganization() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { organization.refresh() }
    }

    fun refreshOrganizationFavorites() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { organization.refreshFavorites() }
    }

    fun setOrganizationDirectorySort(sort: String) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        val current = organization.state.value
        viewModelScope.launch { organization.refresh(current.folderId, current.includeDescendants, sort) }
    }

    fun setOrganizationFavoritesSort(sort: String) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { organization.refreshFavorites(sort) }
    }

    fun setOrganizationTagSort(sort: String) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        organization.state.value.selectedTagId?.let { tagId ->
            viewModelScope.launch { organization.browseTag(tagId, sort) }
        }
    }

    fun setOrganizationMarkers(noteId: String, isPinned: Boolean?, isFavorite: Boolean?) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            try {
                val expectedBinding = organization.currentAccountBinding()
                val result = organization.setMarkers(noteId, isPinned, isFavorite)
                expectedBinding?.let {
                    cloudNotes.applyMarkers(it, result.noteId, result.isPinned, result.isFavorite)
                }
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                tell(organization.state.value.operationFailure ?: "笔记标记保存失败，请重试")
            }
        }
    }

    fun enterBulkSelection() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { noteBulk.enterSelectionMode() }
                .onFailure { tell(it.message ?: "无法进入多选") }
        }
    }

    fun exitBulkSelection() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { noteBulk.exitSelectionMode() }
                .onFailure { tell(it.message ?: "当前批量操作尚未核实") }
        }
    }

    fun toggleBulkSelection(kind: String, id: String) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { noteBulk.toggle(kind, id) }
                .onFailure { tell(it.message ?: "无法更新多选清单") }
        }
    }

    fun addBulkScope(scope: String) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        val organizationState = organization.state.value
        val request = when (scope) {
            "directory" -> NativeNoteBulkScopeRequest(
                scope = scope,
                folderId = organizationState.folderId,
                includeDescendants = organizationState.folderId != null && organizationState.includeDescendants,
            )
            "tag" -> organizationState.selectedTagId?.let { tagId ->
                NativeNoteBulkScopeRequest(scope = scope, tagId = tagId)
            } ?: run {
                tell("请先选择一个标签")
                return
            }
            "favorites" -> NativeNoteBulkScopeRequest(scope = scope)
            "search" -> searchBulkScopeRequest(mutableNoteSearch.value) ?: run {
                tell("请先完成联网搜索服务器笔记")
                return
            }
            else -> {
                tell("批量范围无效")
                return
            }
        }
        viewModelScope.launch {
            runCatching { noteBulk.addScope(request) }
                .onSuccess { tell("已将服务器完整范围加入批量清单") }
                .onFailure { tell(it.message ?: "无法读取完整范围") }
        }
    }

    fun previewBulk(action: String, targetFolderId: String?) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { noteBulk.preview(action, targetFolderId) }
                .onFailure { tell(it.message ?: "无法读取批量预览") }
        }
    }

    fun executeBulkPreview() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { noteBulk.executePreview() }
    }

    fun refreshBulkReceipt() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { noteBulk.refreshReceipt() }
    }

    fun retryFailedBulkItems() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { noteBulk.retryFailedItems() }
                .onFailure { tell(it.message ?: "无法重试批量项目") }
        }
    }

    fun renameBulkFolder(folderId: String, name: String) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { noteBulk.renameSelectedFolder(folderId, name) }
                .onFailure { tell(it.message ?: "无法调整文件夹名称") }
        }
    }

    fun refreshOrganizationTags() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { organization.refreshTags() }
    }

    fun browseOrganizationTag(tagId: String) {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { organization.browseTag(tagId) }
    }

    fun openOrganizationFolder(folderId: String?) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { organization.refresh(folderId, folderId != null) }
    }

    fun setOrganizationDescendants(includeDescendants: Boolean) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        val current = organization.state.value
        viewModelScope.launch {
            organization.refresh(current.folderId, current.folderId != null && includeDescendants)
        }
    }

    fun createOrganizationFolder(name: String, parentFolderId: String?) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.createFolder(name, parentFolderId) }
                .onFailure { tell("新建文件夹失败：" + (it.message ?: "请重试")) }
        }
    }

    fun renameOrganizationFolder(folderId: String, name: String) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.renameFolder(folderId, name) }
                .onFailure { tell("重命名文件夹失败：" + (it.message ?: "请重试")) }
        }
    }

    fun moveOrganizationFolder(folderId: String, parentFolderId: String?) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.moveFolder(folderId, parentFolderId) }
                .onFailure { tell("移动文件夹失败：" + (it.message ?: "请重试")) }
        }
    }

    fun moveOrganizationNote(noteId: String, folderId: String?) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.moveNote(noteId, folderId) }
                .onFailure { tell("移动笔记失败：" + (it.message ?: "请重试")) }
        }
    }

    fun saveOrganizationTags(noteId: String, names: List<String>) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.setTags(noteId, names) }
                .onFailure { tell("保存标签失败：" + (it.message ?: "请重试")) }
        }
    }

    fun renameOrganizationTag(tag: com.pim.core.contract.NativeNoteTagDto, name: String) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.renameTag(tag, name) }
                .onFailure { tell("重命名标签失败：" + (it.message ?: "请重试")) }
        }
    }

    fun deleteOrganizationTag(tagId: String) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.deleteTag(tagId) }
                .onFailure { tell("删除标签失败：" + (it.message ?: "请重试")) }
        }
    }

    fun previewDeleteOrganizationFolder(folderId: String) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.previewDeleteFolder(folderId) }
                .onFailure { tell("读取文件夹回收范围失败：" + (it.message ?: "请重试")) }
        }
    }

    fun deleteOrganizationFolder(folderId: String, previewToken: String?) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.deleteFolder(folderId, previewToken) }
                .onFailure { tell("回收文件夹失败：" + (it.message ?: "请重试")) }
        }
    }

    fun recycleOrganizationNote(noteId: String) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.recycleNote(noteId) }
                .onSuccess { tell(it) }
                .onFailure { tell("回收笔记失败：" + (it.message ?: "请重试")) }
        }
    }

    fun refreshOrganizationRecycleBin() {
        if (networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch { organization.refreshRecycleBin() }
    }

    fun previewOrganizationRecycleItem(item: com.pim.core.contract.UnifiedRecycleBinItemDto) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.previewRestoreRecycleItem(item) }
                .onFailure { tell("读取恢复预览失败：" + (it.message ?: "请重试")) }
        }
    }

    fun restoreOrganizationRecycleItem(item: com.pim.core.contract.UnifiedRecycleBinItemDto) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable) return
        viewModelScope.launch {
            runCatching { organization.restoreRecycleItem(item) }
                .onSuccess { results -> tell(results.singleOrNull()?.message ?: "已提交恢复操作，请刷新回收站确认") }
                .onFailure { tell("恢复失败：" + (it.message ?: "请重试")) }
        }
    }

    fun purgeOrganizationRecycleItems(items: List<com.pim.core.contract.UnifiedRecycleBinItemDto>) {
        if (busy.value || networkAvailability.value == NetworkAvailability.Unavailable || items.isEmpty()) return
        viewModelScope.launch {
            runCatching { organization.purgeRecycleItems(items) }
                .onSuccess { tell("永久清理已提交：" + it) }
                .onFailure { tell("永久清理失败：" + (it.message ?: "请重试")) }
        }
    }

    fun openOrganizationNote(item: NativeNoteDirectoryItemDto, onReady: (String) -> Unit) {
        if (busy.value) return
        val local = notes.state.value.entries.firstOrNull { it.id == item.noteId }
        if (local != null && !local.cloudOnly && notes.isLoaded(item.noteId)) {
            onReady(item.noteId)
            return
        }
        viewModelScope.launch {
            mutableBusy.value = true
            try {
                val restored = cloudNotes.restoreDirectoryItem(item)
                val reloaded = try {
                    notes.reload()
                    true
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    false
                }
                if (!reloaded || !notes.isLoaded(restored.id)) {
                    tell("云端笔记已保存到本机，但本机记录暂时无法读取；请重新读取后打开")
                    return@launch
                }
                onReady(restored.id)
                if (cloudNotes.hasReadOnlyRecordingArchive(item.noteId)) {
                    tell("笔记正文、照片和手写已恢复；录音原件已安全归档，但当前版本不支持编辑或在笔记内播放录音。")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                tell(error.message ?: "云端笔记安全校验未通过，未打开空白或损坏内容")
            } finally {
                mutableBusy.value = false
            }
        }
    }

    fun refreshCloudNotes() {
        viewModelScope.launch {
            cloudNotes.refresh()
            cloudNotes.state.value.problem?.let(::tell)
        }
    }

    /** In-place retry of whichever list read failed; recorded failures are never cleared here. */
    fun retryLibraryLoad() {
        viewModelScope.launch { notes.retryLoad() }
    }

    /** Re-reads one damaged row only; every other row and the browsing position stay untouched. */
    fun retryReadNote(noteId: String) {
        viewModelScope.launch { notes.retryReadNote(noteId) }
    }

    /**
     * Explicit refresh of the displayed list. On failure the repository keeps the existing rows
     * and only attaches [com.pim.app.notes.NotesState.refreshFailure], so the library surfaces the
     * error without replacing content.
     */
    fun refreshLibrary() {
        viewModelScope.launch {
            runCatching { notes.reload() }.onFailure { failure ->
                tell("更新本机记录失败：${noteLibraryReadFailureText(failure)}，已显示的列表保持不变")
            }
        }
    }

    fun retryUploadsLoad() {
        viewModelScope.launch { uploads.reload() }
    }

    fun openCloudNote(noteId: String, onRestored: (String) -> Unit) {
        if (busy.value) return
        viewModelScope.launch {
            mutableBusy.value = true
            try {
                val restored = cloudNotes.restore(noteId)
                val reloaded = try {
                    notes.reload()
                    true
                } catch (error: CancellationException) {
                    throw error
                } catch (_: Exception) {
                    false
                }
                if (!reloaded || !notes.isLoaded(restored.id)) {
                    tell("云端笔记已保存到本机，但本机记录暂时无法读取；原文件保留，请在当前页重新读取后打开。")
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
        if (id != null && notes.state.value.entries.any { it.id == id && it.cloudOnly }) {
            openCloudNote(id) {}
            return
        }
        if (!busy.value) {
            saved["noteId"] = id
            mutableSearchTarget.value = null
            mutableMessage.value = null
            dismissCompletion()
        }
    }

    fun openUploadHistory() {
        saved["noteId"] = null
        mutableSearchTarget.value = null
        mutableMessage.value = null
        dismissCompletion()
    }

    fun openSearchTarget(target: NativeNoteSearchTarget) {
        open(target.noteId)
        mutableSearchTarget.value = target
    }

    fun openNoteSearch() {
        keepCurrentNoteSearch()
        mutableNoteSearch.value = mutableNoteSearch.value.copy(visible = true)
    }

    fun closeNoteSearch() {
        resetNoteSearch(keepVisible = false)
    }

    private fun keepCurrentNoteSearch(): Boolean {
        val generation = noteSearch.sessionIdentityChanges.value
        if (noteSearchGeneration == generation) return true
        noteSearchGeneration = generation
        resetNoteSearch(keepVisible = true)
        return false
    }

    private fun resetNoteSearch(keepVisible: Boolean) {
        val visible = keepVisible && mutableNoteSearch.value.visible
        noteSearchJob?.cancel()
        noteSearchAccount = null
        noteSearchReadHit = null
        mutableSearchTarget.value = null
        mutableNoteSearch.value = NoteSearchUiState(
            visible = visible,
            sessionGeneration = noteSearchGeneration,
        )
    }

    fun searchNotes(query: String, match: NoteSearchMatch, sort: NoteSearchSort) {
        val normalized = query.trim()
        if (normalized.isEmpty() || !keepCurrentNoteSearch() || !mutableNoteSearch.value.visible) return
        noteSearchJob?.cancel()
        noteSearchReadHit = null
        val target = noteSearch.target()
        if (!keepCurrentNoteSearch()) return
        noteSearchAccount = target
        val state = NoteSearchUiState(
            visible = true,
            query = normalized,
            match = match,
            sort = sort,
            hasSearched = true,
            sessionGeneration = noteSearchGeneration,
        )
        val offlineRequested = networkAvailability.value == NetworkAvailability.Unavailable
        if (target == null) {
            mutableNoteSearch.value = state.copy(
                error = NoteSearchFailure(
                    if (offlineRequested) "请登录后搜索本机缓存" else "请登录后搜索服务器笔记",
                    retryable = false,
                ),
            )
            return
        }
        if (offlineRequested) {
            requestOfflineNoteSearch(state, target, offline = true)
        } else {
            requestNoteSearch(state, page = 1, target = target)
        }
    }

    fun loadMoreNoteSearch() {
        if (!keepCurrentNoteSearch()) return
        val state = mutableNoteSearch.value
        if (state.cacheOnly || state.loading || state.loadingMore || !state.hasMore || state.error != null) return
        val target = noteSearchAccount ?: return
        requestNoteSearch(state, state.page + 1, target)
    }

    fun retryNoteSearch() {
        if (!keepCurrentNoteSearch()) return
        val state = mutableNoteSearch.value
        val failedPage = state.retryPage ?: return
        val target = noteSearchAccount ?: return
        val returningFrom = noteSearchReadHit
        val page = if (returningFrom == null) failedPage else 1
        if (page == 1 && networkAvailability.value == NetworkAvailability.Unavailable) {
            requestOfflineNoteSearch(state, target, offline = true, returningFrom = returningFrom)
        } else {
            requestNoteSearch(state, page, target, returningFrom)
        }
    }

    fun refreshNoteSearchAfterReading() {
        if (!keepCurrentNoteSearch()) return
        val hit = noteSearchReadHit ?: return
        val state = mutableNoteSearch.value
        val target = noteSearchAccount ?: return
        if (!state.visible || state.page == 0 || noteSearch.target() != target) return
        if (networkAvailability.value == NetworkAvailability.Unavailable) {
            requestOfflineNoteSearch(state, target, offline = true, returningFrom = hit)
        } else {
            requestNoteSearch(state, page = 1, target = target, returningFrom = hit)
        }
    }

    fun consumeNoteSearchReturnFocus(focus: NoteSearchReturnFocus) {
        val state = mutableNoteSearch.value
        if (state.returnFocus === focus) {
            mutableNoteSearch.value = state.copy(returnFocus = null)
        }
    }

    private fun requestNoteSearch(
        state: NoteSearchUiState,
        page: Int,
        target: BoundNoteSearchTarget,
        returningFrom: NoteSearchHit? = null,
    ) {
        noteSearchJob?.cancel()
        val pending = state.copy(
            loading = page == 1,
            loadingMore = page > 1,
            error = null,
            retryPage = null,
            returnFocus = null,
        )
        mutableNoteSearch.value = pending
        noteSearchJob = viewModelScope.launch {
            var requestedPage = page
            try {
                suspend fun fetchPage(number: Int): NoteSearchPage {
                    requestedPage = number
                    return noteSearch.search(
                        state.query, state.match, state.sort, number, target,
                        retryOf = state.error?.diagnosticId?.takeIf { state.retryPage == number },
                    )
                }
                val server = fetchPage(page)
                ensureActive()
                if (!keepCurrentNoteSearch()) return@launch
                val pendingLocal = localSearch.entries(target.binding, notes.state.value.documents)
                    .filter { it.pendingSync || it.hasConflict }
                ensureActive()
                if (!keepCurrentNoteSearch()) return@launch
                if (noteSearch.target() != target) throw NoteSearchSessionChangedException()
                fun overlay(result: NoteSearchPage) = applyPendingLocalSearchOverlay(
                    result, pendingLocal, state.query, state.match, state.localFields,
                )
                var response = overlay(server)
                var merged = mergeOverlaidSearchPage(state.items, state.localCountDelta, response)
                val loadedPage = if (returningFrom != null) state.page else page
                while (response.page < minOf(loadedPage, response.totalPages)) {
                    response = overlay(fetchPage(response.page + 1))
                    merged = mergeOverlaidSearchPage(merged.items, merged.countDelta, response)
                }
                ensureActive()
                if (!keepCurrentNoteSearch()) return@launch
                if (noteSearch.target() != target) throw NoteSearchSessionChangedException()
                val totalCount = (response.serverTotalCount + merged.countDelta)
                    .coerceAtLeast(merged.items.size)
                mutableNoteSearch.value = pending.copy(
                    loading = false,
                    loadingMore = false,
                    items = merged.items,
                    totalCount = totalCount,
                    page = response.page,
                    totalPages = response.totalPages,
                    offline = false,
                    cacheOnly = false,
                    localCountDelta = merged.countDelta,
                    returnFocus = returningFrom?.let { finishSearchReturn(it, state.items, merged.items) },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: NoteSearchSessionChangedException) {
                ensureActive()
                resetNoteSearch(keepVisible = true)
            } catch (error: Exception) {
                ensureActive()
                if (!keepCurrentNoteSearch()) return@launch
                val fallback = if (requestedPage == 1) "全文搜索失败，请重试" else "加载更多搜索结果失败，请重试"
                val failure = (error as? NoteSearchRequestException)?.failure ?: NoteSearchFailure(fallback)
                if (returningFrom != null && failure.network &&
                    networkAvailability.value == NetworkAvailability.Unavailable
                ) {
                    requestOfflineNoteSearch(state, target, offline = true, returningFrom = returningFrom)
                    return@launch
                }
                if (page == 1 && returningFrom == null && failure.network) {
                    val localEntries = runCatching {
                        localSearch.entries(target.binding, notes.state.value.documents)
                    }.getOrNull()
                    if (localEntries != null) {
                        ensureActive()
                        if (!keepCurrentNoteSearch()) return@launch
                        if (noteSearch.target() != target) {
                            resetNoteSearch(keepVisible = true)
                            return@launch
                        }
                        val offline = networkAvailability.value == NetworkAvailability.Unavailable
                        val hits = searchLocalNoteEntries(
                            localEntries,
                            state.query,
                            state.match,
                            state.sort,
                            state.localFields,
                        )
                        mutableNoteSearch.value = pending.copy(
                            loading = false,
                            loadingMore = false,
                            items = hits,
                            totalCount = hits.size,
                            page = 1,
                            totalPages = if (hits.isEmpty()) 0 else 1,
                            offline = offline,
                            cacheOnly = true,
                            localCountDelta = 0,
                            error = failure,
                            retryPage = 1,
                        )
                        return@launch
                    }
                }
                mutableNoteSearch.value = pending.copy(
                    loading = false,
                    loadingMore = false,
                    error = failure,
                    retryPage = requestedPage.takeIf { failure.retryable },
                )
            }
        }
    }

    private fun requestOfflineNoteSearch(
        state: NoteSearchUiState,
        target: BoundNoteSearchTarget,
        offline: Boolean,
        returningFrom: NoteSearchHit? = null,
    ) {
        noteSearchJob?.cancel()
        val pending = state.copy(
            loading = true,
            loadingMore = false,
            error = null,
            retryPage = null,
            offline = offline,
            cacheOnly = true,
            returnFocus = null,
        )
        mutableNoteSearch.value = pending
        noteSearchJob = viewModelScope.launch {
            try {
                val entries = localSearch.entries(target.binding, notes.state.value.documents)
                ensureActive()
                if (!keepCurrentNoteSearch()) return@launch
                if (noteSearch.target() != target) throw NoteSearchSessionChangedException()
                val hits = searchLocalNoteEntries(
                    entries,
                    state.query,
                    state.match,
                    state.sort,
                    state.localFields,
                )
                mutableNoteSearch.value = pending.copy(
                    loading = false,
                    items = hits,
                    totalCount = hits.size,
                    page = 1,
                    totalPages = if (hits.isEmpty()) 0 else 1,
                    offline = offline,
                    cacheOnly = true,
                    localCountDelta = 0,
                    returnFocus = returningFrom?.let { finishSearchReturn(it, state.items, hits) },
                )
            } catch (error: CancellationException) {
                throw error
            } catch (_: NoteSearchSessionChangedException) {
                ensureActive()
                resetNoteSearch(keepVisible = true)
            } catch (_: Exception) {
                ensureActive()
                if (!keepCurrentNoteSearch()) return@launch
                mutableNoteSearch.value = pending.copy(
                    loading = false,
                    error = NoteSearchFailure("本机缓存读取失败，请重试", retryable = true),
                    retryPage = 1,
                    offline = offline,
                    cacheOnly = true,
                )
            }
        }
    }

    private fun finishSearchReturn(
        opened: NoteSearchHit,
        previous: List<NoteSearchHit>,
        refreshed: List<NoteSearchHit>,
    ): NoteSearchReturnFocus? {
        noteSearchReadHit = null
        val stillMatches = refreshed.any { hit ->
            hit.noteId == opened.noteId && (opened.field == null || hit.fields.any { field ->
                field.field == opened.field && field.index == opened.index
            })
        }
        return when {
            !stillMatches -> NoteSearchReturnFocus(noteId = null)
            refreshed != previous -> NoteSearchReturnFocus(opened.noteId)
            else -> null
        }
    }

    /**
     * Keeps a matched pending hit visible after its upload is accepted, changing only the
     * badge. The server index refresh is an API-side contract concern; dropping the local
     * overlay before the server returns the new text would make the hit briefly disappear.
     */
    private suspend fun refreshSyncedSearchHits() {
        val current = mutableNoteSearch.value
        if (!current.visible) return
        if (current.items.none { it.syncState == NoteSearchSyncState.Syncing }) return
        val target = noteSearchAccount ?: return
        if (!keepCurrentNoteSearch()) return
        val entries = localSearch.entries(target.binding, notes.state.value.documents)
        if (!keepCurrentNoteSearch()) return
        if (noteSearch.target() != target) {
            resetNoteSearch(keepVisible = true)
            return
        }
        val latest = mutableNoteSearch.value
        if (latest.items.none { it.syncState == NoteSearchSyncState.Syncing }) return
        val updated = updateSyncedLocalSearchHits(latest.items, entries)
        if (updated == latest.items) return
        mutableNoteSearch.value = latest.copy(items = updated)
    }

    fun openNoteSearchResult(hit: NoteSearchHit, onReady: (NativeNoteSearchTarget) -> Unit) {
        if (busy.value) return
        if (!keepCurrentNoteSearch()) return
        val search = mutableNoteSearch.value
        if (hit !in search.items) return
        val account = noteSearchAccount ?: return
        if (noteSearch.target() != account) return
        mutableNoteSearch.value = mutableNoteSearch.value.copy(returnFocus = null)
        val target = NativeNoteSearchTarget(
            noteId = hit.noteId,
            query = search.query,
            field = hit.field,
            index = hit.index,
        )
        if (notes.state.value.documents.containsKey(target.noteId)) {
            val marker = searchBindings.readRecord(target.noteId)
            val conflictingJobs = uploads.state.value.jobs.any { job ->
                job.noteId == target.noteId &&
                    (job.ownerId != account.binding.ownerId || job.serverIdentity != account.binding.serverIdentity)
            }
            if (conflictingJobs ||
                (searchBindings.hasMarker(target.noteId) && marker?.binding != account.binding)
            ) {
                tell("这篇本机笔记属于其他账号或服务器，或无法确认归属")
                return
            }
            noteSearchReadHit = hit
            onReady(target)
            return
        }
        viewModelScope.launch {
            mutableBusy.value = true
            try {
                cloudNotes.refresh()
                if (!keepCurrentNoteSearch() || noteSearch.target() != account) return@launch
                val restored = cloudNotes.restore(target.noteId)
                notes.reload()
                if (!keepCurrentNoteSearch() || noteSearch.target() != account) return@launch
                val latest = mutableNoteSearch.value
                if (latest.query != search.query || latest.match != search.match || latest.sort != search.sort ||
                    latest.localFields != search.localFields || hit !in latest.items
                ) return@launch
                if (notes.state.value.documents[restored.id] == null) {
                    tell("云端笔记未能载入本机，未打开空白正文")
                    return@launch
                }
                open(restored.id)
                val restoredTarget = target.copy(noteId = restored.id)
                mutableSearchTarget.value = restoredTarget
                noteSearchReadHit = hit
                onReady(restoredTarget)
                if (cloudNotes.hasReadOnlyRecordingArchive(restored.id)) {
                    tell("笔记正文、照片和手写已恢复；录音原件已安全归档，但当前版本不支持编辑或在笔记内播放录音。")
                }
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                tell(error.message ?: "服务器笔记未能安全恢复，未打开空白正文")
            } finally {
                mutableBusy.value = false
            }
        }
    }

    @Synchronized
    fun create(): String? {
        if (busy.value) return null
        val selected = selectedId.value
        if (selected != null && notes.state.value.documents.containsKey(selected)) return null
        val id = createLocalNote() ?: return null
        open(id)
        return id
    }

    fun createForLibraryLaunch(): String? = libraryLaunches.launch()

    fun finishLibraryLaunch() = libraryLaunches.finish()

    /**
     * A note created under a signed-in identity is bound immediately. Notes created while
     * signed out stay unbound and are excluded from every account's offline cache until an
     * upload job or restore supplies an unambiguous owner/server proof.
     */
    private fun createLocalNote(): String? = try {
        notes.create(newNoteId(), noteSearch.target()?.binding)
    } catch (error: Exception) {
        tell(noteSaveProblemText(error))
        null
    }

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
                    else -> "已保存材料已加入上传队列；编辑或补录不会改变这份材料"
                })
            }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("未能确认上传队列。请核对账号、服务器、材料和空间；未改用当前新稿，请重新打开上传确认。") }
        }
    }

    fun resumeUpload(id: String) { viewModelScope.launch {
        try { uploads.resume(id) }
        catch (error: CancellationException) { throw error }
        catch (_: Exception) { tell("请登录创建任务的账号和服务器后继续；原材料与已上传内容保留") }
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
                tell("未能读取服务器处理情况；材料状态与本机任务保留")
            }
        }
    }

    fun applyForegroundNotificationUpdate(notification: NotificationDto) {
        val noteId = notification.sourceNoteId ?: return
        if (!noteId.equals(selectedId.value, ignoreCase = true)) return
        val categoryKey = notification.categoryKey ?: notification.type
        val message = com.pim.app.notifications.notificationInAppUpdateMessage(categoryKey) ?: return
        tell(message)

        when (categoryKey) {
            "notes.transcription_attention" -> {
                val taskId = notification.sourceRunId
                if (taskId.isNullOrBlank()) refreshAsr() else refreshAsrTask(taskId)
            }
            "notes.summary_ready", "notes.organizing_review" -> {
                val versionId = notification.sourceVersionId
                val target = uploads.target()
                if (!versionId.isNullOrBlank() && target != null) {
                    refreshProcessing(noteId, versionId, target)
                }
                if (mutableArtifactEntry.value?.noteId?.equals(noteId, ignoreCase = true) == true) {
                    refreshArtifacts()
                }
            }
            "uploads.attention_digest" -> viewModelScope.launch { uploads.reload() }
        }
    }

    fun refreshAsr() { viewModelScope.launch { asr.refresh() } }
    fun prepareAsrExport(taskId: String) { saved["exportAsrTaskId"] = taskId }
    fun consumeAsrExport(): String? = saved.remove("exportAsrTaskId")
    fun exportAsrTask(taskId: String, open: () -> java.io.OutputStream) {
        viewModelScope.launch { asr.exportTask(taskId, open) }
    }
    fun refreshAsrTask(id: String) { viewModelScope.launch { asr.refreshTask(id) } }
    fun loadAsrSegments(id: String) { viewModelScope.launch { asr.loadSegments(id) } }
    fun stopAsr(id: String) { viewModelScope.launch { asr.stop(id) } }
    fun retryAsr(id: String, indexes: List<Int>) { viewModelScope.launch { asr.retry(id, indexes, true) } }
    fun retranscribeAsrSegment(
        id: String,
        segmentIndex: Int,
        destination: com.pim.core.contract.AiAsrDestinationConsent?,
        route: com.pim.core.contract.NoteAsrRouteConsent,
    ) {
        viewModelScope.launch { asr.retranscribeSegment(id, segmentIndex, destination, route) }
    }
    fun replayAsrRetranscription(id: String, segmentIndex: Int) {
        viewModelScope.launch { asr.replayRetranscription(id, segmentIndex) }
    }
    fun resolveAsrTranscriptResult(
        id: String,
        segmentIndex: Int,
        choice: String,
        displayedRevision: String,
        displayedResultIdentity: String,
    ) {
        viewModelScope.launch {
            asr.resolveTranscriptResult(
                id, segmentIndex, choice, displayedRevision, displayedResultIdentity,
            )
        }
    }
    fun replayAsrTranscriptResult(id: String) {
        viewModelScope.launch { asr.replayTranscriptResult(id) }
    }
    fun markAsrSegmentNoContent(id: String, segmentIndex: Int) {
        viewModelScope.launch { asr.markNoContent(id, segmentIndex) }
    }
    fun restoreAsrSegmentNoContent(id: String, segmentIndex: Int) {
        viewModelScope.launch { asr.restoreNoContent(id, segmentIndex) }
    }
    fun startAsr(versionId: String, destination: NoteAsrDestinationDto, language: String) {
        viewModelScope.launch {
            try {
                asr.start(versionId, destination, freshlyConfirmed = true, language = language)
            } catch (error: CancellationException) { throw error }
            catch (error: Exception) {
                tell(error.message ?: "未能确认转写服务或任务；已保存材料保留")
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
                tell(error.message ?: "未能确认结果任务；已保存材料与本机稿保留")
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
            tell("本机稿属于其他笔记或已保存材料；没有发送到服务器。本机稿保留。")
            return
        }
        val artifact = artifacts.state.value.artifactRefs[request.kind] ?: run {
            tell("还没有可保存的服务器结果；本机稿继续保留。")
            return
        }
        val expectedHeadRevision = artifact.revision ?: run {
            tell("还没有读取到服务器当前结果；请刷新后再保存，本机稿保留。")
            return
        }
        val expectedHeadVersionId = artifact.headVersionId ?: run {
            tell("服务器尚未确认当前结果；请先在结果列表明确采用一份结果，再保存本机稿。本机稿保留。")
            return
        }
        val confirmedHead = artifacts.state.value.versions[request.kind].orEmpty().firstOrNull {
            it.versionId == expectedHeadVersionId && it.isHead
        }
        if (confirmedHead == null ||
            confirmedHead.sourceVersionId != entry.materialVersionId ||
            artifact.headVersionId != expectedHeadVersionId
        ) {
            tell("服务器当前结果尚未确认或不匹配；请先明确采用一份结果并刷新。本机稿保留。")
            return
        }
        val state = artifacts.state.value
        val scopedBinding = state.taskBinding
        if (scopedBinding == null || state.noteId != entry.noteId ||
            state.materialVersionId != entry.materialVersionId || draft.binding != scopedBinding
        ) {
            tell("账号、服务器或已保存材料已变化；没有发送本机稿。本机稿保留。")
            return
        }
        if (draft.dirty) {
            tell("请先保存本机稿，再同步到服务器；未保存的输入不会被发送。")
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
            tell("只能从这份已保存材料对应的服务器结果提取；材料或版本不匹配。")
            return
        }
        if (version.contentMarkdown.isBlank() || !version.contentSha256.matches(Regex("[a-fA-F0-9]{64}")) ||
            !version.inputSha256.matches(Regex("[a-fA-F0-9]{64}")) ||
            !version.manifestSha256.matches(Regex("[a-fA-F0-9]{64}"))
        ) {
            tell("已保存结果的内容或摘要不完整；没有打开可能收费的提取流程。")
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
            tell("还没有可采用的服务器结果或完整信息；请刷新后重试，本机稿保留。")
            return
        }
        val revision = artifact.revision ?: run {
            tell("还没有读取到服务器当前结果；请刷新后重试，本机稿保留。")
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
            tell("未找到这份已保存材料的原任务；不会另建任务。")
            return
        }
        if (stepKeys.isEmpty() || stepKeys.size > 20 || stepKeys.distinct().size != stepKeys.size) {
            tell("所选内容无效；原任务与已有结果保留。")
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

    fun exportInkPng(note: NoteDocument, blockId: String, open: () -> java.io.OutputStream) {
        mutableBusy.value = true
        viewModelScope.launch {
            try {
                notes.exportInkPng(note, blockId, open)
                tell("手写 PNG 已导出：PIM-ink-$blockId.png")
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                tell("手写 PNG 导出失败；原材料和本机笔记保持不变。请重试")
            } finally {
                mutableBusy.value = false
            }
        }
    }

    /**
     * Recreate-safe ink export: the pending identity lives in [saved] (SavedStateHandle), so it
     * survives Activity recreation while the picker is open. On delivery, an in-memory document
     * is preferred; otherwise the exact saved note/block is re-read from local storage. Any
     * failure clears the identity and deletes the document the picker already created, so no
     * empty target is left behind and nothing is written to another note.
     */
    fun prepareInkExport(note: NoteDocument, blockId: String) {
        saved["exportInkNoteId"] = note.id
        saved["exportInkBlockId"] = blockId
        saved["exportInkRevision"] = note.revision
    }

    fun prepareInkExportIdentity(noteId: String, blockId: String, revision: Long?) {
        saved["exportInkNoteId"] = noteId
        saved["exportInkBlockId"] = blockId
        if (revision != null) saved["exportInkRevision"] = revision
    }

    fun clearPreparedInkExport() {
        saved.remove<String>("exportInkNoteId")
        saved.remove<String>("exportInkBlockId")
        saved.remove<Long>("exportInkRevision")
    }

    fun exportInkPngPrepared(open: () -> java.io.OutputStream?, fallback: NoteDocument?, deleteCreated: () -> Boolean) {
        val noteId = saved.get<String>("exportInkNoteId")
        val blockId = saved.get<String>("exportInkBlockId")
        val revision = saved.get<Long>("exportInkRevision")
        clearPreparedInkExport()
        if (noteId == null || blockId == null || revision == null) {
            if (runCatching { deleteCreated() }.getOrDefault(false)) {
                tell("手写 PNG 导出失败：已无法确认要导出的手写块，本次新建的空文件已删除；原笔记保持不变。请重新导出")
            } else {
                tell("手写 PNG 导出失败：已无法确认要导出的手写块，本次新建的空文件未能删除，可能留下一个空文件，请手动删除；原笔记保持不变")
            }
            return
        }
        mutableBusy.value = true
        viewModelScope.launch {
            try {
                val source = if (fallback != null && fallback.id == noteId && fallback.revision == revision) {
                    fallback
                } else {
                    notes.readStoredNote(noteId).takeIf { it.revision == revision }
                        ?: throw IllegalArgumentException("Saved note revision no longer exists")
                }
                val block = source.blocks.firstOrNull {
                    it.string("id") == blockId && it.string("kind") == "ink"
                } ?: throw IllegalArgumentException("The selected hand-written block no longer exists")
                notes.exportInkPng(source, blockId) {
                    checkNotNull(open()) { "Cannot write hand-written PNG" }
                }
                tell("手写 PNG 已导出：PIM-ink-$blockId.png")
            } catch (error: CancellationException) {
                throw error
            } catch (_: Exception) {
                if (runCatching { deleteCreated() }.getOrDefault(false)) {
                    tell("手写 PNG 导出失败，本次新建的空文件已删除；原材料和本机笔记保持不变。请重试")
                } else {
                    tell("手写 PNG 导出失败，本次新建的空文件未能删除，可能留下一个空的或不完整的文件，请手动删除；原材料和本机笔记保持不变")
                }
            } finally {
                mutableBusy.value = false
            }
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
            try { materials.export(id, open); tell("已保存材料包已导出，含这份材料的全部录音、正文、照片和笔迹；仅本机，未上传") }
            catch (error: CancellationException) { throw error }
            catch (_: Exception) { tell("完整材料包导出失败，文件可能不完整；已保存材料与原文件保留，请检查空间和材料后重试") }
            finally { mutableBusy.value = false }
        }
    }

    fun finishLocal(id: String, sessionId: String?, onFinished: (Boolean) -> Unit = {}) {
        if (busy.value) {
            onFinished(false)
            return
        }
        mutableBusy.value = true
        val savedAtMillis = System.currentTimeMillis()
        viewModelScope.launch {
            var finished = false
            try {
                if (sessionId != null) withTimeout(10_000) {
                    recordings.state.first { it.session?.id != sessionId || !it.active }
                }
                // 保存时钟取用户按下结束的时刻；停止入口与整篇组包共用同一记账锁。
                val (plan, snapshot) = materialSaves.accountWholeNoteFinish(id, savedAtMillis)
                val versionId = materials.freeze(snapshot, plan.included)
                finished = true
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
            } finally {
                mutableBusy.value = false
                onFinished(finished)
            }
        }
    }
}
