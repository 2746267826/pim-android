package com.pim.core.network

import com.pim.core.contract.BeginNoteMaterialUploadRequest
import com.pim.core.contract.CloneNoteMaterialVersionRequest
import com.pim.core.contract.ConfirmNoteTaskSuggestionRequest
import com.pim.core.contract.CreateNativeNoteFolderRequest
import com.pim.core.contract.DismissNoteTaskSuggestionRequest
import com.pim.core.contract.MoveNativeNoteFolderRequest
import com.pim.core.contract.MoveNativeNoteToFolderRequest
import com.pim.core.contract.NativeNoteBulkExecuteRequest
import com.pim.core.contract.NativeNoteBulkPreviewDtoApiResponse
import com.pim.core.contract.NativeNoteBulkPreviewRequest
import com.pim.core.contract.NativeNoteBulkReceiptDtoApiResponse
import com.pim.core.contract.NativeNoteBulkScopeDtoApiResponse
import com.pim.core.contract.NativeNoteBulkScopeRequest
import com.pim.core.contract.NativeNoteDeletedItemApiResponse
import com.pim.core.contract.NativeNoteDirectoryPageDtoApiResponse
import com.pim.core.contract.NativeNoteFolderAssignmentDtoApiResponse
import com.pim.core.contract.NativeNoteFolderDeletePreviewDtoApiResponse
import com.pim.core.contract.NativeNoteFolderDtoApiResponse
import com.pim.core.contract.NativeNoteFolderDtoIReadOnlyListApiResponse
import com.pim.core.contract.NativeNoteFolderRecycleDtoApiResponse
import com.pim.core.contract.NativeNoteFolderRestorePreviewDtoApiResponse
import com.pim.core.contract.NativeNoteMcpOperationStatusDtoApiResponse
import com.pim.core.contract.NativeNoteMcpPageDtoApiResponse
import com.pim.core.contract.NativeNoteMcpRecycleDtoNativeNoteMcpOperationResultDtoApiResponse
import com.pim.core.contract.NativeNoteMcpRecycleRequest
import com.pim.core.contract.NativeNoteOrganizationDtoApiResponse
import com.pim.core.contract.NativeNotePageDtoApiResponse
import com.pim.core.contract.NativeNoteTagAssignmentDtoApiResponse
import com.pim.core.contract.NativeNoteTagBrowsePageDtoApiResponse
import com.pim.core.contract.NativeNoteTagDtoApiResponse
import com.pim.core.contract.NativeNoteTagDtoIReadOnlyListApiResponse
import com.pim.core.contract.NativeNoteTagRecycleDtoApiResponse
import com.pim.core.contract.NativeNoteTagRestorePreviewDtoApiResponse
import com.pim.core.contract.NoteAsrDestinationsDtoApiResponse
import com.pim.core.contract.NoteAsrRouteConfigDtoApiResponse
import com.pim.core.contract.NoteAsrSegmentResultRequest
import com.pim.core.contract.NoteAsrSegmentDispositionRequest
import com.pim.core.contract.NoteAsrSegmentsDtoApiResponse
import com.pim.core.contract.NoteAsrSourcesDtoApiResponse
import com.pim.core.contract.NoteAsrSourcesSnapshotDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDtoApiResponse
import com.pim.core.contract.NoteAsrTaskDtoIReadOnlyListApiResponse
import com.pim.core.contract.NoteDerivedArtifactDtoApiResponse
import com.pim.core.contract.NoteDerivedArtifactDtoIReadOnlyListApiResponse
import com.pim.core.contract.NoteDerivedDestinationsDtoApiResponse
import com.pim.core.contract.NoteDerivedLimitsDtoApiResponse
import com.pim.core.contract.NoteDerivedMutationDtoApiResponse
import com.pim.core.contract.NoteDerivedStepsDtoApiResponse
import com.pim.core.contract.NoteDerivedTaskDtoApiResponse
import com.pim.core.contract.NoteDerivedTaskDtoIReadOnlyListApiResponse
import com.pim.core.contract.NoteDerivedVersionDtoApiResponse
import com.pim.core.contract.NoteMaterialUploadDtoApiResponse
import com.pim.core.contract.NoteMaterialVersionDtoApiResponse
import com.pim.core.contract.NoteProcessingStatusDtoApiResponse
import com.pim.core.contract.NoteTaskSuggestionDtoApiResponse
import com.pim.core.contract.NoteTaskSuggestionExtractionDtoApiResponse
import com.pim.core.contract.NoteTaskSuggestionListDtoApiResponse
import com.pim.core.contract.PromoteNoteMaterialVersionRequest
import com.pim.core.contract.RenameNativeNoteFolderRequest
import com.pim.core.contract.RenameNativeNoteTagRequest
import com.pim.core.contract.RestoreNativeNoteFolderRequest
import com.pim.core.contract.RetryNoteAsrRequest
import com.pim.core.contract.RetryNoteDerivedTaskRequest
import com.pim.core.contract.SaveNoteDerivedManualRevisionRequest
import com.pim.core.contract.SelectNoteDerivedVersionRequest
import com.pim.core.contract.SetNativeNoteMarkersRequest
import com.pim.core.contract.SetNativeNoteTagsRequest
import com.pim.core.contract.StartNoteAsrRequest
import com.pim.core.contract.StartNoteDerivedTaskRequest
import com.pim.core.contract.StartNoteTaskSuggestionExtractionRequest
import com.pim.core.contract.StringApiResponse
import com.pim.core.contract.UpdateNoteTaskSuggestionRequest

