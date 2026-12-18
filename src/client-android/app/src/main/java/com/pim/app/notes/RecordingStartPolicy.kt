package com.pim.app.notes

import com.pim.app.recording.RecordingPermissions

internal sealed interface RecordingStartDecision {
    data object WaitForDocument : RecordingStartDecision

    data class Confirm(val noteId: String, val sessionId: String? = null) : RecordingStartDecision {
        val message: String get() = if (sessionId == null) {
            "录音权限已就绪，请再点「开始录音」。"
        } else {
            "录音权限已就绪，请再点「继续录音」。"
        }
    }

    data class Stop(val message: String) : RecordingStartDecision
}

internal object RecordingStartPolicy {
    fun decide(
        requestedNoteId: String,
        selectedNoteId: String?,
        notesLoaded: Boolean,
        notesLoadFailed: Boolean,
        documentLoaded: Boolean,
        noteSaved: Boolean,
        recordingBusy: Boolean,
        permissions: RecordingPermissions,
        requestedSessionId: String? = null,
        recordingsLoaded: Boolean = true,
    ): RecordingStartDecision {
        if (notesLoadFailed) {
            return RecordingStartDecision.Stop("本机笔记初始化失败，未开始此前请求的录音；请重新打开笔记后重试。")
        }
        if (requestedSessionId != null && !recordingsLoaded) {
            return RecordingStartDecision.WaitForDocument
        }
        if (!notesLoaded) return RecordingStartDecision.WaitForDocument
        if (selectedNoteId != requestedNoteId) {
            return RecordingStartDecision.Stop("已切换到其他笔记，未开始此前请求的录音。")
        }
        if (!documentLoaded) {
            return RecordingStartDecision.Stop("未能读取此前请求的笔记，录音未开始；请返回该笔记后重试。")
        }
        if (recordingBusy) {
            return RecordingStartDecision.Stop("已有录音正在开启或进行中，未开始此前请求的录音。")
        }
        if (!noteSaved) {
            return RecordingStartDecision.Stop("请先等待本地保存完成，再开始录音。")
        }
        if (!permissions.canStart) {
            return RecordingStartDecision.Stop(permissions.message)
        }
        // The original tap authorized a permission request. Only a new tap may open the mic.
        return RecordingStartDecision.Confirm(requestedNoteId, requestedSessionId)
    }
}
