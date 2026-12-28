package com.pim.app.recycle

import com.pim.core.contract.UnifiedRecycleBinItemDto

enum class RecycleBinDomain(val wireName: String, val title: String) {
    Notes("notes", "笔记"),
    Files("files", "文件"),
    Tasks("tasks", "任务"),
    Calendar("calendar", "日历"),
    ;

    companion object {
        fun fromWire(value: String): RecycleBinDomain? = when (value.trim().lowercase()) {
            "note", "notes", "native-note", "native-notes" -> Notes
            "file", "files" -> Files
            "task", "tasks", "task-book", "task-books" -> Tasks
            "calendar", "calendars", "event", "events" -> Calendar
            else -> null
        }
    }
}

data class RecycleBinItemUi(
    val domain: RecycleBinDomain,
    val item: UnifiedRecycleBinItemDto,
) {
    val key: String
        get() = "${domain.wireName}|${item.id}|${item.type}"

    val canPurge: Boolean
        get() = !item.expectedDeletedAt.isNullOrBlank()
}

data class RecycleBinReceiptUi(
    val key: String,
    val title: String,
    val domain: String,
    val action: String,
    val status: String,
    val message: String,
    val source: String? = null,
    val restoreScope: String? = null,
)

enum class RecycleBinAction(val title: String) {
    Restore("恢复"),
    Purge("永久清理"),
}