import okhttp3.RequestBody
import okhttp3.ResponseBody

import retrofit2.Response
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.PATCH
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query
import retrofit2.http.Streaming

interface NativeNotesApi {
    // Fixed native-note versions. These signatures are checked against the generated contract before compilation.
    @GET("native-notes")
    suspend fun listNativeNotes(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 20
    ): NativeNotePageDtoApiResponse

    // Account-scoped note organization. These endpoints are the server source of truth for
    // folder membership and tags. The UI must not infer organization from local note files.
    @GET("native-notes/directory")
    suspend fun listNativeNoteDirectory(
        @Query("folderId") folderId: String? = null,
        @Query("includeDescendants") includeDescendants: Boolean = true,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 50,
        @Query("sort") sort: String? = null,
        @Query("cursor") cursor: String? = null,
    ): NativeNoteDirectoryPageDtoApiResponse

    @GET("native-notes/favorites")
    suspend fun listNativeNoteFavorites(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 50,
        @Query("sort") sort: String? = null,
        @Query("cursor") cursor: String? = null,
    ): NativeNoteDirectoryPageDtoApiResponse

    @PUT("native-notes/{noteId}/markers")
    suspend fun setNativeNoteMarkers(
        @Path("noteId") noteId: String,
        @Body request: SetNativeNoteMarkersRequest,
    ): NativeNoteOrganizationDtoApiResponse

    @GET("native-notes/{noteId}/organization")
    suspend fun getNativeNoteOrganization(@Path("noteId") noteId: String): NativeNoteOrganizationDtoApiResponse

    @POST("native-notes/bulk/scope")
    suspend fun getNativeNoteBulkScope(@Body request: NativeNoteBulkScopeRequest): NativeNoteBulkScopeDtoApiResponse

    @POST("native-notes/bulk/preview")
    suspend fun previewNativeNoteBulk(@Body request: NativeNoteBulkPreviewRequest): NativeNoteBulkPreviewDtoApiResponse

    @POST("native-notes/bulk/execute")
    suspend fun executeNativeNoteBulk(@Body request: NativeNoteBulkExecuteRequest): NativeNoteBulkReceiptDtoApiResponse

    @GET("native-notes/bulk/{operationId}/{attemptId}")
    suspend fun getNativeNoteBulkReceipt(
        @Path("operationId") operationId: String,
        @Path("attemptId") attemptId: String,
    ): NativeNoteBulkReceiptDtoApiResponse

