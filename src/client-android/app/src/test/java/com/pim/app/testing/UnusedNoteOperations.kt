package com.pim.app.testing

import com.pim.core.contract.*
import com.pim.core.network.ApiService
import okhttp3.RequestBody

/** Legacy endpoint fixtures must fail if they unexpectedly start any native-note network work. */
internal interface UnusedNoteOperations : ApiService {
    override suspend fun search(
        query: String,
        type: String?,
        scope: String?,
        match: String?,
        sort: String?,
        page: Int?,
        pageSize: Int?,
        noteFields: String?,
        resultSetRevision: String?,
    ): GlobalSearchResultApiResponse = error("Unexpected global search")

    suspend fun search(
        query: String,
        type: String?,
        scope: String?,
        match: String?,
        sort: String?,
        page: Int?,
        pageSize: Int?,
    ): GlobalSearchResultApiResponse = error("Unexpected legacy search")

    override suspend fun getCalendarLayers(
        start: String,
        end: String,
        layers: String?,
        outlookOnly: Boolean?,
        timezone: String?,
    ): CalendarLayerResponseApiResponse = error("Unexpected calendar layer read")
    override suspend fun createCalendar(request: CreateCalendarRequest): CalendarResponseApiResponse =
        error("Unexpected calendar create")
    override suspend fun createEvent(request: CreateEventRequest): EventResponseApiResponse =
        error("Unexpected event create")

