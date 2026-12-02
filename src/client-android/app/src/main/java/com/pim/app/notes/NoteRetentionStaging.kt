package com.pim.app.notes

import java.io.File
import java.io.IOException
import java.util.UUID
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import timber.log.Timber

/**
 * 删除前先把整个目录原子改名到同文件系统的暂存区。这样删除中途失败或进程退出时，
 * 原件还在暂存区，下次启动可恢复；不会出现“笔记目录删了一半”的状态。
 *
 * 暂存分成两种明确状态：
 * - `.pending`：尚未开始删除，可以回滚；
 * - `.deleting`：删除已提交，不能再冒充完整本机副本恢复；进程或删除中途退出时，
 *   下次恢复只继续删除，不把它当作原件放回。
 *
 * 所有暂存、恢复、删除与全局恢复都在同一把进程内互斥锁下进行，避免启动恢复和
 * 另一个任务的 stage/discard 互相改名。
 */
internal object NoteRetentionStaging {
    internal sealed interface RestoreOutcome {
        data object Restored : RestoreOutcome
        data object NotRestorable : RestoreOutcome
        data object PreservedBoth : RestoreOutcome
        data class Failed(val reason: String) : RestoreOutcome
    }

    internal sealed interface DiscardOutcome {
        data object Deleted : DiscardOutcome
        /** 删除尚未提交；目录仍是 `.pending`，可以回滚。 */
        data class NotDeleted(val reason: String) : DiscardOutcome
        /** 删除已提交；目录是 `.deleting`，绝不能再当作完整原件恢复。 */
        data class Incomplete(val reason: String) : DiscardOutcome
    }

    private val entryName = Regex("""([0-9a-f-]{36})\.[0-9a-f-]{36}\.(pending|deleting)""")
    private val cleanupMutex = Mutex()

    /**
     * 仅隔离验收使用的删除故障注入。返回 null 时继续按真实文件系统删除；返回 true/false
     * 时替代这一条暂存目录的删除结果。生产默认值始终为 null。
     */
    @Volatile
    internal var deletionOverrideForTest: ((File) -> Boolean?)? = null

    private fun deleteForCleanup(file: File): Boolean =
        deletionOverrideForTest?.invoke(file) ?: file.deleteRecursively()

    suspend fun <T> withCleanupLock(block: suspend () -> T): T = cleanupMutex.withLock { block() }

    fun stage(root: File, id: String): File? {
        require(validNoteId(id))
        val source = File(root, id)
        if (!source.isDirectory) return null
        val staging = File(root, STAGING_DIRECTORY)
        if (!staging.isDirectory && !staging.mkdirs()) throw IOException("Cannot create retention staging")
        val target = File(staging, "$id.${UUID.randomUUID()}.pending")
        if (!source.renameTo(target)) throw IOException("Cannot stage local copy for cleanup")
        return target
    }

    fun restore(root: File, staged: File): RestoreOutcome {
        if (!staged.name.endsWith(".pending") || !staged.isDirectory) return RestoreOutcome.NotRestorable
        val id = staged.name.substringBefore('.')
        if (!validNoteId(id)) return RestoreOutcome.NotRestorable
        val target = File(root, id)
        if (!target.exists()) {
            return if (staged.renameTo(target)) RestoreOutcome.Restored
            else RestoreOutcome.Failed("无法把暂存原件改回 $id")
        }
        return preserveBoth(root, staged, "清理回滚时目标已存在，保留暂存稿与现有稿")
    }

    fun discard(
        staged: File,
        delete: (File) -> Boolean = { deleteForCleanup(it) },
    ): DiscardOutcome {
        if (!staged.exists()) return DiscardOutcome.Deleted
        if (staged.name.endsWith(".deleting")) {
            return if (delete(staged)) {
                clearReason(staged)
                DiscardOutcome.Deleted
            } else DiscardOutcome.Incomplete("已提交删除的暂存目录仍有文件无法删除")
        }
        if (!staged.name.endsWith(".pending") || !staged.isDirectory) {
            return DiscardOutcome.NotDeleted("暂存目录状态不明确")
        }
        val deleting = File(staged.parentFile, "${staged.name.removeSuffix(".pending")}.deleting")
        if (!staged.renameTo(deleting)) {
            return DiscardOutcome.NotDeleted("无法把暂存副本标记为已提交删除")
        }
        return if (delete(deleting)) {
            clearReason(deleting)
            DiscardOutcome.Deleted
        } else DiscardOutcome.Incomplete("删除已提交，但暂存目录仍有文件无法删除；不会恢复为完整原件")
    }

    suspend fun recover(root: File): List<String> = withCleanupLock { recoverLocked(root) }

    fun recoverLocked(
        root: File,
        delete: (File) -> Boolean = { deleteForCleanup(it) },
    ): List<String> {
        val staging = File(root, STAGING_DIRECTORY)
        if (!staging.isDirectory) return emptyList()
        val problems = mutableListOf<String>()
        staging.listFiles().orEmpty().forEach { entry ->
            val match = entryName.matchEntire(entry.name) ?: return@forEach
            if (!entry.isDirectory) return@forEach
            val target = File(root, match.groupValues[1])
            if (match.groupValues[2] == "deleting") {
                // 删除已经提交：只继续删除，绝不把可能残缺的目录改回正式列表。
                if (!delete(entry)) {
                    val reason = "已提交清理的暂存目录仍有文件无法删除：${entry.name}"
                    writeReason(staging, entry, reason)
                    problems += reason
                } else {
                    clearReason(entry)
                }
                return@forEach
            }
            if (!target.exists()) {
                if (!entry.renameTo(target)) {
                    val reason = "暂存原件恢复失败：${entry.name}"
                    writeReason(staging, entry, reason)
                    problems += reason
                }
            } else {
                val reason = "恢复暂存原件时同名稿已存在；两份均保留"
                when (val outcome = preserveBoth(root, entry, reason)) {
                    RestoreOutcome.PreservedBoth -> problems += reason
                    is RestoreOutcome.Failed -> problems += outcome.reason
                    else -> problems += "暂存原件保全失败：${entry.name}"
                }
            }
        }
        if (staging.listFiles().orEmpty().isEmpty()) staging.delete()
        return problems
    }

    private fun preserveBoth(root: File, staged: File, reason: String): RestoreOutcome {
        val recovery = File(root, RECOVERY_DIRECTORY)
        if (!recovery.isDirectory && !recovery.mkdirs()) {
            return RestoreOutcome.Failed("无法创建暂存保全目录")
        }
        val target = File(recovery, staged.name)
        if (target.exists()) return RestoreOutcome.Failed("保全目录已有同名暂存稿")
        if (!staged.renameTo(target)) return RestoreOutcome.Failed("无法把暂存稿移入保全目录")
        runCatching { writeReason(recovery, target, reason) }
        Timber.w("Note retention preserved both copies: ${staged.name} reason=$reason")
        return RestoreOutcome.PreservedBoth
    }

    private fun writeReason(directory: File, entry: File, reason: String) {
        val marker = File(directory, "${entry.name}.reason.txt")
        marker.writeText("${System.currentTimeMillis()}\n$reason\n", Charsets.UTF_8)
    }

    private fun clearReason(entry: File) {
        runCatching { File(entry.parentFile, "${entry.name}.reason.txt").delete() }
    }

    private const val STAGING_DIRECTORY = ".retention-staging"
    private const val RECOVERY_DIRECTORY = ".retention-recovery"
}
