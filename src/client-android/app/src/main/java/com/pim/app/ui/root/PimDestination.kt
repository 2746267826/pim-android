package com.pim.app.ui.root

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Dashboard
import androidx.compose.material.icons.filled.LocationOn
import androidx.compose.material.icons.filled.MyLocation
import androidx.compose.material.icons.filled.Search
import androidx.compose.material.icons.filled.Security
import androidx.compose.material.icons.filled.Settings
import androidx.compose.material.icons.filled.EditNote
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.MoreHoriz
import androidx.compose.material.icons.filled.Delete
import androidx.compose.ui.graphics.vector.ImageVector

enum class PimDestination(
    val label: String,
    val icon: ImageVector
) {
    Today("今日", Icons.Filled.LocationOn),
    Notes("笔记", Icons.Filled.EditNote),
    More("更多", Icons.Filled.MoreHoriz),
    Search("全局搜索", Icons.Filled.Search),
    Location("定位", Icons.Filled.MyLocation),
    Tracks("历史位置与轨迹", Icons.Filled.LocationOn),
    Schedule("日程", Icons.Filled.CheckCircle),
    Workbench("工作台", Icons.Filled.Dashboard),
    Files("文件", Icons.Filled.Folder),
    RecycleBin("回收站", Icons.Filled.Delete),
    Status("状态", Icons.Filled.Security),
    Settings("设置", Icons.Filled.Settings);

    companion object {
        val primary = listOf(Today, Notes, More, Settings)
        val more = listOf(Search, Workbench, Files, RecycleBin, Schedule, Location, Tracks, Status)
    }
}