    override suspend fun getTasksPaged(
        inbox: Boolean?,
        search: String?,
        calendarId: String?,
        status: List<String>?,
        priority: Int?,
        plannedFrom: String?,
        plannedTo: String?,
        dueFrom: String?,
        dueTo: String?,
        page: Int?,
        pageSize: Int?
    ): TaskResponsePagedResultApiResponse = error("Unexpected paged task read")
    override suspend fun createTask(request: CreateTaskRequest): TaskResponseApiResponse =
        error("Unexpected task create")
    override suspend fun getTaskBooks(): TaskBookDtoIReadOnlyListApiResponse = error("Unexpected task-book read")
    override suspend fun createTaskBook(request: CreateTaskBookRequest): TaskBookDtoApiResponse = error("Unexpected task-book create")
    override suspend fun createAdminUser(request: CreateUserRequest): AdminUserDtoApiResponse =
        error("Unexpected admin user create")
    override suspend fun getAdminUsers(): AdminUserDtoIReadOnlyListApiResponse =
        error("Unexpected admin user list")
    override suspend fun updateAdminUserRole(
        id: String,
        request: UpdateUserRoleRequest,
    ): AdminUserDtoApiResponse = error("Unexpected admin role update")
    override suspend fun updateAdminUserStatus(
        id: String,
        request: UpdateUserStatusRequest,
    ): AdminUserDtoApiResponse = error("Unexpected admin status update")
    override suspend fun getManagedDevices(sortBy: String?): DeviceListDtoIReadOnlyListApiResponse = error("Unexpected device list")
    override suspend fun sendEndpointNotificationAction(
        deviceId: String,
        request: EndpointNotificationActionRequest,
    ): EndpointNotificationActionResponseApiResponse = error("Unexpected endpoint notification action")
    override suspend fun getNotificationCapabilities(): NotificationCapabilitiesDtoApiResponse = error("Unexpected notification capabilities read")
    override suspend fun getNotificationPreferences(deviceId: String): NotificationPreferenceDtoApiResponse = error("Unexpected notification preferences read")
    override suspend fun updateNotificationPreferences(
        deviceId: String,
        request: UpdateNotificationPreferencesRequest,
    ): NotificationPreferenceDtoApiResponse = error("Unexpected notification preferences update")
    override suspend fun upsertNotificationSubscription(
        request: CreateNotificationSubscriptionRequest,
    ): NotificationSubscriptionDtoApiResponse = error("Unexpected notification subscription")
    override suspend fun revokeCurrentNotificationSubscription(
        request: RevokeCurrentNotificationSubscriptionRequest,
    ): NotificationSubscriptionRevokeResponseApiResponse = error("Unexpected notification subscription revoke")
    override suspend fun getNotifications(
        deviceId: String,
        limit: Int,
        before: Long?,
    ): NotificationListResponseApiResponse = error("Unexpected notification list read")
    override suspend fun getNotification(
        id: String,
        deviceId: String,
    ): NotificationDtoApiResponse = error("Unexpected notification read")
    override suspend fun markNotificationRead(id: String): NotificationReadResponseApiResponse = error("Unexpected notification read receipt")
    override suspend fun markAllNotificationsRead(): NotificationReadAllResponseApiResponse = error("Unexpected notification read-all receipt")
    override suspend fun dismissNotification(
        id: String,
        deviceId: String,
    ): NotificationDismissResponseApiResponse = error("Unexpected notification dismiss")
    override suspend fun markNotificationClicked(
        id: String,
        deviceId: String,
    ): NotificationClickedResponseApiResponse = error("Unexpected notification click receipt")
    override suspend fun markNotificationLocalPostAccepted(
        id: String,
        deviceId: String,
    ): NotificationLocalPostAcceptedResponseApiResponse = error("Unexpected local notification post receipt")
    override suspend fun getPcDetail(
        dateFrom: String?,
        dateTo: String?,
        deviceId: String?,
        eventType: String?,
        domain: String?,
        title: String?,
        url: String?,
        view: String?,
        page: Int,
        pageSize: Int,
    ): TypedDetailQueryResponseApiResponse = error("Unexpected computer-usage detail")
    override suspend fun getBrowserUsageSummary(
        date: String?,
        from: String?,
        to: String?,
    ): SiteSummaryDtoApiResponse = error("Unexpected browser-usage summary")
    override suspend fun getBrowserUsageDaily(
        date: String?,
        from: String?,
        to: String?,
    ): SiteDailyRowDtoListApiResponse = error("Unexpected browser-usage daily rows")
    override suspend fun getBrowserUsageTimeline(date: String): SiteTimelineRowDtoListApiResponse =
        error("Unexpected browser-usage timeline")
    override suspend fun renameManagedDevice(deviceId: String, request: DeviceRenameRequest): DeviceDtoApiResponse = error("Unexpected device rename")
    override suspend fun getManagedDeviceDeletePreview(deviceId: String): DeviceDeletePreviewDtoApiResponse = error("Unexpected device delete preview")
    override suspend fun deleteManagedDevice(deviceId: String): DeviceDeleteResultDtoApiResponse = error("Unexpected device delete")
    override suspend fun getKnowledgeCategoryTree(): CategoryTreeNodeListApiResponse = error("Unexpected category tree")
    override suspend fun saveKnowledgeCategory(request: CategorySaveRequest): CategoryTreeNodeApiResponse = error("Unexpected category save")
    override suspend fun deleteKnowledgeCategory(id: String): StringApiResponse = error("Unexpected category delete")
    override suspend fun getAppKnowledgeApps(search: String?): AppKnowledgeAppDtoListApiResponse = error("Unexpected app knowledge list")
    override suspend fun getAppKnowledgeContexts(appId: String): AppKnowledgeContextDtoListApiResponse = error("Unexpected app knowledge contexts")
    override suspend fun saveAppKnowledgeContext(request: SaveAppKnowledgeContextRequest): AppKnowledgeContextDtoApiResponse = error("Unexpected app knowledge save")
    override suspend fun deleteAppKnowledgeContext(id: String): StringApiResponse = error("Unexpected app knowledge delete")
    override suspend fun getQuickNotes(status: String?, search: String?, page: Int?, pageSize: Int?): QuickNoteListItemDtoPagedResultApiResponse = error("Unexpected quick-note list")
    override suspend fun createQuickNote(request: CreateQuickNoteRequest): QuickNoteDetailDtoApiResponse = error("Unexpected quick-note create")
    override suspend fun getQuickNote(id: String): QuickNoteDetailDtoApiResponse = error("Unexpected quick-note read")
    override suspend fun updateQuickNote(id: String, request: UpdateQuickNoteRequest): QuickNoteDetailDtoApiResponse = error("Unexpected quick-note update")
    override suspend fun deleteQuickNote(id: String): StringApiResponse = error("Unexpected quick-note delete")
    override suspend fun archiveQuickNote(id: String): QuickNoteDetailDtoApiResponse = error("Unexpected quick-note archive")
    override suspend fun processQuickNote(id: String): QuickNoteDetailDtoApiResponse = error("Unexpected quick-note process")
    override suspend fun restoreQuickNote(id: String, request: RestoreQuickNoteRequest): QuickNoteDetailDtoApiResponse = error("Unexpected quick-note restore")
    override suspend fun getReminders(): ReminderResponseIReadOnlyListApiResponse = error("Unexpected reminder list")
    override suspend fun dismissReminder(id: String): ReminderResponseApiResponse = error("Unexpected reminder dismiss")
    override suspend fun restoreReminder(id: String): ReminderResponseApiResponse = error("Unexpected reminder restore")
    override suspend fun snoozeReminder(id: String, scheduledAt: String): ReminderResponseApiResponse = error("Unexpected reminder snooze")
    override suspend fun getHabits(): HabitRoutineDtoIReadOnlyListApiResponse = error("Unexpected habit list")
    override suspend fun archiveHabit(id: String): HabitRoutineDtoApiResponse = error("Unexpected habit archive")
    override suspend fun getPendingOperationConfirmations(): OperationConfirmationDtoIReadOnlyListApiResponse = error("Unexpected confirmation list")
    override suspend fun getOperationConfirmation(id: String): OperationConfirmationDtoApiResponse = error("Unexpected confirmation detail")
    override suspend fun rejectOperationConfirmation(id: String): OperationConfirmationDtoApiResponse = error("Unexpected confirmation rejection")
    override suspend fun listNoteTaskSuggestions(noteId: String): NoteTaskSuggestionListDtoApiResponse = error("Unexpected task-suggestion list")
    override suspend fun startNoteTaskSuggestionExtraction(request: StartNoteTaskSuggestionExtractionRequest): NoteTaskSuggestionExtractionDtoApiResponse = error("Unexpected task-suggestion extraction")
    override suspend fun getNoteTaskSuggestionExtraction(id: String): NoteTaskSuggestionExtractionDtoApiResponse = error("Unexpected task-suggestion extraction read")
    override suspend fun getNoteTaskSuggestion(id: String): NoteTaskSuggestionDtoApiResponse = error("Unexpected task-suggestion read")
    override suspend fun updateNoteTaskSuggestion(id: String, request: UpdateNoteTaskSuggestionRequest): NoteTaskSuggestionDtoApiResponse = error("Unexpected task-suggestion update")
    override suspend fun confirmNoteTaskSuggestion(id: String, request: ConfirmNoteTaskSuggestionRequest): NoteTaskSuggestionDtoApiResponse = error("Unexpected task-suggestion confirmation")
    override suspend fun dismissNoteTaskSuggestion(id: String, request: DismissNoteTaskSuggestionRequest): NoteTaskSuggestionDtoApiResponse = error("Unexpected task-suggestion dismissal")
    override suspend fun getSystemStatus(): SystemStatusDetailDtoApiResponse = error("Unexpected system status")
    override suspend fun beginNoteMaterialUpload(request: BeginNoteMaterialUploadRequest): NoteMaterialUploadDtoApiResponse = error("Unexpected note upload")
    override suspend fun listNativeNotes(offset: Int, limit: Int): NativeNotePageDtoApiResponse = error("Unexpected cloud note list")
    override suspend fun listNativeNoteMcpNotes(
        status: String?,
        offset: Int,
        limit: Int,
    ): NativeNoteMcpPageDtoApiResponse = error("Unexpected native-note MCP list")
    override suspend fun listNativeNoteDirectory(
        folderId: String?,
        includeDescendants: Boolean,
        offset: Int,
        limit: Int,
        sort: String?,
        cursor: String?,
    ): NativeNoteDirectoryPageDtoApiResponse = error("Unexpected native-note directory read")
    override suspend fun setNativeNoteMarkers(
        noteId: String,
        request: SetNativeNoteMarkersRequest,
    ): NativeNoteOrganizationDtoApiResponse = error("Unexpected native-note marker update")
    override suspend fun moveNativeNoteFolder(
        folderId: String,
        request: MoveNativeNoteFolderRequest,
    ): NativeNoteFolderDtoApiResponse = error("Unexpected native-note folder move")
    override suspend fun previewDeleteNativeNoteFolder(
        folderId: String,
    ): NativeNoteFolderDeletePreviewDtoApiResponse = error("Unexpected native-note folder delete preview")
    override suspend fun previewRestoreNativeNoteFolder(
        folderId: String,
        expectedDeletedAt: String,
    ): NativeNoteFolderRestorePreviewDtoApiResponse = error("Unexpected native-note folder restore preview")
    override suspend fun restoreNativeNoteFolder(
        folderId: String,
        request: RestoreNativeNoteFolderRequest,
    ): NativeNoteFolderRecycleDtoApiResponse = error("Unexpected native-note folder restore")
    override suspend fun moveNativeNoteToFolder(
        noteId: String,
        request: MoveNativeNoteToFolderRequest,
    ): NativeNoteFolderAssignmentDtoApiResponse = error("Unexpected native-note folder assignment")
    override suspend fun setNativeNoteTags(
        noteId: String,
        request: SetNativeNoteTagsRequest,
    ): NativeNoteTagAssignmentDtoApiResponse = error("Unexpected native-note tag assignment")
    override suspend fun renameNativeNoteFolder(
        folderId: String,
        request: RenameNativeNoteFolderRequest,
    ): NativeNoteFolderDtoApiResponse = error("Unexpected native-note folder rename")
    override suspend fun renameNativeNoteTag(
        tagId: String,
        request: RenameNativeNoteTagRequest,
    ): NativeNoteTagDtoApiResponse = error("Unexpected native-note tag rename")
    override suspend fun previewRestoreNativeNoteTag(
        tagId: String,
        expectedDeletedAt: String,
    ): NativeNoteTagRestorePreviewDtoApiResponse = error("Unexpected native-note tag restore preview")
    override suspend fun recycleNativeNote(
        noteId: String,
        request: NativeNoteMcpRecycleRequest,
    ): NativeNoteMcpRecycleDtoNativeNoteMcpOperationResultDtoApiResponse =
        error("Unexpected native-note recycle")
    override suspend fun restoreNativeNote(
        noteId: String,
        request: NativeNoteMcpRecycleRequest,
    ): NativeNoteMcpRecycleDtoNativeNoteMcpOperationResultDtoApiResponse =
        error("Unexpected native-note restore")
    override suspend fun permanentlyDeleteNativeNote(noteId: String): NativeNoteDeletedItemApiResponse =
        error("Unexpected native-note permanent delete")
    override suspend fun listNativeNoteFolders(): NativeNoteFolderDtoIReadOnlyListApiResponse =
        error("Unexpected native-note folder list")
    override suspend fun listNativeNoteFavorites(
        offset: Int,
        limit: Int,
        sort: String?,
        cursor: String?,
    ): NativeNoteDirectoryPageDtoApiResponse = error("Unexpected native-note favorites read")
    override suspend fun getNativeNoteOrganization(noteId: String): NativeNoteOrganizationDtoApiResponse =
        error("Unexpected native-note organization read")
    override suspend fun getNativeNoteTags(noteId: String): NativeNoteTagAssignmentDtoApiResponse =
        error("Unexpected native-note tag read")
    override suspend fun listNativeNoteTags(): NativeNoteTagDtoIReadOnlyListApiResponse =
        error("Unexpected native-note tag list")
    override suspend fun listNativeNotesByTag(
        tagId: String,
        offset: Int,
        limit: Int,
        sort: String?,
        cursor: String?,
    ): NativeNoteTagBrowsePageDtoApiResponse = error("Unexpected native-note tag browse")
    override suspend fun createNativeNoteFolder(request: CreateNativeNoteFolderRequest): NativeNoteFolderDtoApiResponse =
        error("Unexpected native-note folder create")
    override suspend fun deleteNativeNoteFolder(
        folderId: String,
        expectedPreviewToken: String,
    ): NativeNoteFolderRecycleDtoApiResponse = error("Unexpected native-note folder delete")
    override suspend fun deleteNativeNoteTag(
        tagId: String,
    ): NativeNoteTagRecycleDtoApiResponse = error("Unexpected native-note tag delete")
    override suspend fun getCurrentNativeNoteVersion(noteId: String): NoteMaterialVersionDtoApiResponse = error("Unexpected cloud note current read")
    override suspend fun cloneNativeNoteVersion(sourceVersionId: String, request: CloneNoteMaterialVersionRequest): NoteMaterialUploadDtoApiResponse = error("Unexpected cloud note clone")
    override suspend fun getNoteMaterialVersion(versionId: String): NoteMaterialVersionDtoApiResponse = error("Unexpected note read")
    override suspend fun promoteNoteMaterialVersion(versionId: String, request: PromoteNoteMaterialVersionRequest): NoteMaterialUploadDtoApiResponse = error("Unexpected note promotion")
    override suspend fun downloadNoteMaterialFile(versionId: String, fileIndex: Int): retrofit2.Response<okhttp3.ResponseBody> = error("Unexpected note download")
    override suspend fun uploadNoteMaterialPart(versionId: String, fileIndex: Int, partIndex: Int, sha256: String, body: RequestBody): StringApiResponse = error("Unexpected note bytes")
    override suspend fun completeNoteMaterialUpload(versionId: String): NoteMaterialUploadDtoApiResponse = error("Unexpected note completion")
    override suspend fun getNoteProcessingStatus(noteId: String, versionId: String): NoteProcessingStatusDtoApiResponse = error("Unexpected note processing status")
    override suspend fun getNoteAsrSources(offset: Int, limit: Int): NoteAsrSourcesSnapshotDtoApiResponse = error("Unexpected ASR sources")
    override suspend fun getNoteAsrDestinations(): NoteAsrDestinationsDtoApiResponse = error("Unexpected ASR destinations")
    override suspend fun getNoteAsrRouteConfig(): NoteAsrRouteConfigDtoApiResponse = error("Unexpected ASR route config")
    override suspend fun getNoteAsrTasks(): NoteAsrTaskDtoIReadOnlyListApiResponse = error("Unexpected ASR list")
    override suspend fun startNoteAsrTask(request: StartNoteAsrRequest): NoteAsrTaskDtoApiResponse = error("Unexpected ASR start")
    override suspend fun getNoteAsrTask(taskId: String): NoteAsrTaskDtoApiResponse = error("Unexpected ASR task")
    override suspend fun getNoteAsrSegments(taskId: String, offset: Int, limit: Int): NoteAsrSegmentsDtoApiResponse = error("Unexpected ASR segments")
    override suspend fun stopNoteAsrTask(taskId: String): NoteAsrTaskDtoApiResponse = error("Unexpected ASR stop")
    override suspend fun retryNoteAsrTask(taskId: String, request: RetryNoteAsrRequest): NoteAsrTaskDtoApiResponse = error("Unexpected ASR retry")
    override suspend fun retranscribeNoteAsrSegment(taskId: String, segmentIndex: Int, request: RetryNoteAsrRequest): NoteAsrTaskDtoApiResponse = error("Unexpected ASR segment retranscription")
    override suspend fun markNoteAsrSegmentNoContent(taskId: String, segmentIndex: Int, request: NoteAsrSegmentDispositionRequest): NoteAsrTaskDtoApiResponse = error("Unexpected ASR no-content mark")
    override suspend fun restoreNoteAsrSegmentNoContent(taskId: String, segmentIndex: Int, request: NoteAsrSegmentDispositionRequest): NoteAsrTaskDtoApiResponse = error("Unexpected ASR no-content restore")
    override suspend fun resolveNoteAsrSegmentTranscript(taskId: String, segmentIndex: Int, request: NoteAsrSegmentResultRequest): NoteAsrTaskDtoApiResponse = error("Unexpected ASR transcript-result resolution")
    override suspend fun getNoteDerivedLimits(): NoteDerivedLimitsDtoApiResponse = error("Unexpected derived limits")
    override suspend fun getNoteDerivedDestinations(): NoteDerivedDestinationsDtoApiResponse = error("Unexpected derived destinations")
    override suspend fun getNoteDerivedSources(offset: Int, limit: Int): NoteAsrSourcesDtoApiResponse = error("Unexpected derived sources")
    override suspend fun getNoteDerivedTasks(noteId: String?): NoteDerivedTaskDtoIReadOnlyListApiResponse = error("Unexpected derived list")
    override suspend fun startNoteDerivedTask(request: StartNoteDerivedTaskRequest): NoteDerivedTaskDtoApiResponse = error("Unexpected derived start")
    override suspend fun getNoteDerivedTask(taskId: String): NoteDerivedTaskDtoApiResponse = error("Unexpected derived task")
    override suspend fun getNoteDerivedSteps(taskId: String, offset: Int, limit: Int): NoteDerivedStepsDtoApiResponse = error("Unexpected derived steps")
    override suspend fun stopNoteDerivedTask(taskId: String): NoteDerivedTaskDtoApiResponse = error("Unexpected derived stop")
    override suspend fun retryNoteDerivedTask(taskId: String, request: RetryNoteDerivedTaskRequest): NoteDerivedTaskDtoApiResponse = error("Unexpected derived retry")
    override suspend fun getNoteDerivedArtifacts(noteId: String): NoteDerivedArtifactDtoIReadOnlyListApiResponse = error("Unexpected derived artifacts")
    override suspend fun getNoteDerivedArtifact(artifactId: String): NoteDerivedArtifactDtoApiResponse = error("Unexpected derived artifact")
    override suspend fun getNoteDerivedVersion(artifactId: String, versionId: String): NoteDerivedVersionDtoApiResponse = error("Unexpected derived version")
    override suspend fun getNativeNoteOperation(
        noteId: String,
        requestId: String,
    ): NativeNoteMcpOperationStatusDtoApiResponse = error("Unexpected native-note operation lookup")
    override suspend fun saveNoteDerivedManualRevision(artifactId: String, request: SaveNoteDerivedManualRevisionRequest): NoteDerivedMutationDtoApiResponse = error("Unexpected derived manual revision")
    override suspend fun selectNoteDerivedVersion(artifactId: String, request: SelectNoteDerivedVersionRequest): NoteDerivedArtifactDtoApiResponse = error("Unexpected derived select")
    override suspend fun listRecycleBin(
        domain: String?,
        search: String?,
        page: Int?,
        pageSize: Int?,
    ): UnifiedRecycleBinPageDtoApiResponse = error("Unexpected recycle-bin list")
    override suspend fun getNativeNoteBulkScope(
        request: NativeNoteBulkScopeRequest,
    ): NativeNoteBulkScopeDtoApiResponse = error("Unexpected bulk scope lookup")
    override suspend fun previewNativeNoteBulk(
        request: NativeNoteBulkPreviewRequest,
    ): NativeNoteBulkPreviewDtoApiResponse = error("Unexpected bulk preview")
    override suspend fun executeNativeNoteBulk(
        request: NativeNoteBulkExecuteRequest,
    ): NativeNoteBulkReceiptDtoApiResponse = error("Unexpected bulk execution")
    override suspend fun getNativeNoteBulkReceipt(
        operationId: String,
        attemptId: String,
    ): NativeNoteBulkReceiptDtoApiResponse = error("Unexpected bulk receipt lookup")
    override suspend fun closeNativeNoteBulkAttempt(
        operationId: String,
        attemptId: String,
    ): NativeNoteBulkReceiptDtoApiResponse = error("Unexpected bulk-attempt close")
    override suspend fun restoreRecycleBin(request: UnifiedRecycleBinRestoreRequest): UnifiedRecycleBinRestoreResponseApiResponse =
        error("Unexpected recycle-bin restore")
    override suspend fun purgeRecycleBin(request: RecycleBinPurgeRequest): RecycleBinBatchReceiptDtoApiResponse =
        error("Unexpected recycle-bin purge")

