package com.pim.app.nativework

import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.pim.core.contract.AppKnowledgeAppDto
import com.pim.core.contract.AppKnowledgeContextDto
import com.pim.core.contract.CalendarResponse
import com.pim.core.contract.CategoryTreeNode
import com.pim.core.contract.DeviceDeletePreviewDto
import com.pim.core.contract.DeviceListDto
import com.pim.core.contract.EventResponse
import com.pim.core.contract.MobileUsageSummaryResponse
import com.pim.core.contract.QuickNoteDetailDto
import com.pim.core.contract.QuickNoteListItemDto
import com.pim.core.contract.SystemStatusDetailDto
import com.pim.core.contract.TaskBookDto
import com.pim.core.contract.TaskResponse
import com.pim.core.network.UploadSessionChangedException
import com.pim.app.nativework.quicknotes.LegacyQuickNoteRepository
import dagger.hilt.android.lifecycle.HiltViewModel
import java.time.LocalDate
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

enum class NativeWorkbenchSection(val label: String) {
    Today("今日"),
    Tasks("任务"),
    Calendar("日历"),
    Reminders("提醒"),
    Confirmations("确认"),
    Habits("习惯"),
    Devices("设备"),
    Knowledge("知识分类"),
    Diagnostics("诊断"),
    QuickNotes("快速记录"),
    ComputerUsage("电脑与浏览器"),
}

data class NativeWorkbenchUiState(
    val section: NativeWorkbenchSection = NativeWorkbenchSection.Today,
    val loading: Boolean = false,
    val busyAction: String? = null,
    val error: String? = null,
    val feedback: String? = null,
    val tasks: List<TaskResponse> = emptyList(),
    val taskTotal: Int = 0,
    val taskLoadedPage: Int = 0,
    val taskTotalPages: Int = 0,
    val taskLoadingMore: Boolean = false,
    val taskLoadMoreError: String? = null,
    val taskStatuses: List<String> = NativeTaskStatusFilter.unfinished,
    val taskBooks: List<TaskBookDto> = emptyList(),
    val calendars: List<CalendarResponse> = emptyList(),
    val events: List<EventResponse> = emptyList(),
    val eventTotal: Int = 0,
    val calendarView: NativeCalendarViewState = NativeCalendarViewState(),
    val calendarList: NativeCalendarListState? = null,
    val calendarNavigationId: Long = 0L,
    val calendarWindow: NativeCalendarWindow = NativeCalendarWindow(),
    val calendarLayers: Set<NativeCalendarLayer> = NativeCalendarLayer.all,
    val mobileSummary: MobileUsageSummaryResponse? = null,
    val mobileSummaryError: String? = null,
    val devices: List<DeviceListDto> = emptyList(),
    val deviceSort: String = "active",
    val deviceDeletePreview: DeviceDeletePreviewDto? = null,
    val categories: List<CategoryTreeNode> = emptyList(),
    val apps: List<AppKnowledgeAppDto> = emptyList(),
    val selectedApp: AppKnowledgeAppDto? = null,
    val appContexts: List<AppKnowledgeContextDto> = emptyList(),
    val systemStatus: SystemStatusDetailDto? = null,
    val quickNotes: List<QuickNoteListItemDto> = emptyList(),
    val quickNoteTotal: Int = 0,
    val quickNoteDetail: QuickNoteDetailDto? = null,
    val search: String = "",
    val taskBooksError: String? = null,
    val reminders: List<NativeReminderAction>? = null,
    val reminderOffline: Boolean = false,
    val reminderReadError: String? = null,
    val reminderSnoozeId: String? = null,
    val reminderPendingWrite: NativeReminderPendingWrite? = null,
    val habits: List<NativeHabit> = emptyList(),
    val confirmations: List<NativeOperationConfirmation> = emptyList(),
    val selectedConfirmationId: String? = null,
    val confirmationDetail: NativeOperationConfirmation? = null,
    val loadingConfirmationDetail: Boolean = false,
    val computerUsage: ComputerUsageSnapshot? = null,
    val computerUsageDevices: List<DeviceListDto> = emptyList(),
    val computerUsageFrom: String = "",
    val computerUsageTo: String = "",
    val computerUsageDeviceId: String = "",
    val computerUsageTypeFilter: ComputerUsageTypeFilter = ComputerUsageTypeFilter.All,
    val computerUsagePage: Int = 1,
    val selectedComputerRecordIndex: Int? = null,
)

private data class TaskQuery(
    val search: String,
    val statuses: List<String>,
)

