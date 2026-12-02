package com.pim.app.notes

import com.pim.app.recording.RecordingMaterialPlan
import com.pim.app.recording.RecordingRepository
import com.pim.app.recording.RecordingSession
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * 录音材料保存的共用入口。材料页/通知栏“停止录音”最终都经 RecordingService 落到
 * [accountStopped]；整篇结束走 [accountWholeNoteFinish]。两条路径共用一把锁，保证停止与
 * 整篇组包不会各自计一次。
 *
 * e530：同一条录音（同一 sessionId）新增实际音频并再次成功保存后，必须再次推进本篇
 * “最后编辑”；只重复保存同一份音频、重新组包、补传或处理不推进。判断依据是账本中的
 * 实际样本数，而不是仅凭会话身份。
 */
class NoteMaterialSaveCoordinator internal constructor(
    private val notes: NoteRepository,
    private val recordings: RecordingRepository,
    private val frozenRecordingSamples: suspend (String) -> Map<String, Long>,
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
                if (session.samples <= 0) return@withLock false
                val note = notes.state.value.documents[noteId] ?: return@withLock false
                val frozen = frozenRecordingSamples(noteId)
                if (!hasNewAudio(note, session, frozen, recordings.materialSavedSessionIds(noteId))) {
                    return@withLock false
                }
                val advanced = notes.recordMaterialSave(
                    noteId,
                    savedAtMillis,
                    mapOf(session.id to session.samples),
                    knownSamples = frozen,
                )
                if (advanced) notes.checkpoint(noteId)
                advanced
            }
        }

    /**
     * 整篇结束：只有尚未计入或实际样本数增加的会话才推进编辑时钟；没有新增时仅按需写
     * endedAtMillis。返回冻结所需的计划与已经原子 checkpoint 的本机稿快照。
     */
    suspend fun accountWholeNoteFinish(
        noteId: String,
        savedAtMillis: Long,
        endedAtMillis: Long = savedAtMillis,
    ): Pair<RecordingMaterialPlan, NoteDocument> = withContext(Dispatchers.IO) {
        lock.withLock {
            notes.initialize()
            val plan = recordings.materialPlan(noteId)
            val frozen = frozenRecordingSamples(noteId)
            val legacy = recordings.materialSavedSessionIds(noteId)
            val note = checkNotNull(notes.state.value.documents[noteId]) {
                "Document is not loaded; refusing an untracked edit"
            }
            val fresh = plan.included.mapNotNull { session ->
                session.takeIf { hasNewAudio(note, it, frozen, legacy) }
                    ?.let { it.id to it.samples }
            }.toMap()
            notes.recordMaterialSave(noteId, savedAtMillis, fresh, knownSamples = frozen) { current ->
                if (current.source.containsKey("endedAtMillis")) current
                else current.copy(source = JsonObject(current.source + (
                    "endedAtMillis" to JsonPrimitive(endedAtMillis))))
            }
            val snapshot = notes.checkpoint(noteId)
            plan to snapshot
        }
    }

    private fun hasNewAudio(
        note: NoteDocument,
        session: RecordingSession,
        frozen: Map<String, Long>,
        legacy: Set<String>,
    ): Boolean {
        val ledgerSamples = note.materialSavedSamples[session.id]
        if (session.id in note.materialSavedRecordings && ledgerSamples == null) {
            // 旧账本只有会话身份，没有样本数。若冻结包已保存这次录音的原样本数，就以它
            // 作为基线区分零新增与真实新增；没有基线时仍按“已计入但样本未知”处理，避免
            // 升级后把同一次保存重复计一次。
            val frozenSamples = frozen[session.id] ?: return false
            return session.samples > frozenSamples
        }
        val known = maxOf(ledgerSamples ?: 0L, frozen[session.id] ?: 0L)
        if (known > 0L) return session.samples > known
        return session.id !in legacy
    }

}