    @POST("native-notes/bulk/{operationId}/{attemptId}/close")
    suspend fun closeNativeNoteBulkAttempt(
        @Path("operationId") operationId: String,
        @Path("attemptId") attemptId: String,
    ): NativeNoteBulkReceiptDtoApiResponse

    @GET("native-notes/folders")
    suspend fun listNativeNoteFolders(): NativeNoteFolderDtoIReadOnlyListApiResponse

    @POST("native-notes/folders")
    suspend fun createNativeNoteFolder(@Body request: CreateNativeNoteFolderRequest): NativeNoteFolderDtoApiResponse

    @PATCH("native-notes/folders/{folderId}")
    suspend fun renameNativeNoteFolder(
        @Path("folderId") folderId: String,
        @Body request: RenameNativeNoteFolderRequest,
    ): NativeNoteFolderDtoApiResponse

    @POST("native-notes/folders/{folderId}/move")
    suspend fun moveNativeNoteFolder(
        @Path("folderId") folderId: String,
        @Body request: MoveNativeNoteFolderRequest,
    ): NativeNoteFolderDtoApiResponse

    @GET("native-notes/folders/{folderId}/delete-preview")
    suspend fun previewDeleteNativeNoteFolder(
        @Path("folderId") folderId: String,
    ): NativeNoteFolderDeletePreviewDtoApiResponse

    @DELETE("native-notes/folders/{folderId}")
    suspend fun deleteNativeNoteFolder(
        @Path("folderId") folderId: String,
        @Query("expectedPreviewToken") expectedPreviewToken: String,
    ): NativeNoteFolderRecycleDtoApiResponse

    @GET("native-notes/folders/{folderId}/restore-preview")
    suspend fun previewRestoreNativeNoteFolder(
        @Path("folderId") folderId: String,
        @Query("expectedDeletedAt") expectedDeletedAt: String,
    ): NativeNoteFolderRestorePreviewDtoApiResponse

    @POST("native-notes/folders/{folderId}/restore")
    suspend fun restoreNativeNoteFolder(
        @Path("folderId") folderId: String,
        @Body request: RestoreNativeNoteFolderRequest,
    ): NativeNoteFolderRecycleDtoApiResponse

    @PUT("native-notes/{noteId}/folder")
    suspend fun moveNativeNoteToFolder(
        @Path("noteId") noteId: String,
        @Body request: MoveNativeNoteToFolderRequest,
    ): NativeNoteFolderAssignmentDtoApiResponse

    @GET("native-notes/tags")
    suspend fun listNativeNoteTags(): NativeNoteTagDtoIReadOnlyListApiResponse

    @GET("native-notes/{noteId}/tags")
    suspend fun getNativeNoteTags(@Path("noteId") noteId: String): NativeNoteTagAssignmentDtoApiResponse

    @PUT("native-notes/{noteId}/tags")
    suspend fun setNativeNoteTags(
        @Path("noteId") noteId: String,
        @Body request: SetNativeNoteTagsRequest,
    ): NativeNoteTagAssignmentDtoApiResponse

    @PATCH("native-notes/tags/{tagId}")
    suspend fun renameNativeNoteTag(
        @Path("tagId") tagId: String,
        @Body request: RenameNativeNoteTagRequest,
    ): NativeNoteTagDtoApiResponse

    @DELETE("native-notes/tags/{tagId}")
    suspend fun deleteNativeNoteTag(@Path("tagId") tagId: String): NativeNoteTagRecycleDtoApiResponse

    @GET("native-notes/tags/{tagId}/directory")
    suspend fun listNativeNotesByTag(
        @Path("tagId") tagId: String,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 50,
        @Query("sort") sort: String? = null,
        @Query("cursor") cursor: String? = null,
    ): NativeNoteTagBrowsePageDtoApiResponse