@HiltViewModel
class NativeWorkbenchViewModel @Inject constructor(
    private val repository: NativeWorkbenchRepository,
    private val legacyQuickNotes: LegacyQuickNoteRepository,
    private val transport: NativeWorkbenchTransport,
    private val calendarPreference: NativeCalendarViewPreference? = null,
    private val reminderNotes: dagger.Lazy<com.pim.app.notes.NoteRepository>? = null,
) : ViewModel() {
    private fun initialCalendarView() = NativeCalendarViewState(
        mode = calendarPreference?.read() ?: NativeCalendarViewMode.Day,
    )

    private val _state = MutableStateFlow(NativeWorkbenchUiState(
        calendarView = initialCalendarView(),
        calendarLayers = calendarPreference?.readLayers() ?: NativeCalendarLayer.all,
    ))
    private var calendarReadVersion = 0L
    private enum class CalendarRead { Open, Refresh, Append }
    private enum class ReminderPendingOutcome { Applied, ChangedElsewhere, Unchanged, Missing }
    val state: StateFlow<NativeWorkbenchUiState> = _state.asStateFlow()
    private val sessionGuard = NativeWorkbenchSessionGuard(transport)
    private var refreshJob: Job? = null
    private var taskListGeneration = 0L
    private var loadedTaskQuery: TaskQuery? = null
    private var computerUsageRequestVersion = 0L

    private data class BoundWorkbench(
        val session: NativeWorkbenchSession,
        val repository: NativeWorkbenchRepository,
        val quickNotes: LegacyQuickNoteRepository,
        val computerUsage: ComputerUsageRepository,
    )

    init {
        refresh()
    }

    fun selectSection(section: NativeWorkbenchSection) {
        if (_state.value.section == section) return
        if (section == NativeWorkbenchSection.Tasks || _state.value.section == NativeWorkbenchSection.Tasks) {
            loadedTaskQuery = null
        }
        _state.value = _state.value.copy(
            section = section,
            reminderSnoozeId = null,
            computerUsagePage = if (section == NativeWorkbenchSection.ComputerUsage) 1 else _state.value.computerUsagePage,
            error = null,
            feedback = null,
            tasks = if (section == NativeWorkbenchSection.Today ||
                section == NativeWorkbenchSection.Tasks
            ) emptyList() else _state.value.tasks,
            taskTotal = if (section == NativeWorkbenchSection.Today ||
                section == NativeWorkbenchSection.Tasks
            ) 0 else _state.value.taskTotal,
            taskLoadedPage = if (section == NativeWorkbenchSection.Today ||
                section == NativeWorkbenchSection.Tasks
            ) 0 else _state.value.taskLoadedPage,
            taskTotalPages = if (section == NativeWorkbenchSection.Today ||
                section == NativeWorkbenchSection.Tasks
            ) 0 else _state.value.taskTotalPages,
            taskLoadingMore = false,
            taskLoadMoreError = null,
            events = if (section == NativeWorkbenchSection.Today ||
                section == NativeWorkbenchSection.Calendar
            ) emptyList() else _state.value.events,
            eventTotal = if (section == NativeWorkbenchSection.Today ||
                section == NativeWorkbenchSection.Calendar
            ) 0 else _state.value.eventTotal,
            calendarWindow = if (section == NativeWorkbenchSection.Calendar) _state.value.calendarWindow else NativeCalendarWindow(),
            calendars = if (section == NativeWorkbenchSection.Today ||
                section == NativeWorkbenchSection.Calendar
            ) emptyList() else _state.value.calendars,
            selectedApp = null,
            appContexts = emptyList(),
            quickNoteDetail = null,
            selectedConfirmationId = null,
            confirmationDetail = null,
            loadingConfirmationDetail = false,
            computerUsage = if (section == NativeWorkbenchSection.ComputerUsage) null else _state.value.computerUsage,
            computerUsageDevices = if (section == NativeWorkbenchSection.ComputerUsage) emptyList() else _state.value.computerUsageDevices,
            selectedComputerRecordIndex = null,
        )
        refresh(enteringSection = true)
    }

    fun enterToday() {
        if (_state.value.section != NativeWorkbenchSection.Today) {
            selectSection(NativeWorkbenchSection.Today)
        } else if (!_state.value.loading) {
            refresh()
        }
    }

    fun currentEditorSession(): NativeWorkbenchSession? =
        runCatching { sessionGuard.requireLoadedSession() }.getOrNull()

    fun isCurrentEditorSession(session: NativeWorkbenchSession): Boolean =
        sessionGuard.isLoadedSession(session) && sessionGuard.canApply(session)

    fun setSearch(value: String) {
        if (_state.value.search == value) return
        _state.value = _state.value.copy(search = value)
        when (_state.value.section) {
            NativeWorkbenchSection.Tasks -> loadTasks()
            NativeWorkbenchSection.Knowledge -> loadKnowledge()
            NativeWorkbenchSection.QuickNotes -> loadQuickNotes()
            NativeWorkbenchSection.ComputerUsage -> Unit
            else -> Unit
        }
    }

    fun toggleTaskStatus(status: String) {
        if (status !in NativeTaskStatusFilter.all) return
        val selected = _state.value.taskStatuses
        val next = if (status in selected) selected - status else selected + status
        setTaskStatuses(next)
    }

    fun clearTaskStatuses() {
        if (_state.value.taskStatuses.isEmpty()) return
        setTaskStatuses(emptyList())
    }

    private fun setTaskStatuses(statuses: List<String>) {
        val normalized = try {
            NativeTaskStatusFilter.normalize(statuses)
        } catch (e: NativeTaskStatusFilterException) {
            _state.value = _state.value.copy(error = e.message)
            return
        }
        if (_state.value.taskStatuses == normalized) return
        _state.value = _state.value.copy(taskStatuses = normalized, error = null)
        if (_state.value.section == NativeWorkbenchSection.Tasks) loadTasks()
    }

    fun setDeviceSort(sortBy: String) {
        if (sortBy != "active" && sortBy != "data") return
        if (_state.value.deviceSort == sortBy) return
        _state.value = _state.value.copy(deviceSort = sortBy)
        loadDevices()
    }

    fun refresh() = refresh(enteringSection = false)

    private fun refresh(enteringSection: Boolean) {
        // A reminder write owns its following GET. A manual refresh must not race it.
        if (_state.value.section == NativeWorkbenchSection.Reminders && _state.value.busyAction != null) return
        refreshJob?.cancel()
        taskListGeneration++
        val previouslyLoaded = sessionGuard.loadedSessionOrNull()
        val binding = try {
            bind(sessionGuard.beginLoad())
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            clearStaleSession()
            _state.value = _state.value.copy(error = e.workbenchMessage())
            return
        }
        if (previouslyLoaded != null && previouslyLoaded != binding.session) {
            clearAccountScopedData()
        }
        val taskGeneration = taskListGeneration
        if (_state.value.section == NativeWorkbenchSection.Reminders && _state.value.reminderOffline) return
        _state.value = _state.value.copy(loading = true, error = null)
        val requestedSection = _state.value.section
        val taskSearch = _state.value.search
        val taskStatuses = _state.value.taskStatuses.toList()
        if (requestedSection == NativeWorkbenchSection.Tasks) {
            val sameQuery = loadedTaskQuery == TaskQuery(taskSearch, taskStatuses)
            _state.value = _state.value.copy(
                taskLoadedPage = if (sameQuery) _state.value.taskLoadedPage else 0,
                taskTotalPages = if (sameQuery) _state.value.taskTotalPages else 0,
                taskLoadingMore = false,
                taskLoadMoreError = null,
            )
        }
        val computerUsageVersion = if (requestedSection == NativeWorkbenchSection.ComputerUsage) {
            ++computerUsageRequestVersion
        } else null
        refreshJob = viewModelScope.launch {
            try {
                when (_state.value.section) {
                    NativeWorkbenchSection.Today -> {
                        val tasks = binding.repository.loadTasks(statuses = NativeTaskStatusFilter.unfinished)
                        val events = binding.repository.loadEvents(LocalDate.now())
                        val calendars = binding.repository.loadCalendars()
                        var usageError: String? = null
                        val mobileSummary = try {
                            binding.repository.loadTodayUsage(LocalDate.now())
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            usageError = e.workbenchMessage()
                            null
                        }
                        val today = LocalDate.now()
                        updateIfCurrent(binding) {
                            it.copy(
                                tasks = todayTasks(
                                    tasks.items,
                                    today,
                                    java.time.ZoneId.systemDefault()
                                ),
                                taskTotal = tasks.totalCount,
                                events = events.items,
                                eventTotal = events.totalCount,
                                calendars = calendars,
                                mobileSummary = mobileSummary,
                                mobileSummaryError = usageError,
                            )
                        }
                    }
                    NativeWorkbenchSection.Tasks -> {
                        val tasks = binding.repository.loadTasks(
                            taskSearch,
                            taskStatuses,
                            pageNumber = 1,
                        )
                        var booksError: String? = null
                        val books = try {
                            binding.repository.loadTaskBooks()
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            booksError = e.workbenchMessage()
                            emptyList()
                        }
                        if (taskGeneration != taskListGeneration) return@launch
                        updateIfCurrent(binding) {
                            it.copy(
                                tasks = tasks.items,
                                taskTotal = tasks.totalCount,
                                taskLoadedPage = tasks.page,
                                taskTotalPages = tasks.totalPages,
                                taskLoadingMore = false,
                                taskLoadMoreError = null,
                                taskBooks = books,
                                taskBooksError = booksError,
                            )
                        }
                        loadedTaskQuery = TaskQuery(taskSearch, taskStatuses)
                    }
                    NativeWorkbenchSection.Calendar -> {
                        val read = if (enteringSection) CalendarRead.Open else CalendarRead.Refresh
                        readCalendar(binding, read, includeCalendars = true)
                        return@launch
                    }
                    NativeWorkbenchSection.Devices -> {
                        val devices = binding.repository.loadDevices(_state.value.deviceSort)
                        updateIfCurrent(binding) { it.copy(devices = devices) }
                    }
                    NativeWorkbenchSection.Knowledge -> {
                        val categories = binding.repository.loadCategoryTree()
                        val apps = binding.repository.loadKnowledgeApps(_state.value.search)
                        updateIfCurrent(binding) {
                            it.copy(categories = categories, apps = apps)
                        }
                    }
                    NativeWorkbenchSection.Diagnostics -> {
                        val status = binding.repository.loadSystemStatus()
                        updateIfCurrent(binding) { it.copy(systemStatus = status) }
                    }
                    NativeWorkbenchSection.QuickNotes -> {
                        val notes = binding.quickNotes.load(_state.value.search)
                        updateIfCurrent(binding) {
                            it.copy(
                                quickNotes = notes.items,
                                quickNoteTotal = notes.totalCount,
                            )
                        }
                    }
                    NativeWorkbenchSection.Reminders -> {
                        readReminders(binding)
                        return@launch
                    }
                    NativeWorkbenchSection.Confirmations -> {
                        val confirmations = binding.repository.loadPendingConfirmations()
                        updateIfCurrent(binding) {
                            it.copy(
                                confirmations = confirmations,
                                selectedConfirmationId = null,
                                confirmationDetail = null,
                                loadingConfirmationDetail = false,
                            )
                        }
                    }
                    NativeWorkbenchSection.Habits -> {
                        val habits = binding.repository.loadHabits()
                        updateIfCurrent(binding) { it.copy(habits = habits) }
                    }
                    NativeWorkbenchSection.ComputerUsage -> {
                        val from = _state.value.computerUsageFrom.ifBlank { LocalDate.now().toString() }
                        val to = _state.value.computerUsageTo.ifBlank { from }
                        val deviceId = _state.value.computerUsageDeviceId
                        val page = _state.value.computerUsagePage
                        val typeFilter = _state.value.computerUsageTypeFilter
                        val result = binding.computerUsage.load(from, to, deviceId, page, typeFilter)
                        updateIfCurrent(binding) {
                            if (it.section == NativeWorkbenchSection.ComputerUsage &&
                                computerUsageVersion == computerUsageRequestVersion
                            ) it.copy(
                                computerUsage = result,
                                computerUsageDevices = result.devices,
                                computerUsageFrom = from,
                                computerUsageTo = to,
                                selectedComputerRecordIndex = null,
                            ) else it
                        }
                    }
                }
                if (sessionGuard.canApply(binding.session)) {
                    if (_state.value.section == requestedSection &&
                        (requestedSection != NativeWorkbenchSection.Tasks || taskGeneration == taskListGeneration) &&
                        (computerUsageVersion == null || computerUsageVersion == computerUsageRequestVersion)
                    ) _state.value = _state.value.copy(loading = false, error = null)
                } else {
                    clearStaleSession()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else if (_state.value.section == requestedSection &&
                    (requestedSection != NativeWorkbenchSection.Tasks || taskGeneration == taskListGeneration) &&
                    (computerUsageVersion == null || computerUsageVersion == computerUsageRequestVersion)
                ) {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = e.workbenchMessage()
                    )
                }
            }
        }
    }

    fun refreshTasks() = loadTasks()

    fun selectCalendarViewMode(mode: NativeCalendarViewMode) {
        if (_state.value.calendarView.mode != mode) {
            changeCalendarView(_state.value.calendarView.withMode(mode), resetList = false)
        }
    }

    fun toggleCalendarLayer(layer: NativeCalendarLayer) {
        val state = _state.value
        if (state.section != NativeWorkbenchSection.Calendar) return
        val visible = if (layer in state.calendarLayers) state.calendarLayers - layer else state.calendarLayers + layer
        calendarPreference?.writeLayers(visible)
        _state.value = state.copy(calendarLayers = visible)
    }

    fun previousCalendarPage() = changeCalendarView(_state.value.calendarView.shift(-1), resetList = true)

    fun nextCalendarPage() = changeCalendarView(_state.value.calendarView.shift(1), resetList = true)

    fun goToCalendarToday() = selectCalendarDate(LocalDate.now(nativeCalendarZone))

    fun selectCalendarDate(date: LocalDate) =
        changeCalendarView(_state.value.calendarView.goToDate(date), resetList = true)

    fun openCalendarDateInDay(date: LocalDate) =
        changeCalendarView(_state.value.calendarView.openDay(date), resetList = true)

    private fun changeCalendarView(view: NativeCalendarViewState, resetList: Boolean) {
        val state = _state.value
        if (state.section != NativeWorkbenchSection.Calendar) return
        if (view.mode != state.calendarView.mode) calendarPreference?.write(view.mode)
        val list = state.calendarList.takeUnless { resetList }
        val cached = list?.window.takeIf { view.mode == NativeCalendarViewMode.List } ?: NativeCalendarWindow()
        _state.value = state.copy(
            calendarView = view,
            calendarList = list,
            calendarNavigationId = if (resetList) state.calendarNavigationId + 1 else state.calendarNavigationId,
            calendarWindow = cached,
        )
        loadCalendarView(CalendarRead.Open)
    }

    fun loadMoreCalendar() {
        val state = _state.value
        if (state.section == NativeWorkbenchSection.Calendar &&
            state.calendarView.mode == NativeCalendarViewMode.List && !state.loading
        ) {
            loadCalendarView(if (state.calendarList?.retryRefresh == true) CalendarRead.Refresh else CalendarRead.Append)
        }
    }

    fun rememberCalendarReadingPosition(navigationId: Long, position: NativeCalendarReadingPosition) {
        val state = _state.value
        val list = state.calendarList ?: return
        if (state.calendarNavigationId == navigationId) {
            _state.value = state.copy(calendarList = list.copy(readingPosition = position))
        }
    }

    private fun loadCalendarView(read: CalendarRead) {
        refreshJob?.cancel()
        val binding = requireLoadedBindingOrShowError() ?: return
        _state.value = _state.value.copy(loading = true, error = null)
        refreshJob = viewModelScope.launch { readCalendar(binding, read) }
    }

    private suspend fun readCalendar(
        binding: BoundWorkbench,
        read: CalendarRead,
        includeCalendars: Boolean = false,
    ) {
        val state = _state.value
        val view = state.calendarView
        val initial = view.dateRange()
        val list = if (view.mode == NativeCalendarViewMode.List) {
            state.calendarList ?: NativeCalendarListState(initial.start)
        } else null
        val version = ++calendarReadVersion
        fun current() = version == calendarReadVersion && _state.value.section == NativeWorkbenchSection.Calendar &&
            _state.value.calendarNavigationId == state.calendarNavigationId && _state.value.calendarView == view
        var attempted = initial
        try {
            val needsCalendars = includeCalendars || (read == CalendarRead.Open && state.calendars.isEmpty())
            val calendars = if (needsCalendars) binding.repository.loadCalendars() else null
            val window: NativeCalendarWindow
            val nextList: NativeCalendarListState?
            if (list == null) {
                window = binding.repository.loadCalendarWindow(initial)
                nextList = null
            } else if (read == CalendarRead.Open && list.loaded) {
                window = list.window
                nextList = list
            } else {
                val append = read == CalendarRead.Append
                val previous = if (append) list.window else NativeCalendarWindow()
                val events = previous.events.associateByTo(linkedMapOf()) { it.calendarOccurrenceKey() }
                val segments = previous.segments.associateByTo(linkedMapOf()) { it.objectId }
                var cursor = if (append) list.endExclusive else list.start
                val end = if (append) cursor.plusDays(CALENDAR_LIST_WINDOW_DAYS) else maxOf(initial.endExclusive, list.endExclusive)
                // Each request stays below the API's 366-day limit. Keep all partial
                // reads local until events and segments for every window have arrived.
                while (cursor < end) {
                    attempted = NativeCalendarDateRange(cursor, minOf(cursor.plusDays(CALENDAR_LIST_WINDOW_DAYS), end))
                    val page = binding.repository.loadCalendarWindow(attempted)
                    currentCoroutineContext().ensureActive()
                    page.events.associateByTo(events) { it.calendarOccurrenceKey() }
                    page.segments.associateByTo(segments) { it.objectId }
                    cursor = attempted.endExclusive
                }
                window = NativeCalendarWindow(events.values.toList(), segments.values.toList())
                nextList = list.copy(endExclusive = end, window = window, error = null, retryRefresh = false)
            }
            currentCoroutineContext().ensureActive()
            if (current()) updateIfCurrent(binding) { active ->
                active.copy(
                    calendars = calendars ?: active.calendars,
                    calendarList = nextList?.copy(readingPosition = active.calendarList?.readingPosition) ?: active.calendarList,
                    calendarWindow = window,
                    loading = false,
                    error = null,
                )
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (current()) updateIfCurrent(binding) { active ->
                val message = e.workbenchMessage()
                val reason = if (e is retrofit2.HttpException) "HTTP ${e.code()}" else e.javaClass.simpleName
                timber.log.Timber.w("Calendar read failed [%s, %s): %s", attempted.start, attempted.endExclusive, reason)
                if (list == null) active.copy(loading = false, error = message)
                else active.copy(
                    loading = false,
                    calendarList = (active.calendarList ?: list).copy(
                        error = "${attempted.start} 至 ${attempted.endExclusive.minusDays(1)}：$message",
                        retryRefresh = read == CalendarRead.Refresh,
                    ),
                )
            }
        }
        if (current() && sessionGuard.isLoadedSession(binding.session) && !sessionGuard.canApply(binding.session)) {
            clearStaleSession()
        }
    }

    fun setComputerUsageFrom(value: String) {
        if (_state.value.computerUsageFrom == value) return
        updateComputerUsageFilters { it.copy(computerUsageFrom = value) }
    }

    fun setComputerUsageTo(value: String) {
        if (_state.value.computerUsageTo == value) return
        updateComputerUsageFilters { it.copy(computerUsageTo = value) }
    }

    fun setComputerUsageDeviceId(value: String) {
        if (_state.value.computerUsageDeviceId == value) return
        updateComputerUsageFilters { it.copy(computerUsageDeviceId = value) }
    }

    fun setComputerUsageTypeFilter(value: ComputerUsageTypeFilter) {
        if (_state.value.computerUsageTypeFilter == value) return
        updateComputerUsageFilters { it.copy(computerUsageTypeFilter = value) }
    }

    private fun updateComputerUsageFilters(transform: (NativeWorkbenchUiState) -> NativeWorkbenchUiState) {
        if (_state.value.section == NativeWorkbenchSection.ComputerUsage) {
            computerUsageRequestVersion++
            refreshJob?.cancel()
        }
        _state.value = transform(_state.value).copy(
            computerUsage = null,
            computerUsagePage = 1,
            selectedComputerRecordIndex = null,
            loading = if (_state.value.section == NativeWorkbenchSection.ComputerUsage) false else _state.value.loading,
            error = null,
        )
    }

    fun selectComputerRecord(index: Int?) {
        if (_state.value.section == NativeWorkbenchSection.ComputerUsage &&
            requireLoadedBindingOrShowError() != null
        ) _state.value = _state.value.copy(selectedComputerRecordIndex = index)
    }

    fun searchComputerUsage() {
        if (_state.value.section != NativeWorkbenchSection.ComputerUsage) return
        _state.value = _state.value.copy(
            computerUsagePage = 1,
            computerUsage = null,
            selectedComputerRecordIndex = null,
            loading = false,
        )
        loadComputerUsage()
    }

    fun changeComputerUsagePage(page: Int) {
        val current = _state.value.computerUsage ?: return
        if (_state.value.section != NativeWorkbenchSection.ComputerUsage ||
            page !in 1..current.records.totalPages || page == _state.value.computerUsagePage
        ) return
        _state.value = _state.value.copy(
            computerUsagePage = page,
            computerUsage = null,
            selectedComputerRecordIndex = null,
            loading = false,
        )
        loadComputerUsage()
    }

    private fun loadComputerUsage() {
        refreshJob?.cancel()
        val binding = requireLoadedBindingOrShowError() ?: return
        val from = _state.value.computerUsageFrom.ifBlank { LocalDate.now().toString() }
        val to = _state.value.computerUsageTo.ifBlank { from }
        val deviceId = _state.value.computerUsageDeviceId
        val page = _state.value.computerUsagePage
        val requestVersion = ++computerUsageRequestVersion
        val typeFilter = _state.value.computerUsageTypeFilter
        _state.value = _state.value.copy(
            loading = true,
            error = null,
            computerUsageFrom = from,
            computerUsageTo = to,
        )
        refreshJob = viewModelScope.launch {
            try {
                val result = binding.computerUsage.load(from, to, deviceId, page, typeFilter)
                updateIfCurrent(binding) {
                    if (it.section == NativeWorkbenchSection.ComputerUsage &&
                        requestVersion == computerUsageRequestVersion
                    ) it.copy(
                        computerUsage = result,
                        computerUsageDevices = result.devices,
                        selectedComputerRecordIndex = null,
                        loading = false,
                    ) else it
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) clearStaleSession()
                else if (_state.value.section == NativeWorkbenchSection.ComputerUsage &&
                    requestVersion == computerUsageRequestVersion
                ) _state.value = _state.value.copy(loading = false, error = e.workbenchMessage())
            }
        }
    }

    fun refreshQuickNotes() = refresh()

    fun createTask(draft: NativeTaskDraft, editorSession: NativeWorkbenchSession) =
        mutate("新建任务", editorSession) { binding ->
        binding.repository.createTask(draft)
        refreshCurrent(binding, showLoading = false)
        "任务已创建"
    }

    fun createTaskBook(name: String) = mutate("新建任务本") { binding ->
        binding.repository.createTaskBook(name)
        val books = binding.repository.loadTaskBooks()
        updateIfCurrent(binding) {
            it.copy(taskBooks = books, taskBooksError = null)
        }
        "任务本已创建"
    }

    fun updateTask(
        task: TaskResponse,
        draft: NativeTaskDraft,
        editorSession: NativeWorkbenchSession,
    ) = mutate("修改任务", editorSession) { binding ->
        binding.repository.updateTask(task, draft)
        refreshCurrent(binding, showLoading = false)
        "任务已保存"
    }

    fun toggleTaskCompleted(task: TaskResponse) = mutate(
        if (task.status == "COMPLETED") "重新打开任务" else "完成任务"
    ) { binding ->
        binding.repository.setTaskCompleted(task, task.status != "COMPLETED")
        refreshCurrent(binding, showLoading = false)
        if (task.status == "COMPLETED") "任务已重新打开" else "任务已完成"
    }

    fun deleteTask(task: TaskResponse) = mutate("删除任务") { binding ->
        binding.repository.deleteTask(task)
        refreshCurrent(binding, showLoading = false)
        "任务已删除"
    }

    fun startTaskTimer(task: TaskResponse) = mutate("开始计时") { binding ->
        binding.repository.startTaskTimer(task)
        "任务计时已开始"
    }

    fun pauseTaskTimer(task: TaskResponse) = mutate("暂停计时") { binding ->
        binding.repository.pauseTaskTimer(task)
        "任务计时已暂停"
    }

    fun stopTaskTimer(task: TaskResponse) = mutate("结束计时") { binding ->
        binding.repository.stopTaskTimer(task)
        "任务计时已结束"
    }

    fun createEvent(draft: NativeEventDraft, editorSession: NativeWorkbenchSession) =
        mutate("新建日程", editorSession) { binding ->
        binding.repository.createEvent(draft)
        refreshCurrent(binding, showLoading = false)
        "日程已创建"
    }

    fun createCalendar(name: String, color: String) = mutate("新建日历") { binding ->
        binding.repository.createCalendar(name, color)
        val calendars = binding.repository.loadCalendars()
        updateIfCurrent(binding) { it.copy(calendars = calendars) }
        "日历已创建"
    }

    fun updateEvent(
        event: EventResponse,
        draft: NativeEventDraft,
        editorSession: NativeWorkbenchSession,
    ) = mutate("修改日程", editorSession) { binding ->
        binding.repository.updateEvent(event, draft)
        refreshCurrent(binding, showLoading = false)
        "日程已保存"
    }

    fun deleteEvent(event: EventResponse) = mutate("删除日程") { binding ->
        binding.repository.deleteEvent(event)
        refreshCurrent(binding, showLoading = false)
        "日程已删除"
    }

    fun renameDevice(device: DeviceListDto, displayName: String) = mutate("重命名设备") { binding ->
        binding.repository.renameDevice(device.deviceId, displayName)
        val devices = binding.repository.loadDevices(_state.value.deviceSort)
        updateIfCurrent(binding) { it.copy(devices = devices) }
        "设备名称已保存"
    }

    fun requestDeviceDelete(device: DeviceListDto) = mutate("读取删除影响") { binding ->
        val preview = binding.repository.deviceDeletePreview(device.deviceId)
        updateIfCurrent(binding) { it.copy(deviceDeletePreview = preview) }
        null
    }

    fun cancelDeviceDelete() {
        _state.value = _state.value.copy(deviceDeletePreview = null)
    }

    fun confirmDeviceDelete() = mutate("删除设备") { binding ->
        val preview = _state.value.deviceDeletePreview
            ?: throw NativeWorkbenchRequestException("删除预览已失效，请重试。")
        val result = binding.repository.deleteDevice(preview.deviceId)
        val devices = binding.repository.loadDevices(_state.value.deviceSort)
        updateIfCurrent(binding) {
            it.copy(deviceDeletePreview = null, devices = devices)
        }
        "已删除 ${result.totalRows} 行设备数据"
    }

    fun saveCategory(
        existing: CategoryTreeNode?,
        name: String,
        parentId: String?,
        color: String,
        icon: String?,
        productivity: String,
        sortOrder: Int,
    ) = mutate("保存分类") { binding ->
        binding.repository.saveCategory(
            id = existing?.id,
            name = name,
            parentId = parentId,
            color = color,
            icon = icon,
            productivity = productivity,
            sortOrder = sortOrder,
        )
        refreshCurrent(binding, showLoading = false)
        "分类已保存"
    }

    fun deleteCategory(category: CategoryTreeNode) = mutate("删除分类") { binding ->
        binding.repository.deleteCategory(category)
        refreshCurrent(binding, showLoading = false)
        "分类已删除"
    }

    fun selectKnowledgeApp(app: AppKnowledgeAppDto) = mutate("读取应用上下文") { binding ->
        val contexts = binding.repository.loadAppContexts(app.id)
        updateIfCurrent(binding) {
            it.copy(selectedApp = app, appContexts = contexts)
        }
        null
    }

    fun closeKnowledgeApp() {
        _state.value = _state.value.copy(selectedApp = null, appContexts = emptyList())
    }

    fun saveAppContext(request: com.pim.core.contract.SaveAppKnowledgeContextRequest) =
        mutate("保存应用上下文") { binding ->
            binding.repository.saveAppContext(request)
            val app = _state.value.selectedApp
                ?: throw NativeWorkbenchRequestException("请先选择应用。")
            val contexts = binding.repository.loadAppContexts(app.id)
            val apps = binding.repository.loadKnowledgeApps(_state.value.search)
            updateIfCurrent(binding) {
                it.copy(appContexts = contexts, apps = apps)
            }
            "应用上下文已保存"
        }

    fun deleteAppContext(context: AppKnowledgeContextDto) = mutate("删除应用上下文") { binding ->
        binding.repository.deleteAppContext(context)
        val app = _state.value.selectedApp
        if (app != null) {
            val contexts = binding.repository.loadAppContexts(app.id)
            updateIfCurrent(binding) { it.copy(appContexts = contexts) }
        }
        "应用上下文已删除"
    }

    fun openQuickNote(id: String) = mutate("读取快速记录") { binding ->
        val detail = binding.quickNotes.get(id)
        updateIfCurrent(binding) { it.copy(quickNoteDetail = detail) }
        null
    }

    fun closeQuickNote() {
        _state.value = _state.value.copy(quickNoteDetail = null)
    }

    fun createQuickNote(contentMarkdown: String) = mutate("新建快速记录") { binding ->
        binding.quickNotes.create(contentMarkdown)
        refreshCurrent(binding, showLoading = false)
        "快速记录已创建"
    }

    fun updateQuickNote(detail: QuickNoteDetailDto, contentMarkdown: String) =
        mutate("修改快速记录") { binding ->
            val updated = binding.quickNotes.update(detail, contentMarkdown)
            updateIfCurrent(binding) { it.copy(quickNoteDetail = updated) }
            refreshCurrent(binding, showLoading = false)
            "快速记录已保存"
        }

    fun archiveQuickNote(detail: QuickNoteDetailDto) = mutate("归档快速记录") { binding ->
        val updated = binding.quickNotes.archive(detail)
        updateIfCurrent(binding) { it.copy(quickNoteDetail = updated) }
        refreshCurrent(binding, showLoading = false)
        "快速记录已归档"
    }

    fun processQuickNote(detail: QuickNoteDetailDto) = mutate("处理快速记录") { binding ->
        val updated = binding.quickNotes.process(detail)
        updateIfCurrent(binding) { it.copy(quickNoteDetail = updated) }
        refreshCurrent(binding, showLoading = false)
        "快速记录已进入处理流程"
    }

    fun restoreQuickNote(detail: QuickNoteDetailDto) = mutate("恢复快速记录") { binding ->
        val updated = binding.quickNotes.restore(detail)
        updateIfCurrent(binding) { it.copy(quickNoteDetail = updated) }
        refreshCurrent(binding, showLoading = false)
        "快速记录已恢复"
    }

    fun deleteQuickNote(detail: QuickNoteDetailDto) = mutate("删除快速记录") { binding ->
        binding.quickNotes.delete(detail)
        updateIfCurrent(binding) { it.copy(quickNoteDetail = null) }
        refreshCurrent(binding, showLoading = false)
        "快速记录已删除"
    }

    private suspend fun readReminders(binding: BoundWorkbench) {
        if (_state.value.reminderOffline) {
            updateIfCurrent(binding) { it.copy(loading = false) }
            return
        }
        try {
            val rows = binding.repository.loadReminders()
            currentCoroutineContext().ensureActive()
            updateIfCurrent(binding) { state ->
                if (state.section != NativeWorkbenchSection.Reminders || state.reminderOffline) return@updateIfCurrent state
                reconcileReminderRows(state, rows)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            updateIfCurrent(binding) { state ->
                if (state.section == NativeWorkbenchSection.Reminders) {
                    state.copy(loading = false, reminderReadError = reminderFailure("read", e))
                } else state
            }
        }
        if (sessionGuard.isLoadedSession(binding.session) && !sessionGuard.canApply(binding.session)) clearStaleSession()
    }

    suspend fun reminderNoteNames(ids: Set<String>, session: NativeWorkbenchSession): Map<String, String> {
        val notes = reminderNotes?.get() ?: return emptyMap()
        if (!isCurrentEditorSession(session)) return emptyMap()
        try {
            notes.initialize()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            // An unreadable local library leaves the link unavailable; the reminder still works.
            return emptyMap()
        }
        if (!isCurrentEditorSession(session)) return emptyMap()
        return notes.state.value.entries
            .filter { it.id in ids && !it.damaged }
            .associate { it.id to it.title }
    }

    fun setReminderOffline(offline: Boolean) {
        val state = _state.value
        if (state.section != NativeWorkbenchSection.Reminders || state.reminderOffline == offline) return
        if (offline) refreshJob?.cancel()
        _state.value = state.copy(reminderOffline = offline, loading = !offline && state.loading)
    }

    private fun canChangeReminder(
        row: NativeReminderAction,
        session: NativeWorkbenchSession?,
        allowDismissed: Boolean = false,
    ): Boolean {
        val state = _state.value
        if (state.section != NativeWorkbenchSection.Reminders || state.busyAction != null) return false
        val pending = state.reminderPendingWrite
        if (pending != null && pending.id != row.id) return false
        if (session == null || !isCurrentEditorSession(session)) {
            refresh()
            return false
        }
        return !state.reminderOffline && !state.loading &&
            (state.reminderReadError == null || pending?.id == row.id) &&
            (row.reminderStatus.actionable ||
                (allowDismissed && row.reminderStatus == NativeReminderStatus.Dismissed)) &&
            state.reminders?.contains(row) == true
    }

    fun openReminderSnooze(row: NativeReminderAction, session: NativeWorkbenchSession?) {
        if (canChangeReminder(row, session)) {
            _state.value = _state.value.copy(reminderSnoozeId = row.id, error = null, feedback = null)
        }
    }

    fun closeReminderSnooze() {
        if (_state.value.busyAction == null) _state.value = _state.value.copy(reminderSnoozeId = null, error = null)
    }

    fun dismissReminder(row: NativeReminderAction, session: NativeWorkbenchSession?) =
        changeReminder(row, session, scheduledAt = null, restore = false)

    fun restoreReminder(row: NativeReminderAction, session: NativeWorkbenchSession?) {
        if (row.reminderStatus != NativeReminderStatus.Dismissed) return
        if (!canChangeReminder(row, session, allowDismissed = true)) return
        changeReminder(row, session, scheduledAt = null, restore = true)
    }

    fun snoozeReminder(row: NativeReminderAction, session: NativeWorkbenchSession?, scheduledAt: String) {
        if (_state.value.reminderSnoozeId == row.id) changeReminder(row, session, scheduledAt, restore = false)
    }

    fun retryPendingReminder(session: NativeWorkbenchSession?) {
        val pending = _state.value.reminderPendingWrite ?: return
        val row = _state.value.reminders?.find { it.id == pending.id } ?: return
        changeReminder(row, session, pending.requestedScheduledAt, pending.restore)
    }

    private fun changeReminder(
        row: NativeReminderAction,
        session: NativeWorkbenchSession?,
        scheduledAt: String?,
        restore: Boolean,
    ) {
        if (!canChangeReminder(row, session, allowDismissed = restore)) return
        val action = when {
            restore -> "恢复提醒"
            scheduledAt == null -> "忽略提醒"
            else -> "延后提醒"
        }
        mutate(action, session) { binding ->
            val pending = _state.value.reminderPendingWrite?.takeIf { it.id == row.id }
            if (pending != null) {
                val rows = try {
                    binding.repository.loadReminders()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    updateIfCurrent(binding) { state ->
                        if (state.section == NativeWorkbenchSection.Reminders) {
                            state.copy(loading = false, reminderReadError = reminderFailure("read", e))
                        } else state
                    }
                    throw NativeWorkbenchRequestException(
                        "上次写请求结果未知，未重复提交。读取服务端失败，请重试读取；恢复网络后会自动核对。",
                        e,
                    )
                }
                currentCoroutineContext().ensureActive()
                when (pending.outcome(rows)) {
                    ReminderPendingOutcome.Applied -> {
                        val feedback = when {
                            pending.restore -> "提醒已恢复"
                            pending.requestedScheduledAt == null -> "提醒已忽略"
                            else -> "提醒已延后"
                        }
                        updateIfCurrent(binding) {
                            it.copy(
                                reminders = rows,
                                reminderPendingWrite = null,
                                reminderSnoozeId = null,
                                reminderReadError = null,
                                loading = false,
                                error = null,
                            )
                        }
                        return@mutate feedback
                    }
                    ReminderPendingOutcome.ChangedElsewhere -> {
                        updateIfCurrent(binding) {
                            it.copy(
                                reminders = rows,
                                reminderPendingWrite = null,
                                reminderSnoozeId = null,
                                reminderReadError = null,
                                loading = false,
                                error = "这条提醒已由其他会话更新，已显示服务端最新状态。",
                            )
                        }
                        return@mutate null
                    }
                    ReminderPendingOutcome.Missing -> {
                        updateIfCurrent(binding) {
                            it.copy(
                                reminders = rows,
                                reminderPendingWrite = null,
                                reminderSnoozeId = null,
                                reminderReadError = null,
                                loading = false,
                                error = "这条提醒已不在服务端列表中，请核对后重试。",
                            )
                        }
                        return@mutate null
                    }
                    ReminderPendingOutcome.Unchanged -> {
                        // The GET proved the previous write did not take effect. The
                        // user is still confirming the same draft, so one new POST is
                        // now allowed.
                        updateIfCurrent(binding) {
                            it.copy(
                                reminders = rows,
                                reminderPendingWrite = null,
                                reminderReadError = null,
                                loading = false,
                                error = null,
                            )
                        }
                    }
                }
            }
            val baseline = _state.value.reminders?.find { it.id == row.id } ?: row
            val draft = NativeReminderPendingWrite(
                id = baseline.id,
                baselineStatus = baseline.status,
                baselineScheduledAt = baseline.scheduledAt,
                requestedScheduledAt = scheduledAt,
                restore = restore,
            )
            try {
                when {
                    restore -> binding.repository.restoreReminder(row.id)
                    scheduledAt == null -> binding.repository.dismissReminder(row.id)
                    else -> binding.repository.snoozeReminder(row.id, scheduledAt)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e.isAmbiguousReminderWrite()) {
                    updateIfCurrent(binding) { it.copy(reminderPendingWrite = draft) }
                    throw NativeWorkbenchRequestException(
                        "写请求结果未知，未重复提交。再次确认会先读取同一条提醒核对；恢复网络后也会自动核对。",
                        e,
                    )
                }
                throw NativeWorkbenchRequestException(reminderFailure("write", e))
            }
            // A confirmed POST closes its editor even when the subsequent read fails.
            // Only a successful GET can replace the displayed rows or enable another write.
            updateIfCurrent(binding) { it.copy(reminderSnoozeId = null, reminderPendingWrite = null) }
            readReminders(binding)
            when {
                restore -> "提醒已恢复"
                scheduledAt == null -> "提醒已忽略"
                else -> "提醒已延后"
            }
        }
    }

    private fun reconcileReminderRows(
        state: NativeWorkbenchUiState,
        rows: List<NativeReminderAction>,
    ): NativeWorkbenchUiState {
        val pending = state.reminderPendingWrite
        if (pending != null) {
            return when (pending.outcome(rows)) {
                ReminderPendingOutcome.Applied -> state.copy(
                    reminders = rows,
                    reminderPendingWrite = null,
                    reminderSnoozeId = null,
                    reminderReadError = null,
                    loading = false,
                    error = null,
                    feedback = when {
                        pending.restore -> "提醒已恢复"
                        pending.requestedScheduledAt == null -> "提醒已忽略"
                        else -> "提醒已延后"
                    },
                )
                ReminderPendingOutcome.ChangedElsewhere -> state.copy(
                    reminders = rows,
                    reminderPendingWrite = null,
                    reminderSnoozeId = null,
                    reminderReadError = null,
                    loading = false,
                    error = "这条提醒已由其他会话更新，已显示服务端最新状态。",
                    feedback = null,
                )
                ReminderPendingOutcome.Missing -> state.copy(
                    reminders = rows,
                    reminderPendingWrite = null,
                    reminderSnoozeId = null,
                    reminderReadError = null,
                    loading = false,
                    error = "这条提醒已不在服务端列表中，请核对后重试。",
                    feedback = null,
                )
                ReminderPendingOutcome.Unchanged -> state.copy(
                    reminders = rows,
                    reminderPendingWrite = null,
                    reminderReadError = null,
                    loading = false,
                    error = "已核对服务端：上次写请求未生效，可再次确认。",
                    feedback = null,
                )
            }
        }
        val editing = state.reminderSnoozeId
        val editorChanged = editing != null &&
            state.reminders?.find { it.id == editing } != rows.find { it.id == editing }
        return state.copy(
            reminders = rows,
            reminderReadError = null,
            reminderSnoozeId = if (editorChanged) null else editing,
            loading = false,
            error = if (editorChanged) "这条提醒已更新，请核对后再操作。" else null,
        )
    }

    private fun Exception.isAmbiguousReminderWrite(): Boolean {
        if (this is NativeWorkbenchRequestException) return false
        if (this is retrofit2.HttpException) return code() == 504
        if (this is java.io.IOException) {
            return when (this) {
                is java.net.ConnectException -> false
                is java.net.UnknownHostException -> false
                is java.net.NoRouteToHostException -> false
                is javax.net.ssl.SSLHandshakeException -> false
                else -> true
            }
        }
        return true
    }

    private fun NativeReminderPendingWrite.outcome(rows: List<NativeReminderAction>): ReminderPendingOutcome {
        val row = rows.find { it.id == id } ?: return ReminderPendingOutcome.Missing
        val status = row.status.lowercase(java.util.Locale.ROOT)
        val requested = requestedScheduledAt
        if (restore) {
            if (status == "open") return ReminderPendingOutcome.Applied
        } else if (requested == null) {
            if (status == "dismissed") return ReminderPendingOutcome.Applied
        } else if (status == "snoozed" && sameReminderInstant(row.scheduledAt, requested)) {
            return ReminderPendingOutcome.Applied
        }
        val unchanged = row.status.equals(baselineStatus, ignoreCase = true) &&
            sameReminderInstant(row.scheduledAt, baselineScheduledAt)
        return if (unchanged) ReminderPendingOutcome.Unchanged else ReminderPendingOutcome.ChangedElsewhere
    }

    private fun sameReminderInstant(left: String, right: String): Boolean {
        val leftInstant = runCatching { java.time.Instant.parse(left) }.getOrNull()
        val rightInstant = runCatching { java.time.Instant.parse(right) }.getOrNull()
        return if (leftInstant != null && rightInstant != null) leftInstant == rightInstant else left == right
    }

    private fun reminderFailure(operation: String, error: Exception): String {
        val http = (error as? retrofit2.HttpException)?.code()
        timber.log.Timber.w("Reminder %s failed: %s", operation, http ?: error.javaClass.simpleName)
        return when {
            http != null -> "服务器返回 HTTP $http。"
            error is NativeWorkbenchRequestException -> error.message ?: "服务端未能完成请求。"
            error is java.io.IOException -> "无法连接服务器，请检查网络后重试。"
            else -> "提醒请求失败，请重试。"
        }
    }

    fun openConfirmation(id: String) {
        val binding = requireLoadedBindingOrShowError() ?: return
        if (_state.value.section != NativeWorkbenchSection.Confirmations) return
        _state.value = _state.value.copy(
            selectedConfirmationId = id,
            confirmationDetail = null,
            loadingConfirmationDetail = true,
            error = null,
        )
        viewModelScope.launch {
            try {
                val detail = binding.repository.loadConfirmation(id)
                updateIfCurrent(binding) {
                    if (it.section == NativeWorkbenchSection.Confirmations &&
                        it.selectedConfirmationId == id
                    ) {
                        it.copy(confirmationDetail = detail, loadingConfirmationDetail = false)
                    } else {
                        it
                    }
                }
                if (!sessionGuard.canApply(binding.session)) clearStaleSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else if (_state.value.selectedConfirmationId == id) {
                    _state.value = _state.value.copy(
                        loadingConfirmationDetail = false,
                        error = e.workbenchMessage(),
                    )
                }
            }
        }
    }

    fun closeConfirmationDetail() {
        _state.value = _state.value.copy(
            selectedConfirmationId = null,
            confirmationDetail = null,
            loadingConfirmationDetail = false,
        )
    }

    fun rejectConfirmation(confirmation: NativeOperationConfirmation) {
        if (confirmation.status != 0 ||
            _state.value.confirmations.none { it.id == confirmation.id && it.status == 0 }
        ) return
        mutate("拒绝待确认操作") { binding ->
            binding.repository.rejectConfirmation(confirmation.id)
            val confirmations = try {
                binding.repository.loadPendingConfirmations()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                updateIfCurrent(binding) {
                    it.copy(
                        confirmations = it.confirmations.filterNot { item ->
                            item.id == confirmation.id
                        },
                        selectedConfirmationId = null,
                        confirmationDetail = null,
                        loadingConfirmationDetail = false,
                        error = "拒绝已提交，但列表刷新失败：${e.workbenchMessage()}",
                    )
                }
                return@mutate "待确认操作已拒绝"
            }
            updateIfCurrent(binding) {
                it.copy(
                    confirmations = confirmations,
                    selectedConfirmationId = null,
                    confirmationDetail = null,
                    loadingConfirmationDetail = false,
                )
            }
            "待确认操作已拒绝"
        }
    }

    fun archiveHabit(habit: NativeHabit) {
        if (_state.value.habits.none { it.id == habit.id }) return
        mutate("归档习惯") { binding ->
            val archived = binding.repository.archiveHabit(habit.id)
            updateIfCurrent(binding) {
                it.copy(habits = it.habits.map { current ->
                    if (current.id == archived.id) archived else current
                })
            }
            "习惯已归档"
        }
    }

    private fun loadTasks(showLoading: Boolean = true) {
        refreshJob?.cancel()
        val generation = ++taskListGeneration
        val binding = requireLoadedBindingOrShowError() ?: run {
            _state.value = _state.value.copy(taskLoadingMore = false)
            return
        }
        val query = _state.value
        val search = query.search
        val statuses = query.taskStatuses.toList()
        val sameQuery = loadedTaskQuery == TaskQuery(search, statuses)
        _state.value = _state.value.copy(
            loading = showLoading,
            error = null,
            taskLoadedPage = if (sameQuery) query.taskLoadedPage else 0,
            taskTotalPages = if (sameQuery) query.taskTotalPages else 0,
            taskLoadingMore = false,
            taskLoadMoreError = null,
        )
        refreshJob = viewModelScope.launch {
            try {
                val tasks = binding.repository.loadTasks(
                    search,
                    statuses,
                    pageNumber = 1,
                )
                if (generation != taskListGeneration) return@launch
                updateIfCurrent(binding) {
                    it.copy(
                        tasks = tasks.items,
                        taskTotal = tasks.totalCount,
                        taskLoadedPage = tasks.page,
                        taskTotalPages = tasks.totalPages,
                        taskLoadingMore = false,
                        taskLoadMoreError = null,
                        loading = false,
                    )
                }
                loadedTaskQuery = TaskQuery(search, statuses)
                if (!sessionGuard.canApply(binding.session)) clearStaleSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else if (generation == taskListGeneration) {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = e.workbenchMessage()
                    )
                }
            }
        }
    }

    fun loadMoreTasks() {
        val state = _state.value
        if (state.section != NativeWorkbenchSection.Tasks || state.loading || state.busyAction != null || state.taskLoadingMore ||
            state.taskLoadedPage < 1 || state.taskLoadedPage >= state.taskTotalPages
        ) return
        val binding = requireLoadedBindingOrShowError() ?: return
        val generation = taskListGeneration
        val nextPage = state.taskLoadedPage + 1
        val search = state.search
        val statuses = state.taskStatuses.toList()
        _state.value = state.copy(taskLoadingMore = true, taskLoadMoreError = null)
        refreshJob = viewModelScope.launch {
            try {
                val page = try {
                    binding.repository.loadTasks(search, statuses, pageNumber = nextPage)
                } catch (e: NativeTaskPageInvalidatedException) {
                    reloadTaskRange(binding, generation, search, statuses, nextPage)
                    return@launch
                }
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                    return@launch
                }
                val current = _state.value
                if (generation != taskListGeneration || current.section != NativeWorkbenchSection.Tasks ||
                    current.search != search || current.taskStatuses != statuses ||
                    current.taskLoadedPage + 1 != nextPage
                ) return@launch
                if (page.totalCount != current.taskTotal || page.totalPages != current.taskTotalPages) {
                    reloadTaskRange(binding, generation, search, statuses, nextPage)
                    return@launch
                }
                _state.value = current.copy(
                    tasks = appendTaskPage(current.tasks, page.items),
                    taskTotal = page.totalCount,
                    taskLoadedPage = page.page,
                    taskTotalPages = page.totalPages,
                    taskLoadingMore = false,
                    taskLoadMoreError = null,
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else {
                    val current = _state.value
                    if (generation == taskListGeneration && current.section == NativeWorkbenchSection.Tasks &&
                        current.search == search && current.taskStatuses == statuses
                    ) {
                        _state.value = current.copy(
                            taskLoadingMore = false,
                            taskLoadMoreError = e.workbenchMessage(),
                        )
                    }
                }
            }
        }
    }

    private suspend fun reloadTaskRange(
        binding: BoundWorkbench,
        generation: Long,
        search: String,
        statuses: List<String>,
        targetPage: Int,
    ) {
        val tasks = loadTaskRange(binding.repository, search, statuses, targetPage)
        if (!sessionGuard.canApply(binding.session)) {
            clearStaleSession()
            return
        }
        val current = _state.value
        if (generation != taskListGeneration || current.section != NativeWorkbenchSection.Tasks ||
            current.search != search || current.taskStatuses != statuses
        ) return
        _state.value = current.copy(
            tasks = tasks.items,
            taskTotal = tasks.totalCount,
            taskLoadedPage = tasks.page,
            taskTotalPages = tasks.totalPages,
            taskLoadingMore = false,
            taskLoadMoreError = null,
        )
    }

    private fun loadKnowledge(showLoading: Boolean = true) {
        refreshJob?.cancel()
        val binding = requireLoadedBindingOrShowError() ?: return
        if (showLoading) _state.value = _state.value.copy(loading = true, error = null)
        refreshJob = viewModelScope.launch {
            try {
                val categories = binding.repository.loadCategoryTree()
                val apps = binding.repository.loadKnowledgeApps(_state.value.search)
                updateIfCurrent(binding) {
                    it.copy(categories = categories, apps = apps, loading = false)
                }
                if (!sessionGuard.canApply(binding.session)) clearStaleSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = e.workbenchMessage()
                    )
                }
            }
        }
    }

    private fun loadQuickNotes(showLoading: Boolean = true) {
        refreshJob?.cancel()
        val binding = requireLoadedBindingOrShowError() ?: return
        if (showLoading) _state.value = _state.value.copy(loading = true, error = null)
        refreshJob = viewModelScope.launch {
            try {
                val notes = binding.quickNotes.load(_state.value.search)
                updateIfCurrent(binding) {
                    it.copy(
                        quickNotes = notes.items,
                        quickNoteTotal = notes.totalCount,
                        loading = false,
                    )
                }
                if (!sessionGuard.canApply(binding.session)) clearStaleSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = e.workbenchMessage()
                    )
                }
            }
        }
    }

    private fun loadDevices(showLoading: Boolean = true) {
        refreshJob?.cancel()
        val binding = requireLoadedBindingOrShowError() ?: return
        if (showLoading) _state.value = _state.value.copy(loading = true, error = null)
        refreshJob = viewModelScope.launch {
            try {
                val devices = binding.repository.loadDevices(_state.value.deviceSort)
                updateIfCurrent(binding) {
                    it.copy(devices = devices, loading = false)
                }
                if (!sessionGuard.canApply(binding.session)) clearStaleSession()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else {
                    _state.value = _state.value.copy(
                        loading = false,
                        error = e.workbenchMessage()
                    )
                }
            }
        }
    }

    private suspend fun loadTaskRange(
        repository: NativeWorkbenchRepository,
        search: String,
        statuses: List<String>,
        targetPage: Int,
    ): NativeTaskPage {
        var restartsRemaining = 1
        while (true) {
            var pageNumber = 1
            var totalCount = 0
            var totalPages = 0
            var loadedPage = 0
            var tasks = emptyList<TaskResponse>()
            try {
                while (pageNumber <= targetPage) {
                    currentCoroutineContext().ensureActive()
                    val page = repository.loadTasks(search, statuses, pageNumber = pageNumber)
                    if (loadedPage > 0 &&
                        (page.totalCount != totalCount || page.totalPages != totalPages)
                    ) {
                        throw NativeTaskPageInvalidatedException()
                    }
                    tasks = appendTaskPage(tasks, page.items)
                    totalCount = page.totalCount
                    totalPages = page.totalPages
                    loadedPage = page.page
                    if (page.page >= page.totalPages || page.items.isEmpty()) break
                    pageNumber++
                }
                return NativeTaskPage(tasks, totalCount, totalPages, loadedPage)
            } catch (e: NativeTaskPageInvalidatedException) {
                if (restartsRemaining == 0) throw e
                restartsRemaining--
            }
        }
    }

    private suspend fun refreshCurrent(binding: BoundWorkbench, showLoading: Boolean) {
        if (showLoading) _state.value = _state.value.copy(loading = true)
        val taskSearch = _state.value.search
        val taskStatuses = _state.value.taskStatuses.toList()
        try {
            when (_state.value.section) {
                NativeWorkbenchSection.Today -> {
                    val tasks = binding.repository.loadTasks(statuses = NativeTaskStatusFilter.unfinished)
                    val events = binding.repository.loadEvents(LocalDate.now())
                    var usageError: String? = null
                    val mobileSummary = try {
                        binding.repository.loadTodayUsage(LocalDate.now())
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        usageError = e.workbenchMessage()
                        null
                    }
                    val today = LocalDate.now()
                    updateIfCurrent(binding) {
                        it.copy(
                            tasks = todayTasks(
                                tasks.items,
                                today,
                                java.time.ZoneId.systemDefault()
                            ),
                            taskTotal = tasks.totalCount,
                            events = events.items,
                            eventTotal = events.totalCount,
                            mobileSummary = mobileSummary,
                            mobileSummaryError = usageError,
                            loading = false,
                        )
                    }
                }
                NativeWorkbenchSection.Tasks -> {
                    val targetPage = _state.value.taskLoadedPage.coerceAtLeast(1)
                    val generation = ++taskListGeneration
                    _state.value = _state.value.copy(
                        taskLoadingMore = false,
                        taskLoadMoreError = null,
                    )
                    val tasks = loadTaskRange(
                        binding.repository,
                        taskSearch,
                        taskStatuses,
                        targetPage = targetPage,
                    )
                    if (generation != taskListGeneration || !sessionGuard.canApply(binding.session)) return
                    updateIfCurrent(binding) {
                        it.copy(
                            tasks = tasks.items,
                            taskTotal = tasks.totalCount,
                            taskLoadedPage = tasks.page,
                            taskTotalPages = tasks.totalPages,
                            loading = false,
                        )
                    }
                    loadedTaskQuery = TaskQuery(taskSearch, taskStatuses)
                }
                NativeWorkbenchSection.Calendar -> {
                    readCalendar(binding, CalendarRead.Refresh)
                    return
                }
                NativeWorkbenchSection.Devices -> {
                    val devices = binding.repository.loadDevices(_state.value.deviceSort)
                    updateIfCurrent(binding) {
                        it.copy(devices = devices, loading = false)
                    }
                }
                NativeWorkbenchSection.Knowledge -> {
                    val categories = binding.repository.loadCategoryTree()
                    val apps = binding.repository.loadKnowledgeApps(_state.value.search)
                    updateIfCurrent(binding) {
                        it.copy(categories = categories, apps = apps, loading = false)
                    }
                }
                NativeWorkbenchSection.Diagnostics -> {
                    val status = binding.repository.loadSystemStatus()
                    updateIfCurrent(binding) {
                        it.copy(systemStatus = status, loading = false)
                    }
                }
                NativeWorkbenchSection.QuickNotes -> {
                    val notes = binding.quickNotes.load(_state.value.search)
                    updateIfCurrent(binding) {
                        it.copy(
                            quickNotes = notes.items,
                            quickNoteTotal = notes.totalCount,
                            loading = false,
                        )
                    }
                }
                NativeWorkbenchSection.Reminders -> {
                    readReminders(binding)
                    return
                }
                NativeWorkbenchSection.Confirmations -> {
                    val confirmations = binding.repository.loadPendingConfirmations()
                    updateIfCurrent(binding) {
                        it.copy(
                            confirmations = confirmations,
                            selectedConfirmationId = null,
                            confirmationDetail = null,
                            loadingConfirmationDetail = false,
                            loading = false,
                        )
                    }
                }
                NativeWorkbenchSection.Habits -> {
                    val habits = binding.repository.loadHabits()
                    updateIfCurrent(binding) {
                        it.copy(habits = habits, loading = false)
                    }
                }
                NativeWorkbenchSection.ComputerUsage -> {
                    val from = _state.value.computerUsageFrom.ifBlank { LocalDate.now().toString() }
                    val to = _state.value.computerUsageTo.ifBlank { from }
                    val deviceId = _state.value.computerUsageDeviceId
                    val page = _state.value.computerUsagePage
                    val typeFilter = _state.value.computerUsageTypeFilter
                    val requestVersion = ++computerUsageRequestVersion
                    val result = binding.computerUsage.load(
                        from, to, deviceId, page, typeFilter,
                    )
                    updateIfCurrent(binding) {
                        if (it.section == NativeWorkbenchSection.ComputerUsage &&
                            requestVersion == computerUsageRequestVersion
                        ) it.copy(
                            computerUsage = result,
                            computerUsageDevices = result.devices,
                            computerUsageFrom = from,
                            computerUsageTo = to,
                            selectedComputerRecordIndex = null,
                            loading = false,
                        ) else it
                    }
                }
            }
            if (!sessionGuard.canApply(binding.session)) clearStaleSession()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (!sessionGuard.canApply(binding.session)) {
                clearStaleSession()
            } else {
                _state.value = _state.value.copy(
                    loading = false,
                    error = "操作已完成，但列表刷新失败：${e.workbenchMessage()}"
                )
            }
        }
    }

    private fun mutate(
        action: String,
        editorSession: NativeWorkbenchSession? = null,
        block: suspend (BoundWorkbench) -> String?,
    ) {
        if (_state.value.busyAction != null) return
        val binding = if (editorSession == null) {
            requireLoadedBindingOrShowError()
        } else {
            requireEditorBindingOrShowError(editorSession)
        } ?: return
        _state.value = _state.value.copy(busyAction = action, error = null, feedback = null)
        viewModelScope.launch {
            try {
                val feedback = block(binding)
                if (sessionGuard.canApply(binding.session)) {
                    _state.value = _state.value.copy(busyAction = null, feedback = feedback)
                } else {
                    clearStaleSession()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (!sessionGuard.canApply(binding.session)) {
                    clearStaleSession()
                } else {
                    _state.value = _state.value.copy(
                        busyAction = null,
                        error = e.workbenchMessage()
                    )
                }
            }
        }
    }

    private fun bind(session: NativeWorkbenchSession): BoundWorkbench {
        val api = transport.apiFor(session)
        return BoundWorkbench(
            session = session,
            repository = repository.boundTo(api),
            quickNotes = legacyQuickNotes.boundTo(api),
            computerUsage = ComputerUsageRepository(api),
        )
    }

    private fun requireLoadedBindingOrShowError(): BoundWorkbench? = try {
        bind(sessionGuard.requireLoadedSession())
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        clearStaleSession()
        _state.value = _state.value.copy(error = e.workbenchMessage())
        null
    }

    private fun requireEditorBindingOrShowError(
        editorSession: NativeWorkbenchSession,
    ): BoundWorkbench? = try {
        if (!sessionGuard.isLoadedSession(editorSession) || !sessionGuard.canApply(editorSession)) {
            throw UploadSessionChangedException()
        }
        bind(editorSession)
    } catch (e: Exception) {
        if (e is CancellationException) throw e
        _state.value = _state.value.copy(
            error = "编辑期间账号或服务器已切换；旧草稿已保留且不能提交，请关闭后重新打开。"
        )
        null
    }

    private fun updateIfCurrent(
        binding: BoundWorkbench,
        transform: (NativeWorkbenchUiState) -> NativeWorkbenchUiState,
    ) {
        if (sessionGuard.canApply(binding.session)) {
            _state.value = transform(_state.value)
        }
    }

    private fun clearStaleSession() {
        clearAccountScopedData(error = "账号或服务器已切换，旧页面数据已清除，请重新加载。")
    }

    private fun clearAccountScopedData(error: String? = null) {
        taskListGeneration++
        loadedTaskQuery = null
        _state.value = NativeWorkbenchUiState(
            section = _state.value.section,
            reminderOffline = _state.value.reminderOffline,
            calendarView = initialCalendarView(),
            calendarLayers = _state.value.calendarLayers,
            calendarNavigationId = _state.value.calendarNavigationId + 1,
            search = _state.value.search,
            deviceSort = _state.value.deviceSort,
            computerUsage = null,
            computerUsageDevices = emptyList(),
            selectedComputerRecordIndex = null,
            error = error,
        )
    }
}

internal fun appendTaskPage(
    current: List<TaskResponse>,
    nextPage: List<TaskResponse>,
): List<TaskResponse> {
    val merged = LinkedHashMap<String, TaskResponse>(current.size + nextPage.size)
    current.forEach { merged[it.id] = it }
    nextPage.forEach { merged[it.id] = it }
    return merged.values.toList()
}

private fun Throwable.workbenchMessage(): String {
    val message = when (this) {
        is NativeWorkbenchRequestException -> message
        else -> message
    }.orEmpty().trim()
    return message.ifEmpty { "操作失败，请稍后重试。" }.take(240)
}
