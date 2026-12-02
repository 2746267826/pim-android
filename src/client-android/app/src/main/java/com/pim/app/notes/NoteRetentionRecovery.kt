package com.pim.app.notes

import timber.log.Timber

/** 三个本机存储根的暂存恢复结果；按对象身份映射回原上传任务。 */
internal data class NoteRetentionStagingRecovery(
    val notes: NoteRetentionStaging.RecoveryReport = NoteRetentionStaging.RecoveryReport(),
    val materials: NoteRetentionStaging.RecoveryReport = NoteRetentionStaging.RecoveryReport(),
    val recordings: NoteRetentionStaging.RecoveryReport = NoteRetentionStaging.RecoveryReport(),
) {
    val isEmpty: Boolean
        get() = notes.entries.isEmpty() && materials.entries.isEmpty() && recordings.entries.isEmpty()
}

/**
 * 暂存恢复不只是一个启动清理动作：`.deleting` 的失败必须回到原任务，成功续删也只能把
 * 这次真正回收的字节计入该任务。`.pending` 恢复成功不改变计量，恢复失败同样保留任务
 * 的失败/保护状态，避免设置或自动入口把它误报成 `Cleaned`。
 */
internal object NoteRetentionRecovery {
    fun apply(jobs: NoteUploadStore, recovery: NoteRetentionStagingRecovery) {
        if (recovery.isEmpty) return
        val current = jobs.jobs()
        recovery.notes.entries.forEach { entry ->
            val owner = owner(current.filter { it.noteId == entry.id })
            applyEntry(jobs, owner, "正文", entry)
        }
        recovery.materials.entries.forEach { entry ->
            val owner = owner(current.filter { it.versionId == entry.id })
            applyEntry(jobs, owner, "固定版本", entry)
        }
        recovery.recordings.entries.forEach { entry ->
            val owner = owner(current.filter { entry.id in it.retention.pendingRecordingIds })
            applyEntry(jobs, owner, "录音", entry)
        }
    }

    /**
     * 同一笔记可能有多条历史上传任务；优先归属仍处于失败/已释放状态的任务，再按最近
     * 更新时间选择。其他任务保持原状态，不被这一次暂存故障连带改写。
     */
    private fun owner(candidates: List<NoteUploadJob>): NoteUploadJob? =
        candidates.filter { it.phase == NoteUploadPhase.Uploaded }
            .sortedWith(
                compareByDescending<NoteUploadJob> { job ->
                    when {
                        job.retention.state == NoteRetentionState.Failed -> 3
                        job.retention.versionCopyReleased -> 2
                        job.retention.state == NoteRetentionState.Protected -> 1
                        else -> 0
                    }
                }.thenByDescending { it.retention.updatedAtMillis }
                    .thenByDescending { it.createdAtMillis },
            )
            .firstOrNull()

    private fun applyEntry(
        jobs: NoteUploadStore,
        job: NoteUploadJob?,
        label: String,
        entry: NoteRetentionStaging.RecoveryEntry,
    ) {
        if (job == null) {
            Timber.w(
                "Note retention staging recovery has no upload owner: label=$label id=${entry.id} " +
                    "committed=${entry.committed} succeeded=${entry.succeeded} reason=${entry.reason}",
            )
            return
        }
        if (entry.succeeded) {
            if (!entry.committed || (entry.deletedFiles == 0 && entry.deletedBytes == 0L)) return
            val updated = runCatching {
                jobs.update(job.id) { current ->
                    current.accumulateActualDeletion(entry.deletedFiles, entry.deletedBytes)
                }
            }
            updated.onFailure {
                Timber.w(it, "Note retention staging accounting failed: job=${job.id} label=$label id=${entry.id}")
            }
            if (updated.isSuccess) {
                Timber.i(
                    "Note retention staging recovered: job=${job.id} label=$label id=${entry.id} " +
                        "files=${entry.deletedFiles} bytes=${entry.deletedBytes}",
                )
            }
            return
        }

        val detail = "${label}暂存清理未完成：${entry.reason ?: "状态不明确"}"
        runCatching {
            jobs.update(job.id) { current ->
                val protected = current.phase == NoteUploadPhase.Conflict ||
                    (current.everConflicted && current.localResolutionEvidence == null)
                val reason = if (entry.committed) {
                    "已提交删除的${label}暂存副本仍有文件无法删除：" +
                        "${entry.reason ?: "状态不明确"}；不会恢复为完整原件；可再次检查"
                } else {
                    "${label}暂存原件恢复失败：${entry.reason ?: "状态不明确"}；可再次检查"
                }
                // A `.deleting` round can remove some files and still fail. Those bytes are
                // already gone from disk, so they must be accumulated on the failing round;
                // the later successful round only reports the then-remaining files.
                val withActualDeletion = if (entry.committed) {
                    current.accumulateActualDeletion(entry.deletedFiles, entry.deletedBytes)
                } else current
                val base = withActualDeletion.retention
                withActualDeletion.copy(
                    retention = base.copy(
                        state = if (protected) NoteRetentionState.Protected else NoteRetentionState.Failed,
                        reason = if (protected && !base.reason.isNullOrBlank()) {
                            "${base.reason}；$reason"
                        } else {
                            reason
                        },
                        updatedAtMillis = System.currentTimeMillis(),
                        failures = (listOf(detail) + base.failures).distinct().take(32),
                        crossDeviceResolutionBlocked = base.crossDeviceResolutionBlocked || protected,
                    ),
                )
            }
        }.onFailure {
            Timber.w(it, "Note retention staging failure could not be recorded: job=${job.id} label=$label")
        }
        Timber.w(
            "Note retention staging not cleaned: job=${job.id} label=$label id=${entry.id} " +
                "committed=${entry.committed} files=${entry.remainingFiles} bytes=${entry.remainingBytes} " +
                "reason=${entry.reason}",
        )
    }

    private fun NoteUploadJob.accumulateActualDeletion(files: Int, bytes: Long): NoteUploadJob {
        if (files <= 0 && bytes <= 0) return this
        val current = retention
        val released = current.releasedBytes
        val totalBytes = if (bytes > Long.MAX_VALUE - released) Long.MAX_VALUE else released + bytes
        return copy(
            retention = current.copy(
                deletedPaths = (current.deletedPaths.toLong() + files.coerceAtLeast(0))
                    .coerceAtMost(1_000_000L).toInt(),
                releasedBytes = totalBytes,
                updatedAtMillis = System.currentTimeMillis(),
            ),
        )
    }
}
