package com.pim.core.network

import com.pim.core.contract.CalendarLayerResponseApiResponse
import com.pim.core.contract.CalendarOperationResultApiResponse
import com.pim.core.contract.CalendarResponseApiResponse
import com.pim.core.contract.CalendarResponseListApiResponse
import com.pim.core.contract.CreateCalendarRequest
import com.pim.core.contract.CreateEventRequest
import com.pim.core.contract.CreateTaskBookRequest
import com.pim.core.contract.CreateTaskRequest
import com.pim.core.contract.EventResponseApiResponse
import com.pim.core.contract.EventResponsePagedResultApiResponse
import com.pim.core.contract.HabitRoutineDtoApiResponse
import com.pim.core.contract.HabitRoutineDtoIReadOnlyListApiResponse
import com.pim.core.contract.ImportReportApiResponse
import com.pim.core.contract.OutlookSyncBatchResponseApiResponse
import com.pim.core.contract.OutlookSyncRequest
import com.pim.core.contract.OutlookWriteResultApiResponse
import com.pim.core.contract.ReminderResponseApiResponse
import com.pim.core.contract.ReminderResponseIReadOnlyListApiResponse
import com.pim.core.contract.TaskBookDtoApiResponse
import com.pim.core.contract.TaskBookDtoIReadOnlyListApiResponse
import com.pim.core.contract.TaskExecutionSegmentResponseApiResponse
import com.pim.core.contract.TaskExecutionSegmentResponseIReadOnlyListApiResponse
import com.pim.core.contract.TaskResponseApiResponse
import com.pim.core.contract.TaskResponsePagedResultApiResponse
import com.pim.core.contract.TaskTimerStateResponseApiResponse
import com.pim.core.contract.UpdateEventRequest
import com.pim.core.contract.UpdateTaskRequest
import okhttp3.RequestBody
import okhttp3.ResponseBody
import retrofit2.http.Body
import retrofit2.http.DELETE
import retrofit2.http.GET
import retrofit2.http.POST
import retrofit2.http.PUT
import retrofit2.http.Path
import retrofit2.http.Query

interface CalendarApi {
    // Calendars
    @GET("calendar/calendars")
    suspend fun getCalendars(): CalendarResponseListApiResponse

    @POST("calendar/calendars")
    suspend fun createCalendar(@Body request: CreateCalendarRequest): CalendarResponseApiResponse

    // Events — PIM-024: server now always returns PagedResult; keep legacy list fallback via wrapper handling in repository.
    // New clients should request page/pageSize. Absolute path not needed here as calendar is under /api/v1.
    @GET("calendar/events")
    suspend fun getEvents(
        @Query("start") start: String,
        @Query("end") end: String,
        @Query("page") page: Int? = null,
        @Query("pageSize") pageSize: Int? = null
    ): EventResponsePagedResultApiResponse

    @GET("calendar/layers")
    suspend fun getCalendarLayers(
        @Query("start") start: String,
        @Query("end") end: String,
        @Query("layers") layers: String? = null,
        @Query("outlookOnly") outlookOnly: Boolean? = null,
        @Query("timezone") timezone: String? = null,
    ): CalendarLayerResponseApiResponse

    @POST("calendar/events")
    suspend fun createEvent(@Body request: CreateEventRequest): EventResponseApiResponse

    @PUT("calendar/events/{id}")
    suspend fun updateEvent(
        @Path("id") id: String,
        @Body request: UpdateEventRequest
    ): EventResponseApiResponse

    @DELETE("calendar/events/{id}")
    suspend fun deleteEvent(@Path("id") id: String): OutlookWriteResultApiResponse

    // Tasks — 契约 2xx payload 是 TaskResponsePagedResult（对象），不是裸数组（F-B-04）。
    @GET("calendar/tasks")
    suspend fun getTasks(
        @Query("inbox") inbox: Boolean? = null
    ): TaskResponsePagedResultApiResponse

    @GET("calendar/tasks")
    suspend fun getTasksPaged(
        @Query("inbox") inbox: Boolean? = null,
        @Query("search") search: String? = null,
        @Query("calendarId") calendarId: String? = null,
        @Query("status") status: List<String>? = null,
        @Query("priority") priority: Int? = null,
        @Query("plannedFrom") plannedFrom: String? = null,
        @Query("plannedTo") plannedTo: String? = null,
        @Query("dueFrom") dueFrom: String? = null,
        @Query("dueTo") dueTo: String? = null,
        @Query("page") page: Int? = null,
        @Query("pageSize") pageSize: Int? = null
    ): TaskResponsePagedResultApiResponse

