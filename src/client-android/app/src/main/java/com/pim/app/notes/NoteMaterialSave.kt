package com.pim.app.notes

import com.pim.app.recording.RecordingMaterialPlan
import com.pim.app.recording.RecordingRepository
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 录音材料保存的共用入口。材料页“停止这次录音”和通知栏“结束录音”最终都经
 * RecordingService 落到 [accountStopped]；整篇结束走 [accountWholeNoteFinish]。
 * 两条路径共用一把锁，保证停止与整篇组包不会各自计一次。
 */
class NoteMaterialSaveCoordinator internal constructor(
    private val notes: NoteRepository,
    private val recordings: RecordingRepository,
    private val frozenRecordingIds: suspend (String) -> Set<String>,
) {
    private val lock = Mutex()

    /**
     * 用户主动停止且录音已持久落盘后调用。savedAtMillis 是停止动作发生时的保存时钟，
     * 即使本机笔记稍后才恢复/写入，也按这个可复查的时刻记账。
     */
    suspend fun accountStopped(noteId: String, sessionId: String, savedAtMillis: Long): Boolean =
        withContext(Dispatchers.IO) {
            lock.withLock {
                notes.initialize()
                val session = recordings.materialSession(noteId, sessionId) ?: return@withLock false
                if (session.id in accountedSessionIds(noteId)) return@withLock false
                notes.recordMaterialSave(noteId, savedAtMillis, listOf(session.id))
                notes.checkpoint(noteId)
                true
            }
        }

    /**
     * 整篇结束：只有尚未计入的会话才推进编辑时钟；没有新增时仅按需写 endedAtMillis。
     * 返回冻结所需的计划与已经原子 checkpoint 的本机稿快照。
     */
    suspend fun accountWholeNoteFinish(
        noteId: String,
        savedAtMillis: Long,
        endedAtMillis: Long = savedAtMillis,
    ): Pair<RecordingMaterialPlan, NoteDocument> = withContext(Dispatchers.IO) {
        lock.withLock {
            notes.initialize()
            val plan = recordings.materialPlan(noteId)
            val accounted = accountedSessionIds(noteId)
            val fresh = plan.included.map { it.id }.filter { it !in accounted }
            notes.recordMaterialSave(noteId, savedAtMillis, fresh) { note ->
                if (note.source.containsKey("endedAtMillis")) note
                else note.copy(source = JsonObject(note.source + ("endedAtMillis" to JsonPrimitive(endedAtMillis))))
            }
            val snapshot = notes.checkpoint(noteId)
            plan to snapshot
        }
    }

    private suspend fun accountedSessionIds(noteId: String): Set<String> {
        val fromNote = notes.state.value.documents[noteId]?.materialSavedRecordings?.keys ?: emptySet()
        return fromNote +
            frozenRecordingIds(noteId) +
            recordings.materialSavedSessionIds(noteId)
    }
}
