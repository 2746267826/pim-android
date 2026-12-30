package com.pim.app.notifications

import android.Manifest
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Switch
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.hilt.navigation.compose.hiltViewModel
import com.pim.core.contract.NotificationDto

@Composable
fun NotificationCenterScreen(
    modifier: Modifier = Modifier,
    initialNotificationId: String? = null,
    initialNotificationOpenToken: String? = null,
    initialNotificationOpenAttempt: Int = 0,
    onBack: () -> Unit,
    onOpenNotification: (NotificationDto) -> Unit
) {
    val viewModel: NotificationCenterViewModel = hiltViewModel()
    val state by viewModel.state.collectAsStateWithLifecycle()
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val firebaseClientConfigured = NotificationFirebaseBootstrap.isClientConfigured(context)
    val requestPermission = rememberLauncherForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted -> viewModel.setPushEnabled(enabled = true, systemPermissionGranted = granted) }

    DisposableEffect(lifecycleOwner, viewModel) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) {
                viewModel.reconcileDeviceState()
                viewModel.refresh()
            }
        }
        lifecycleOwner.lifecycle.addObserver(observer)
        viewModel.refresh()
        onDispose { lifecycleOwner.lifecycle.removeObserver(observer) }
    }
    LaunchedEffect(initialNotificationId, initialNotificationOpenToken, initialNotificationOpenAttempt) {
        initialNotificationId?.takeIf(String::isNotBlank)?.let { notificationId ->
            viewModel.open(notificationId, initialNotificationOpenToken)
        }
    }
    LaunchedEffect(state.openedNotification?.id) {
        state.openedNotification?.let(onOpenNotification)
        if (state.openedNotification != null) viewModel.clearOpenedNotification()
    }
    val visibleItems = state.preferences?.let { preferences ->
        if (!preferences.inAppEnabled) emptyList()
        else state.items.filter { item ->
            NotificationPreferencePolicy.categoryEnabled(
                preferences,
                item.categoryKey ?: item.type
            )
        }
    } ?: emptyList()

    Column(
        modifier = modifier
            .testTag("settings-detail-notifications")
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(20.dp),
        verticalArrangement = Arrangement.spacedBy(14.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            TextButton(onClick = onBack, modifier = Modifier.testTag("settings-detail-back")) {
                Text("返回")
            }
            Column(modifier = Modifier.weight(1f).padding(horizontal = 12.dp)) {
                Text("通知", modifier = Modifier.testTag("settings-detail-title"), style = MaterialTheme.typography.headlineMedium)
                Text("收件箱保留最近 90 天通知，推送与分类设置仅作用于此设备。", style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            if (state.isLoading) CircularProgressIndicator(modifier = Modifier.padding(8.dp))
        }

        state.error?.let { MessageCard(it, isError = true) }
        state.status?.let { MessageCard(it, isError = false) }

        Text("当前设备", style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
        state.preferences?.let { preferences ->
            val systemPermissionGranted = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) ==
                    android.content.pm.PackageManager.PERMISSION_GRANTED
            } else {
                NotificationManagerCompat.from(context).areNotificationsEnabled()
            }
            PreferenceRow(
                title = "应用内通知",
                description = "在 PIM 通知收件箱中显示新事件",
                checked = preferences.inAppEnabled,
                enabled = !state.isSaving,
                testTag = "notification-in-app",
                onCheckedChange = viewModel::setInAppEnabled
            )
            PreferenceRow(
                title = "系统推送",
                description = state.capabilities?.let { capabilities ->
                    if (!firebaseClientConfigured && preferences.pushEnabled) "服务器保留本设备开启偏好，但此 Android 构建未配置 Firebase 客户端，当前没有 FCM 订阅。"
                    else if (!firebaseClientConfigured) "此 Android 构建未配置 Firebase 客户端，暂不能开启 FCM 订阅。"
                    else if (!capabilities.fcmConfigured) "此服务器尚未配置 FCM 发送服务。"
                    else if (!systemPermissionGranted) "需要授予系统通知权限后才能显示推送。"
                    else "允许 PIM 在后台接收消息并请求 Android 发布通知。"
                } ?: if (!firebaseClientConfigured && preferences.pushEnabled) "服务器保留本设备开启偏好，但此 Android 构建未配置 Firebase 客户端，当前没有 FCM 订阅。"
                    else if (!firebaseClientConfigured) "此 Android 构建未配置 Firebase 客户端，暂不能开启 FCM 订阅。"
                    else "检查推送服务状态中",
                checked = preferences.pushEnabled,
                enabled = !state.isSaving && (firebaseClientConfigured || preferences.pushEnabled),
                testTag = "notification-push",
                onCheckedChange = { enabled ->
                    if (enabled && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU &&
                        ContextCompat.checkSelfPermission(context, Manifest.permission.POST_NOTIFICATIONS) !=
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                    ) {
                        requestPermission.launch(Manifest.permission.POST_NOTIFICATIONS)
                    } else {
                        viewModel.setPushEnabled(enabled, systemPermissionGranted)
                    }
                }
            )
            Text(
                "FCM HTTP 2xx 只表示 provider 接受请求。NotificationManager.notify() 正常返回只表示 Android framework 接受本机发布调用，无法证明 OS 实际呈现或用户看见。framework 接受后，应用会异步提交仅记录本设备 local_post_accepted_at 的回执，不会把它当作系统显示、点击、关闭或账号已读。当前查看同一笔记时，事件只进入页面内状态刷新而不弹系统通知。用户打开通知时记录点击和账号已读，主动标记已读只记录账号已读，划除时记录本设备关闭。",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Spacer(Modifier.height(4.dp))
            Text("通知类别", style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            NotificationCenterViewModel.categories.forEach { category ->
                PreferenceRow(
                    title = category.label,
                    description = category.description,
                    checked = NotificationPreferencePolicy.categoryEnabled(preferences, category.key),
                    enabled = !state.isSaving,
                    testTag = "notification-category-" + category.key.replace('.', '-')
                ) { enabled -> viewModel.setCategoryEnabled(category.key, enabled) }
            }
        }

        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
        val visibleUnreadCount = visibleItems.count { !it.isRead }
        Text("收件箱（" + visibleUnreadCount + " 条未读）", style = MaterialTheme.typography.titleLarge)
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedButton(onClick = viewModel::refresh, enabled = !state.isLoading) { Text("刷新") }
                OutlinedButton(
                    onClick = { viewModel.markVisibleRead(visibleItems.filterNot { it.isRead }.map { it.id }) },
                    enabled = !state.isSaving && visibleUnreadCount > 0
                ) {
                    Text("收件箱全部已读")
                }
            }
        }
        if (visibleItems.isEmpty() && !state.isLoading && state.error == null) {
            Text(
                if (state.preferences?.inAppEnabled == false) "此设备已关闭通知收件箱显示。"
                else "当前设备已开启的类别中没有最近通知。",
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
        visibleItems.forEach { item ->
            NotificationCard(
                item = item,
                enabled = !state.isSaving,
                onOpen = { viewModel.open(item.id) },
                onRead = { viewModel.markRead(item.id) },
                onDismiss = { viewModel.dismiss(item.id) }
            )
        }
        if (state.canLoadMore) {
            OutlinedButton(
                onClick = viewModel::loadMore,
                enabled = !state.isLoading && !state.isLoadingMore,
                modifier = Modifier.testTag("notification-load-more")
            ) {
                if (state.isLoadingMore) CircularProgressIndicator(modifier = Modifier.padding(6.dp))
                else Text("加载更多")
            }
        }
    }
}

@Composable
private fun PreferenceRow(
    title: String,
    description: String,
    checked: Boolean,
    enabled: Boolean,
    testTag: String,
    onCheckedChange: (Boolean) -> Unit
) {
    Card(
        modifier = Modifier.fillMaxWidth().testTag(testTag),
        colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f).padding(end = 12.dp)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(description, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            }
            Switch(checked = checked, onCheckedChange = onCheckedChange, enabled = enabled)
        }
    }
}

