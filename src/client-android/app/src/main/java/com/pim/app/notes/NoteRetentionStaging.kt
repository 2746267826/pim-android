package com.pim.app.notes

import java.io.File
import java.io.IOException
import java.util.UUID

/**
 * 删除前先把整个目录原子改名到同文件系统的暂存区。这样删除中途失败或进程退出时，
 * 原件还在暂存区，下次启动可恢复；不会出现“笔记目录删了一半”的状态。
 */
internal object NoteRetentionStaging {
    private val entryName = Regex("""([0-9a-f-]{36})\.[0-9a-f-]{36}\.pending""")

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

    fun restore(root: File, staged: File): Boolean {
        val id = staged.name.substringBefore('.')
        if (!validNoteId(id) || !staged.isDirectory) return false
        val target = File(root, id)
        if (target.exists()) return false
        return staged.renameTo(target)
    }

    fun discard(staged: File): Boolean = !staged.exists() || staged.deleteRecursively()

    fun recover(root: File) {
        val staging = File(root, STAGING_DIRECTORY)
        if (!staging.isDirectory) return
        staging.listFiles().orEmpty().forEach { entry ->
            val match = entryName.matchEntire(entry.name) ?: return@forEach
            if (!entry.isDirectory) return@forEach
            val target = File(root, match.groupValues[1])
            if (!target.exists()) entry.renameTo(target) else entry.deleteRecursively()
        }
        if (staging.listFiles().orEmpty().isEmpty()) staging.delete()
    }

    private const val STAGING_DIRECTORY = ".retention-staging"
}