    @GET("native-notes/tags/{tagId}/restore-preview")
    suspend fun previewRestoreNativeNoteTag(
        @Path("tagId") tagId: String,
        @Query("expectedDeletedAt") expectedDeletedAt: String,
    ): NativeNoteTagRestorePreviewDtoApiResponse

    @GET("native-notes/mcp/notes")
    suspend fun listNativeNoteMcpNotes(
        @Query("status") status: String? = null,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 50,
    ): NativeNoteMcpPageDtoApiResponse

    @POST("native-notes/mcp/notes/{noteId}/recycle")
    suspend fun recycleNativeNote(
        @Path("noteId") noteId: String,
        @Body request: NativeNoteMcpRecycleRequest,
    ): NativeNoteMcpRecycleDtoNativeNoteMcpOperationResultDtoApiResponse

    @POST("native-notes/mcp/notes/{noteId}/restore")
    suspend fun restoreNativeNote(
        @Path("noteId") noteId: String,
        @Body request: NativeNoteMcpRecycleRequest,
    ): NativeNoteMcpRecycleDtoNativeNoteMcpOperationResultDtoApiResponse

    @GET("native-notes/mcp/notes/{noteId}/operations/{requestId}")
    suspend fun getNativeNoteOperation(
        @Path("noteId") noteId: String,
        @Path("requestId") requestId: String,
    ): NativeNoteMcpOperationStatusDtoApiResponse

    @DELETE("native-notes/{noteId}")
    suspend fun permanentlyDeleteNativeNote(@Path("noteId") noteId: String): NativeNoteDeletedItemApiResponse

    @GET("native-notes/{noteId}/current")
    suspend fun getCurrentNativeNoteVersion(@Path("noteId") noteId: String): NoteMaterialVersionDtoApiResponse

    @POST("native-notes/versions/{sourceVersionId}/clone")
    suspend fun cloneNativeNoteVersion(
        @Path("sourceVersionId") sourceVersionId: String,
        @Body request: CloneNoteMaterialVersionRequest
    ): NoteMaterialUploadDtoApiResponse

    @POST("native-notes/versions")
    suspend fun beginNoteMaterialUpload(@Body request: BeginNoteMaterialUploadRequest): NoteMaterialUploadDtoApiResponse

    @GET("native-notes/versions/{versionId}")
    suspend fun getNoteMaterialVersion(@Path("versionId") versionId: String): NoteMaterialVersionDtoApiResponse

    @POST("native-notes/versions/{versionId}/promote")
    suspend fun promoteNoteMaterialVersion(
        @Path("versionId") versionId: String,
        @Body request: PromoteNoteMaterialVersionRequest
    ): NoteMaterialUploadDtoApiResponse

    @Streaming
    @GET("native-notes/versions/{versionId}/files/{fileIndex}")
    suspend fun downloadNoteMaterialFile(
        @Path("versionId") versionId: String,
        @Path("fileIndex") fileIndex: Int
    ): retrofit2.Response<ResponseBody>

    @PUT("native-notes/versions/{versionId}/files/{fileIndex}/parts/{partIndex}")
    suspend fun uploadNoteMaterialPart(@Path("versionId") versionId: String, @Path("fileIndex") fileIndex: Int,
        @Path("partIndex") partIndex: Int, @Query("sha256") sha256: String, @Body body: RequestBody): StringApiResponse

    @POST("native-notes/versions/{versionId}/complete")
    suspend fun completeNoteMaterialUpload(@Path("versionId") versionId: String): NoteMaterialUploadDtoApiResponse

    @GET("native-notes/processing")
    suspend fun getNoteProcessingStatus(
        @Query("noteId") noteId: String,
        @Query("versionId") versionId: String
    ): NoteProcessingStatusDtoApiResponse

    // Fixed native-note segmented ASR. The bound client checks owner/server for every physical attempt.
    @GET("native-notes/asr-tasks/sources")
    suspend fun getNoteAsrSources(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 20
    ): NoteAsrSourcesSnapshotDtoApiResponse

