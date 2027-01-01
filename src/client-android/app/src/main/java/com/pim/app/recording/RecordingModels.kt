package com.pim.app.recording

import kotlinx.serialization.EncodeDefault
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

@Serializable
enum class RecordingPhase { Recording, Paused, Completed, Interrupted }

@Serializable
enum class RecordingProblem(val message: String) {
    Permission("未允许麦克风权限，没有开始录音"),
    Notifications("系统通知权限或总开关已关闭，没有开始录音"),
    NotificationChannel("录音状态通知渠道已关闭，没有开始录音"),
    Foreground("系统未允许启动前台录音，请回到页面后重试"),
    Input("音频采集中断，已保存的材料保留在本机"),
    Silenced("系统已将麦克风静音，录音已中断，请检查其他应用或权限"),
    Storage("本地写入失败，原始文件保留在本机，请检查存储空间"),
    ProcessEnded("上次录音已中断，没有自动重新开启麦克风"),
    Damaged("部分录音材料无法读取，原始文件已保留，不能视为完整记录"),
    Empty("没有采集到有效音频，不能视为录音已保存")
}

@Serializable
enum class RecordingFormat {
    @SerialName("wav") Wav,
    @SerialName("opus") Opus,
}

/**
 * A physical recording file remains addressable by its PCM sample range. The optional fields are
 * deliberately omitted for legacy WAV chunks so old material JSON and server fallbacks remain
 * byte-compatible. Opus chunks fill them from the encoder and Ogg final page.
 */
@Serializable
data class RecordingChunk(
    val segment: Int,
    val index: Int,
    val samples: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val format: RecordingFormat = RecordingFormat.Wav,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val codec: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val container: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val mimeType: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val encoderVersion: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val bitrate: Int? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val preSkip48k: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val granulePosition48k: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val tailPadding48k: Long? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val sha256: String? = null,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val waveformPeaks: List<Float>? = null,
) {
    val fileName: String get() = "s%04d-c%06d.%s".format(
        java.util.Locale.ROOT,
        segment,
        index,
        format.extension,
    )

    companion object {
        fun fromFileName(fileName: String, samples: Long = 0): RecordingChunk? {
            val match = Regex("s([0-9]{4,})-c([0-9]{6,})\\.(wav|opus)").matchEntire(fileName)
                ?: return null
            return RecordingChunk(
                segment = match.groupValues[1].toIntOrNull() ?: return null,
                index = match.groupValues[2].toIntOrNull() ?: return null,
                samples = samples,
                format = if (match.groupValues[3] == "opus") RecordingFormat.Opus else RecordingFormat.Wav,
            )
        }
    }
}

private val RecordingFormat.extension: String
    get() = when (this) {
        RecordingFormat.Wav -> "wav"
        // The server contract calls this format Opus and derives audio/ogg from .opus.
        RecordingFormat.Opus -> "opus"
    }

@Serializable
data class RecordingSession(
    val id: String,
    val createdAtMillis: Long,
    val phase: RecordingPhase = RecordingPhase.Recording,
    val currentSegment: Int = 1,
    val chunks: List<RecordingChunk> = emptyList(),
    val problem: RecordingProblem? = null,
    val schemaVersion: Int = 1,
    val noteId: String? = null,
    val finalSavePending: Boolean = false,
    val manifestSequence: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val recoveryPcmSamples: Long = 0,
    @EncodeDefault(EncodeDefault.Mode.NEVER) val recoveryPcmSegment: Int? = null,
) {
    val samples: Long get() = Math.addExact(chunks.sumOf { it.samples }, recoveryPcmSamples)
    val durationMillis: Long get() = samples * 1000 / RecordingPolicy.SAMPLE_RATE
    val currentSegmentSamples: Long get() = chunks.filter { it.segment == currentSegment }.sumOf { it.samples } +
        (recoveryPcmSamples.takeIf { recoveryPcmSegment == currentSegment } ?: 0L)
    val active: Boolean get() = phase == RecordingPhase.Recording || phase == RecordingPhase.Paused
    val canContinue: Boolean get() = phase == RecordingPhase.Interrupted &&
        problem != RecordingProblem.Damaged && problem != RecordingProblem.Empty
    val materializable: Boolean get() = !active && samples > 0 &&
        problem != RecordingProblem.Damaged &&
        problem != RecordingProblem.Storage &&
        problem != RecordingProblem.Empty &&
        (phase == RecordingPhase.Completed || !finalSavePending)
}

data class RecordingPolicy(
    val chunkSamples: Long = SAMPLE_RATE * 60L,
    val segmentSamples: Long = SAMPLE_RATE * 3L * 60 * 60,
    val checkpointSamples: Long = SAMPLE_RATE.toLong()
) {
    init { require(chunkSamples > 0 && segmentSamples > 0 && checkpointSamples > 0) }
    companion object { const val SAMPLE_RATE = 16_000 }
}

data class RecordingArchive(
    val id: String,
    val session: RecordingSession?,
    val damaged: Boolean = false,
    val unavailable: Boolean = false,
    /** True only when the directory is readable and both AtomicFile manifest copies are absent. */
    val manifestMissing: Boolean = false,
)

data class RecordingMaterialPlan(
    val included: List<RecordingSession>,
    val excluded: List<RecordingSession>,
    val unattributableArchives: Int = 0,
) {
    val skippedRecordings: Int get() = excluded.size + unattributableArchives
}

data class RecordingState(
    val session: RecordingSession? = null,
    val peaks: List<Float> = emptyList(),
    val preparing: Boolean = false,
    val problem: RecordingProblem? = null,
    val archives: List<RecordingArchive> = emptyList(),
    val initialized: Boolean = false,
    val autoResumed: Boolean = false,
    val recoveryPending: Boolean = false,
    val storageNotice: RecordingStorageNotice? = null,
    val storageNoticeNoteId: String? = null,
) {
    val active: Boolean get() = session?.active == true
}

fun recordingDuration(millis: Long): String {
    val seconds = millis.coerceAtLeast(0) / 1000
    return "%02d:%02d:%02d".format(java.util.Locale.ROOT, seconds / 3600, seconds / 60 % 60, seconds % 60)
}