    override suspend fun login(request: LoginRequest): AuthResponseApiResponse = error("Unexpected login")
    override suspend fun refresh(request: RefreshRequest): retrofit2.Response<AuthResponseApiResponse> =
        error("Unexpected refresh")

    override suspend fun getCalendars(): CalendarResponseListApiResponse = error("Unexpected calendar list")
    override suspend fun getEvents(
        start: String,
        end: String,
        page: Int?,
        pageSize: Int?,
    ): EventResponsePagedResultApiResponse = error("Unexpected event list")
    override suspend fun updateEvent(id: String, request: UpdateEventRequest): EventResponseApiResponse =
        error("Unexpected event update")
    override suspend fun deleteEvent(id: String): OutlookWriteResultApiResponse = error("Unexpected event delete")
    override suspend fun getTasks(inbox: Boolean?): TaskResponsePagedResultApiResponse = error("Unexpected task list")
    override suspend fun updateTask(id: String, request: UpdateTaskRequest): TaskResponseApiResponse =
        error("Unexpected task update")
    override suspend fun deleteTask(id: String): CalendarOperationResultApiResponse = error("Unexpected task delete")
    override suspend fun getTaskSegments(id: String): TaskExecutionSegmentResponseIReadOnlyListApiResponse =
        error("Unexpected task segments")
    override suspend fun getTaskTimer(id: String): TaskTimerStateResponseApiResponse = error("Unexpected task timer")
    override suspend fun startTaskTimer(id: String): TaskExecutionSegmentResponseApiResponse =
        error("Unexpected task timer start")
    override suspend fun pauseTaskTimer(id: String): TaskExecutionSegmentResponseApiResponse =
        error("Unexpected task timer pause")
    override suspend fun stopTaskTimer(id: String): TaskExecutionSegmentResponseApiResponse =
        error("Unexpected task timer stop")
    override suspend fun importIcs(body: RequestBody): ImportReportApiResponse = error("Unexpected calendar import")
    override suspend fun exportIcs(start: String, end: String): okhttp3.ResponseBody =
        error("Unexpected calendar export")
    override suspend fun syncOutlook(request: OutlookSyncRequest): OutlookSyncBatchResponseApiResponse =
        error("Unexpected Outlook sync")