    @POST("calendar/tasks")
    suspend fun createTask(@Body request: CreateTaskRequest): TaskResponseApiResponse

    @PUT("calendar/tasks/{id}")
    suspend fun updateTask(
        @Path("id") id: String,
        @Body request: UpdateTaskRequest
    ): TaskResponseApiResponse

    // 契约 2xx payload 是 CalendarOperationResult（对象），不是标量（F-B-04）。
    @DELETE("calendar/tasks/{id}")
    suspend fun deleteTask(@Path("id") id: String): CalendarOperationResultApiResponse

    @GET("calendar/task-books")
    suspend fun getTaskBooks(): TaskBookDtoIReadOnlyListApiResponse

    @POST("calendar/task-books")
    suspend fun createTaskBook(@Body request: CreateTaskBookRequest): TaskBookDtoApiResponse

    // 任务计时（工单 03）：执行时间段与「开始 / 暂停 / 结束」。
    // 契约 2xx payload 是 TaskExecutionSegmentResponse / TaskTimerStateResponse（对象）。
    // 触点在原生工作台，这里保证原生侧到契约的调用面就绪。
    @GET("calendar/tasks/{id}/segments")
    suspend fun getTaskSegments(@Path("id") id: String): TaskExecutionSegmentResponseIReadOnlyListApiResponse

    @GET("calendar/tasks/{id}/timer")
    suspend fun getTaskTimer(@Path("id") id: String): TaskTimerStateResponseApiResponse

    @POST("calendar/tasks/{id}/timer/start")
    suspend fun startTaskTimer(@Path("id") id: String): TaskExecutionSegmentResponseApiResponse

    @POST("calendar/tasks/{id}/timer/pause")
    suspend fun pauseTaskTimer(@Path("id") id: String): TaskExecutionSegmentResponseApiResponse

    @POST("calendar/tasks/{id}/timer/stop")
    suspend fun stopTaskTimer(@Path("id") id: String): TaskExecutionSegmentResponseApiResponse

    // ICS 导入 —— 契约该 operation 是 multipart/form-data（`IcsImportForm`：`file` binary 必填、
    // `calendarId` 可空），2xx payload 是 ImportReport（F-B-04）。非 JSON 请求体按本仓门禁口径
    // 用 `@Body RequestBody` 承载调用方组好的 multipart（`@Multipart`/`@Part` 被门禁拒绝）。
    @POST("calendar/import-ics")
    suspend fun importIcs(@Body body: RequestBody): ImportReportApiResponse

    // ICS 导出 —— 契约 2xx 是 `text/calendar`，不是 JSON 信封，因此用 ResponseBody 接（F-B-04）。
    @GET("calendar/export-ics")
    suspend fun exportIcs(
        @Query("start") start: String,
        @Query("end") end: String
    ): ResponseBody

    // Outlook —— 契约 requestBody required=true，`OutlookSyncRequest.mode` 必填（F-B-04）。
    @POST("calendar/outlook/sync")
    suspend fun syncOutlook(@Body request: OutlookSyncRequest): OutlookSyncBatchResponseApiResponse

    @GET("calendar/reminders")
    suspend fun getReminders(): ReminderResponseIReadOnlyListApiResponse

    @POST("calendar/reminders/{id}/dismiss")
    suspend fun dismissReminder(@Path("id") id: String): ReminderResponseApiResponse

    @POST("calendar/reminders/{id}/restore")
    suspend fun restoreReminder(@Path("id") id: String): ReminderResponseApiResponse

    @POST("calendar/reminders/{id}/snooze")
    suspend fun snoozeReminder(
        @Path("id") id: String,
        @Query("scheduledAt") scheduledAt: String
    ): ReminderResponseApiResponse

    @GET("calendar/habits")
    suspend fun getHabits(): HabitRoutineDtoIReadOnlyListApiResponse

    @POST("calendar/habits/{id}/archive")
    suspend fun archiveHabit(@Path("id") id: String): HabitRoutineDtoApiResponse
}
