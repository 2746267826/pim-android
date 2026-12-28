package com.pim.app.ui.account

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Login
import androidx.compose.material.icons.filled.Logout
import androidx.compose.material.icons.filled.Sync
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.pim.app.status.StatusDisplayText
import com.pim.app.ui.components.PimSection
import com.pim.core.contract.AdminUserDto

@Composable
fun AccountAccessScreen(viewModel: AccountAccessViewModel, modifier: Modifier = Modifier) {
    val state by viewModel.state.collectAsStateWithLifecycle()
    Column(
        modifier = modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 20.dp, vertical = 28.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Column(
            modifier = Modifier.fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = if (state.isServerConfigured) "登录 PIM" else "连接 PIM 服务器",
                style = MaterialTheme.typography.headlineMedium,
                modifier = Modifier.testTag("account-access-title"),
            )
            Text(
                text = if (state.isServerConfigured) {
                    "登录后进入今日。已有会话会在网络恢复后自动续期。"
                } else {
                    "输入服务器 API 地址并连接，然后使用你的账号登录。"
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        AccountAccessPanel(viewModel, state, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
fun AccountAccessPanel(
    viewModel: AccountAccessViewModel,
    state: AccountAccessUiState,
    modifier: Modifier = Modifier,
) {
    var username by rememberSaveable(state.serverAddress) { mutableStateOf(state.rememberedUsername) }
    var password by remember { mutableStateOf("") }
    var passwordVisible by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(state.rememberedUsername) {
        if (state.rememberedUsername.isNotBlank()) username = state.rememberedUsername
    }
    LaunchedEffect(state.hasCurrentSession) {
        if (state.hasCurrentSession) password = ""
    }
    LaunchedEffect(state.serverAddress) {
        password = ""
    }

    Column(modifier = modifier, verticalArrangement = Arrangement.spacedBy(16.dp)) {
        PimSection("服务器") {
            OutlinedTextField(
                value = state.addressDraft,
                onValueChange = viewModel::updateAddressDraft,
                modifier = Modifier.fillMaxWidth().testTag("settings-api-address-field"),
                label = { Text("服务器 API 地址") },
                placeholder = { Text("https://pim.example.com/api/v1/") },
                singleLine = true,
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                enabled = !state.isBusy,
            )
            if (state.addressWarnings.contains("real-device-localhost")) {
                Text(
                    "真机上的 127.0.0.1 指向手机本机，通常无法连接你的服务器。",
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            if (state.addressWarnings.contains("cleartext-http")) {
                Text(
                    "当前使用本机或模拟器开发地址的 HTTP 连接；正式服务器必须使用 HTTPS。",
                    color = MaterialTheme.colorScheme.tertiary,
                )
            }
            state.addressError?.let { reason ->
                Text(
                    "地址问题：" + StatusDisplayText.apiReason(reason),
                    color = MaterialTheme.colorScheme.error,
                )
            }
            Button(
                onClick = viewModel::connectServer,
                enabled = !state.isBusy,
                modifier = Modifier.fillMaxWidth().testTag("account-connect-server"),
            ) {
                if (state.isBusy) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                } else {
                    androidx.compose.material3.Icon(Icons.Default.Sync, contentDescription = null)
                }
                Spacer(Modifier.width(6.dp))
                Text(if (state.isServerConfigured) "连接并保存" else "连接并继续")
            }
        }

        PimSection("账号") {
            if (state.hasCurrentSession) {
                Text("当前状态：已登录", color = MaterialTheme.colorScheme.primary)
                Text("服务器：" + state.serverAddress, style = MaterialTheme.typography.bodySmall)
                OutlinedButton(
                    onClick = viewModel::logout,
                    enabled = !state.isBusy,
                    modifier = Modifier.fillMaxWidth().testTag("account-logout"),
                ) {
                    androidx.compose.material3.Icon(Icons.Default.Logout, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text("退出登录")
                }
            } else {
                OutlinedTextField(
                    value = username,
                    onValueChange = { username = it },
                    modifier = Modifier.fillMaxWidth().testTag("account-username-field"),
                    label = { Text("用户名或邮箱") },
                    singleLine = true,
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
                    enabled = !state.isBusy,
                )
                OutlinedTextField(
                    value = password,
                    onValueChange = { password = it },
                    modifier = Modifier.fillMaxWidth().testTag("account-password-field"),
                    label = { Text("密码") },
                    singleLine = true,
                    visualTransformation = if (passwordVisible) VisualTransformation.None else PasswordVisualTransformation(),
                    keyboardOptions = KeyboardOptions(
                        capitalization = KeyboardCapitalization.None,
                        keyboardType = KeyboardType.Password,
                    ),
                    trailingIcon = {
                        TextButton(onClick = { passwordVisible = !passwordVisible }) {
                            androidx.compose.material3.Icon(
                                if (passwordVisible) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                                contentDescription = if (passwordVisible) "隐藏密码" else "显示密码",
                            )
                        }
                    },
                    enabled = !state.isBusy,
                )
                Button(
                    onClick = { viewModel.login(username, password) },
                    enabled = !state.isBusy && state.isServerConfigured && username.isNotBlank() && password.isNotBlank(),
                    modifier = Modifier.fillMaxWidth().testTag("account-login"),
                ) {
                    androidx.compose.material3.Icon(Icons.Default.Login, contentDescription = null)
                    Spacer(Modifier.width(6.dp))
                    Text(if (state.isBusy) "登录中" else "登录")
                }
            }
            state.status?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
        }

        if (state.hasCurrentSession) {
            AdminUserManagementSection(viewModel, state)
        }
    }
}

@Composable
private fun AdminUserManagementSection(viewModel: AccountAccessViewModel, state: AccountAccessUiState) {
    PimSection("用户管理") {
        if (state.adminUsers == null) {
            OutlinedButton(
                onClick = viewModel::loadAdminUsers,
                enabled = !state.isLoadingAdminUsers && !state.isAdminOperationBusy,
                modifier = Modifier.fillMaxWidth().testTag("admin-users-open"),
            ) {
                if (state.isLoadingAdminUsers) {
                    CircularProgressIndicator(modifier = Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(6.dp))
                }
                Text(if (state.isLoadingAdminUsers) "正在读取用户…" else "打开用户管理")
            }
        } else {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                OutlinedButton(
                    onClick = viewModel::loadAdminUsers,
                    enabled = !state.isLoadingAdminUsers && !state.isAdminOperationBusy,
                    modifier = Modifier.weight(1f),
                ) {
                    Text(if (state.isLoadingAdminUsers) "正在刷新…" else "刷新")
                }
                Button(
                    onClick = { viewModel.showCreateUserForm(!state.isCreateUserFormVisible) },
                    enabled = !state.isAdminOperationBusy,
                    modifier = Modifier.weight(1f).testTag("admin-user-create-open"),
                ) {
                    Text(if (state.isCreateUserFormVisible) "收起建号" else "创建账号")
                }
            }
            if (state.isCreateUserFormVisible) CreateUserForm(viewModel, state.isAdminOperationBusy)
            if (state.adminUsers.isEmpty()) {
                Text("暂无用户。")
            } else {
                state.adminUsers.forEach { user -> AdminUserRow(viewModel, user, state.isAdminOperationBusy) }
            }
        }
        state.adminStatus?.let { Text(it, color = MaterialTheme.colorScheme.onSurfaceVariant) }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun CreateUserForm(viewModel: AccountAccessViewModel, busy: Boolean) {
    var username by rememberSaveable { mutableStateOf("") }
    var email by rememberSaveable { mutableStateOf("") }
    var displayName by rememberSaveable { mutableStateOf("") }
    var password by remember { mutableStateOf("") }
    var role by rememberSaveable { mutableStateOf("user") }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.testTag("admin-user-create-form")) {
        OutlinedTextField(
            username,
            { username = it },
            modifier = Modifier.fillMaxWidth().testTag("admin-user-username-field"),
            label = { Text("用户名") },
            singleLine = true,
            enabled = !busy,
        )
        OutlinedTextField(
            email,
            { email = it },
            modifier = Modifier.fillMaxWidth().testTag("admin-user-email-field"),
            label = { Text("邮箱") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Email, capitalization = KeyboardCapitalization.None),
            enabled = !busy,
        )
        OutlinedTextField(
            displayName,
            { displayName = it },
            modifier = Modifier.fillMaxWidth().testTag("admin-user-display-name-field"),
            label = { Text("显示名称（可选）") },
            singleLine = true,
            enabled = !busy,
        )
        OutlinedTextField(
            password,
            { password = it },
            modifier = Modifier.fillMaxWidth().testTag("admin-user-password-field"),
            label = { Text("初始密码") },
            singleLine = true,
            visualTransformation = PasswordVisualTransformation(),
            keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
            enabled = !busy,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FilterChip(selected = role == "user", onClick = { role = "user" }, label = { Text("普通用户") }, enabled = !busy)
            FilterChip(selected = role == "admin", onClick = { role = "admin" }, label = { Text("管理员") }, enabled = !busy)
        }
        Button(
            onClick = {
                viewModel.createAdminUser(username, email, password, displayName, role)
                password = ""
            },
            enabled = !busy && username.isNotBlank() && email.isNotBlank() && password.isNotBlank(),
            modifier = Modifier.fillMaxWidth().testTag("admin-user-create-submit"),
        ) {
            Text("创建账号")
        }
    }
}

@Composable
private fun AdminUserRow(viewModel: AccountAccessViewModel, user: AdminUserDto, busy: Boolean) {
    Column(
        modifier = Modifier.fillMaxWidth().testTag("admin-user-" + user.id),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Text(user.displayName?.takeIf(String::isNotBlank) ?: user.username, style = MaterialTheme.typography.titleSmall)
        Text(user.username + " · " + user.email, style = MaterialTheme.typography.bodySmall)
        Text(
            (if (user.role == "admin") "管理员" else "普通用户") + " · " + (if (user.isActive) "已启用" else "已停用"),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.testTag("admin-user-state-" + user.id),
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedButton(
                onClick = { viewModel.updateAdminUserRole(user.id, if (user.role == "admin") "user" else "admin") },
                enabled = !busy,
                modifier = Modifier.testTag("admin-user-role-" + user.id),
            ) {
                Text(if (user.role == "admin") "改为普通用户" else "设为管理员")
            }
            OutlinedButton(
                onClick = { viewModel.updateAdminUserStatus(user.id, !user.isActive) },
                enabled = !busy,
                modifier = Modifier.testTag("admin-user-status-" + user.id),
            ) {
                Text(if (user.isActive) "停用" else "启用")
            }
        }
    }
}