    override suspend fun sendHeartbeat(request: DaemonHeartbeatRequest): DaemonHeartbeatDtoApiResponse =
        error("Unexpected daemon heartbeat")
    override suspend fun sendEndpointHeartbeat(
        deviceId: String,
        request: EndpointHeartbeatRequest,
    ): EndpointStatusDtoApiResponse = error("Unexpected endpoint heartbeat")
    override suspend fun getClientLatest(): ClientShellLatestResponse = error("Unexpected client latest read")

    override suspend fun listProviders(): FileProviderDtoIReadOnlyListApiResponse = error("Unexpected file providers")
    override suspend fun listItems(
        path: String?,
        providerId: String?,
        page: Int?,
        pageSize: Int?,
        q: String?,
        sort: String?,
        order: String?,
        type: String?,
        expectedFolderId: String?,
    ): FileListResponseApiResponse = error("Unexpected file list")
    override suspend fun searchItems(
        q: String?,
        mode: String?,
        providerId: String?,
        page: Int?,
        pageSize: Int?,
    ): FileSearchResultDtoApiResponse = error("Unexpected file search")
    override suspend fun getItem(id: String): FileItemDtoApiResponse = error("Unexpected file read")
    override suspend fun getDownloadUrl(id: String): FileLinkDtoApiResponse = error("Unexpected file download URL")
    override suspend fun getText(id: String): FileTextDtoApiResponse = error("Unexpected file text read")
    override suspend fun getExtractedText(id: String, maxBytes: Int?): FileTextDtoApiResponse =
        error("Unexpected extracted text read")

