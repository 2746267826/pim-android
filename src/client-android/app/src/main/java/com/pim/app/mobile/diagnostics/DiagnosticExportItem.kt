package com.pim.app.mobile.diagnostics

/** Safe to display before export. Only the ZIP writer resolves the dated log files. */
internal enum class DiagnosticExportItem(val path: String, val description: String) {
    Status("status.json", "运行状态与权限"),
    Settings("settings.json", "采集、同步与日志设置"),
    DatabaseCounts("database-counts.json", "数据库记录数"),
    SyncHistory("sync-history.json", "同步历史"),
    UsageLifecycle("usage-terminal-lifecycle.json", "应用使用汇总的拒收与清理记录"),
    DroppedLocations("dropped-locations.jsonl", "定位点丢弃明细（不含坐标）"),
    Forensics("forensics.jsonl", "取证台账"),
    CrashTraces("crash-traces.jsonl", "崩溃堆栈"),
    Logs("logs/mobile-YYYY-MM-DD.jsonl", "本机结构化日志（有记录时按大小上限导出）"),
    Manifest("manifest.json", "应用版本、文件清单与日志省略情况"),
    RecentLocations("locations.jsonl", "精确坐标与记录时间（需再次确认）");

    companion object {
        private val defaults = entries.filterNot { it == RecentLocations }

        fun included(includeRecentLocations: Boolean): List<DiagnosticExportItem> =
            if (includeRecentLocations) entries else defaults
    }
}