@Composable
private fun NotificationCard(
    item: NotificationDto,
    enabled: Boolean,
    onOpen: () -> Unit,
    onRead: () -> Unit,
    onDismiss: () -> Unit
) {
    Card(modifier = Modifier.fillMaxWidth().testTag("notification-" + item.id)) {
        Column(
            modifier = Modifier.fillMaxWidth().padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(7.dp)
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(item.title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                Text(
                    if (item.isRead) "已读" else "未读",
                    color = if (item.isRead) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.primary
                )
            }
            Text(item.body, style = MaterialTheme.typography.bodyMedium)
            Text(
                notificationStateLabel(item),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Button(onClick = onOpen, enabled = enabled) { Text("打开详情") }
                if (!item.isRead) OutlinedButton(onClick = onRead, enabled = enabled) { Text("标记已读") }
                OutlinedButton(onClick = onDismiss, enabled = enabled) { Text("仅此设备关闭") }
            }
        }
    }
}

@Composable
private fun MessageCard(message: String, isError: Boolean) {
    Card(
        modifier = Modifier.fillMaxWidth(),
        colors = CardDefaults.cardColors(
            containerColor = if (isError) MaterialTheme.colorScheme.errorContainer
            else MaterialTheme.colorScheme.secondaryContainer
        )
    ) {
        Text(message, modifier = Modifier.padding(14.dp), color = if (isError)
            MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSecondaryContainer)
    }
}

private fun notificationStateLabel(item: NotificationDto): String = when {
    item.isInvalidated == true -> "来源已更新，通知内容可能过时"
    item.resolvedAt != null -> "问题已解决"
    item.sourceRunId != null -> "处理任务关联通知"
    else -> item.type
}