    override suspend fun registerMobileDevice(request: MobileDeviceRegisterRequest): MobileDeviceDtoApiResponse =
        error("Unexpected mobile device registration")
    override suspend fun getMobileGaps(request: MobileGapRequest): MobileGapResponseApiResponse =
        error("Unexpected mobile gaps read")
    override suspend fun uploadMobileUsage(request: MobileUsageEventsUploadRequest): MobileUsageIngestResultApiResponse =
        error("Unexpected mobile usage upload")
    override suspend fun uploadMobileForensics(request: MobileForensicsUploadRequest): MobileForensicsIngestResultApiResponse =
        error("Unexpected mobile forensics upload")
    override suspend fun uploadMobileLocation(request: MobileLocationPointRequest): MobileLocationPointDtoApiResponse =
        error("Unexpected mobile location upload")
    override suspend fun uploadMobileLocationsBatch(
        request: MobileLocationPointsUploadRequest,
    ): MobileLocationPointsUploadResultApiResponse = error("Unexpected mobile location batch upload")
    override suspend fun getMobileSummary(date: String?, deviceId: String?): MobileUsageSummaryResponseApiResponse =
        error("Unexpected mobile summary read")
    override suspend fun getMobileTimeline(
        date: String?,
        deviceId: String?,
        page: Int?,
        pageSize: Int?,
    ): MobileTimelineResponseApiResponse = error("Unexpected mobile timeline read")
    override suspend fun getMobileQuality(
        date: String?,
        deviceId: String?,
        rangeStartUtc: String?,
        rangeEndUtc: String?,
    ): MobileQualityResponseApiResponse = error("Unexpected mobile quality read")
    override suspend fun getMobileLocationHistory(
        rangeStartUtc: String?,
        rangeEndUtc: String?,
        deviceId: String?,
        maxAccuracyMeters: Double,
    ): MobileLocationHistoryResponseApiResponse = error("Unexpected mobile location history read")
    override suspend fun getMobileLocationOverview(
        rangeStartUtc: String,
        rangeEndUtc: String,
        deviceId: String?,
        maxAccuracyMeters: Double,
    ): MobileLocationAnalyticsOverviewResponseApiResponse = error("Unexpected mobile location overview read")
    override suspend fun getMobileLocationTracks(
        rangeStartUtc: String,
        rangeEndUtc: String,
        deviceId: String?,
        maxAccuracyMeters: Double,
    ): MobileLocationTrackDtoIReadOnlyListApiResponse = error("Unexpected mobile location tracks read")
    override suspend fun getMobileLocationSegmentPoints(
        segmentId: String,
        rangeStartUtc: String?,
        rangeEndUtc: String?,
        timezone: String?,
        deviceId: String?,
        maxAccuracyMeters: Double,
        includeRejected: Boolean,
        cursor: String?,
        pageSize: Int?,
    ): MobileLocationSegmentPointPageDtoApiResponse = error("Unexpected mobile segment points read")
}