    @GET("native-notes/asr-tasks/destinations")
    suspend fun getNoteAsrDestinations(): NoteAsrDestinationsDtoApiResponse

    @GET("native-notes/asr-routing/config")
    suspend fun getNoteAsrRouteConfig(): NoteAsrRouteConfigDtoApiResponse

    @GET("native-notes/asr-tasks")
    suspend fun getNoteAsrTasks(): NoteAsrTaskDtoIReadOnlyListApiResponse

    @POST("native-notes/asr-tasks")
    suspend fun startNoteAsrTask(@Body request: StartNoteAsrRequest): NoteAsrTaskDtoApiResponse

    @GET("native-notes/asr-tasks/{taskId}")
    suspend fun getNoteAsrTask(@Path("taskId") taskId: String): NoteAsrTaskDtoApiResponse

    @GET("native-notes/asr-tasks/{taskId}/segments")
    suspend fun getNoteAsrSegments(
        @Path("taskId") taskId: String,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 10
    ): NoteAsrSegmentsDtoApiResponse

    @POST("native-notes/asr-tasks/{taskId}/stop")
    suspend fun stopNoteAsrTask(@Path("taskId") taskId: String): NoteAsrTaskDtoApiResponse

    @POST("native-notes/asr-tasks/{taskId}/retry")
    suspend fun retryNoteAsrTask(
        @Path("taskId") taskId: String,
        @Body request: RetryNoteAsrRequest
    ): NoteAsrTaskDtoApiResponse

    @POST("native-notes/asr-tasks/{taskId}/segments/{segmentIndex}/retranscribe")
    suspend fun retranscribeNoteAsrSegment(
        @Path("taskId") taskId: String,
        @Path("segmentIndex") segmentIndex: Int,
        @Body request: RetryNoteAsrRequest
    ): NoteAsrTaskDtoApiResponse

    @POST("native-notes/asr-tasks/{taskId}/segments/{segmentIndex}/no-content")
    suspend fun markNoteAsrSegmentNoContent(
        @Path("taskId") taskId: String,
        @Path("segmentIndex") segmentIndex: Int,
        @Body request: NoteAsrSegmentDispositionRequest
    ): NoteAsrTaskDtoApiResponse

    @POST("native-notes/asr-tasks/{taskId}/segments/{segmentIndex}/restore-no-content")
    suspend fun restoreNoteAsrSegmentNoContent(
        @Path("taskId") taskId: String,
        @Path("segmentIndex") segmentIndex: Int,
        @Body request: NoteAsrSegmentDispositionRequest
    ): NoteAsrTaskDtoApiResponse

    @POST("native-notes/asr-tasks/{taskId}/segments/{segmentIndex}/transcript-result")
    suspend fun resolveNoteAsrSegmentTranscript(
        @Path("taskId") taskId: String,
        @Path("segmentIndex") segmentIndex: Int,
        @Body request: NoteAsrSegmentResultRequest
    ): NoteAsrTaskDtoApiResponse

    // Fixed native-note derived artifacts. The same bound owner/server route family covers these calls.
    @GET("native-notes/derived-tasks/limits")
    suspend fun getNoteDerivedLimits(): NoteDerivedLimitsDtoApiResponse

    @GET("native-notes/derived-tasks/destinations")
    suspend fun getNoteDerivedDestinations(): NoteDerivedDestinationsDtoApiResponse

    @GET("native-notes/derived-tasks/sources")
    suspend fun getNoteDerivedSources(
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 20
    ): NoteAsrSourcesDtoApiResponse

    @GET("native-notes/derived-tasks")
    suspend fun getNoteDerivedTasks(@Query("noteId") noteId: String? = null): NoteDerivedTaskDtoIReadOnlyListApiResponse

    @POST("native-notes/derived-tasks")
    suspend fun startNoteDerivedTask(@Body request: StartNoteDerivedTaskRequest): NoteDerivedTaskDtoApiResponse

    @GET("native-notes/derived-tasks/{taskId}")
    suspend fun getNoteDerivedTask(@Path("taskId") taskId: String): NoteDerivedTaskDtoApiResponse

    @GET("native-notes/derived-tasks/{taskId}/steps")
    suspend fun getNoteDerivedSteps(
        @Path("taskId") taskId: String,
        @Query("offset") offset: Int = 0,
        @Query("limit") limit: Int = 10
    ): NoteDerivedStepsDtoApiResponse

    @POST("native-notes/derived-tasks/{taskId}/stop")
    suspend fun stopNoteDerivedTask(@Path("taskId") taskId: String): NoteDerivedTaskDtoApiResponse

    @POST("native-notes/derived-tasks/{taskId}/retry")
    suspend fun retryNoteDerivedTask(
        @Path("taskId") taskId: String,
        @Body request: RetryNoteDerivedTaskRequest
    ): NoteDerivedTaskDtoApiResponse

    @GET("native-notes/derived-artifacts")
    suspend fun getNoteDerivedArtifacts(@Query("noteId") noteId: String): NoteDerivedArtifactDtoIReadOnlyListApiResponse

    @GET("native-notes/derived-artifacts/{artifactId}")
    suspend fun getNoteDerivedArtifact(@Path("artifactId") artifactId: String): NoteDerivedArtifactDtoApiResponse

    @GET("native-notes/derived-artifacts/{artifactId}/versions/{versionId}")
    suspend fun getNoteDerivedVersion(
        @Path("artifactId") artifactId: String,
        @Path("versionId") versionId: String
    ): NoteDerivedVersionDtoApiResponse

    @POST("native-notes/derived-artifacts/{artifactId}/manual-revisions")
    suspend fun saveNoteDerivedManualRevision(
        @Path("artifactId") artifactId: String,
        @Body request: SaveNoteDerivedManualRevisionRequest
    ): NoteDerivedMutationDtoApiResponse

    @POST("native-notes/derived-artifacts/{artifactId}/select")
    suspend fun selectNoteDerivedVersion(
        @Path("artifactId") artifactId: String,
        @Body request: SelectNoteDerivedVersionRequest
    ): NoteDerivedArtifactDtoApiResponse

    // Fixed-source task suggestions. These calls use the same bound native-note session.
    @GET("native-notes/task-suggestions")
    suspend fun listNoteTaskSuggestions(@Query("noteId") noteId: String): NoteTaskSuggestionListDtoApiResponse

    @POST("native-notes/task-suggestions/extractions")
    suspend fun startNoteTaskSuggestionExtraction(
        @Body request: StartNoteTaskSuggestionExtractionRequest
    ): NoteTaskSuggestionExtractionDtoApiResponse

    @GET("native-notes/task-suggestions/extractions/{id}")
    suspend fun getNoteTaskSuggestionExtraction(@Path("id") id: String): NoteTaskSuggestionExtractionDtoApiResponse

    @GET("native-notes/task-suggestions/{id}")
    suspend fun getNoteTaskSuggestion(@Path("id") id: String): NoteTaskSuggestionDtoApiResponse

    @PUT("native-notes/task-suggestions/{id}")
    suspend fun updateNoteTaskSuggestion(
        @Path("id") id: String,
        @Body request: UpdateNoteTaskSuggestionRequest
    ): NoteTaskSuggestionDtoApiResponse

    @POST("native-notes/task-suggestions/{id}/confirm")
    suspend fun confirmNoteTaskSuggestion(
        @Path("id") id: String,
        @Body request: ConfirmNoteTaskSuggestionRequest
    ): NoteTaskSuggestionDtoApiResponse

    @POST("native-notes/task-suggestions/{id}/dismiss")
    suspend fun dismissNoteTaskSuggestion(
        @Path("id") id: String,
        @Body request: DismissNoteTaskSuggestionRequest
    ): NoteTaskSuggestionDtoApiResponse
}
