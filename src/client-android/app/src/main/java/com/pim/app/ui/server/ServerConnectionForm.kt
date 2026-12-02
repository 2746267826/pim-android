package com.pim.app.ui.server

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Visibility
import androidx.compose.material.icons.filled.VisibilityOff
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import com.pim.app.status.ConnectionFailureKind
import com.pim.app.status.ConnectionProbeOutcome
import com.pim.app.status.ConnectionProbeResult
import com.pim.app.status.StatusDisplayText
import com.pim.core.settings.ServerUrlValidationResult
import com.pim.core.settings.ServerUrlValidator

/**
 * Shared state and wording for the first-run and Settings server form.
 *
 * L09 L58/L84 requires both entrances to use the same address validation,
 * connection-probe feedback and login-field semantics. Keep the texts here so a
 * change cannot drift between the two screens.
 */
data class ServerAddressFieldState(
    val value: String = "",
    val persistedValue: String = "",
    val warnings: Set<String> = emptySet(),
    val error: String? = null,
) {
    val isDirty: Boolean get() = value != persistedValue
    val normalized: String get() = ServerUrlValidator.validate(value).normalizedUrl
}

object ServerConnectionFormLogic {
    const val CONNECTING_TEXT = "正在连接…"
    const val CONNECTED_TEXT = "连接成功。"
    const val INVALID_ADDRESS_TEXT = "请检查 API 地址。"
    const val COMMIT_FAILED_TEXT = "服务器地址无法保存，请重试。"
    const val SESSION_CLEAR_FAILED_TEXT = "切换服务器未完成，旧登录状态未被清除；请重试。"

    fun fromPersisted(address: String): ServerAddressFieldState {
        val validation = ServerUrlValidator.validate(address)
        return ServerAddressFieldState(
            value = address,
            persistedValue = address,
            warnings = validation.warnings,
            error = validation.reasonCode
                ?.takeUnless { validation.isValid || address.isBlank() }
                ?.let(::errorText),
        )
    }

    fun edit(current: ServerAddressFieldState, value: String): ServerAddressFieldState {
        val validation = ServerUrlValidator.validate(value)
        return current.copy(
            value = value,
            warnings = validation.warnings,
            // An empty field while typing is not an error yet; submit actions still
            // validate and show [INVALID_ADDRESS_TEXT] before probing or saving.
            error = validation.reasonCode?.takeUnless { validation.isValid || value.isBlank() }
                ?.let(::errorText),
        )
    }

    fun validationOf(value: String): ServerUrlValidationResult = ServerUrlValidator.validate(value)

    fun errorText(reasonCode: String?): String = when (reasonCode) {
        null, "" -> INVALID_ADDRESS_TEXT
        else -> "地址问题：${StatusDisplayText.apiReason(reasonCode)}"
    }

    fun probeError(result: ConnectionProbeResult): String? {
        if (result.outcome != ConnectionProbeOutcome.Blocked &&
            result.capabilities.mobileItemResultsV1
        ) {
            return null
        }
        return when (result.failureKind) {
            ConnectionFailureKind.InvalidUrl -> "API 地址无效。"
            ConnectionFailureKind.Dns -> "无法解析服务器地址。"
            ConnectionFailureKind.Connect -> "无法连接服务器。"
            ConnectionFailureKind.Timeout -> "连接服务器超时。"
            ConnectionFailureKind.Tls -> "TLS 安全连接失败。"
            ConnectionFailureKind.Http -> result.safeMessage ?: "服务器返回了 HTTP 错误。"
            ConnectionFailureKind.WrongPath -> "API 路径不正确，请使用 /api/v1/ 地址。"
            ConnectionFailureKind.Unauthorized -> "服务器拒绝了当前会话，请重新登录。"
            ConnectionFailureKind.IncompatibleVersion -> result.safeMessage ?: "服务器版本不兼容。"
            null -> "无法连接服务器。"
        }
    }

    fun supportsNativeLogin(result: ConnectionProbeResult): Boolean =
        result.capabilities.mobileItemResultsV1 && result.outcome != ConnectionProbeOutcome.Blocked
}

/**
 * The one address form rendered by both the formal first-run screen and Settings.
 * Callers keep their existing test tags while the shared parent tag proves the
 * same form is actually mounted in both entrances.
 */
@Composable
fun ServerConnectionForm(
    state: ServerAddressFieldState,
    isBusy: Boolean,
    status: String?,
    addressTag: String,
    errorTag: String,
    onAddressChange: (String) -> Unit,
    modifier: Modifier = Modifier,
    actions: @Composable ColumnScope.() -> Unit,
) {
    Column(
        modifier = modifier.fillMaxWidth().testTag("server-connection-form"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = state.value,
            onValueChange = onAddressChange,
            modifier = Modifier.fillMaxWidth().testTag(addressTag),
            enabled = !isBusy,
            label = { Text("API 地址") },
            placeholder = { Text("https://pim.example.com/api/v1/") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                keyboardType = KeyboardType.Uri,
            ),
        )
        if (state.warnings.contains("real-device-localhost")) {
            Text(
                "真机上的 127.0.0.1 指向手机本机，通常无法连接你的服务器。",
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        if (state.warnings.contains("cleartext-http")) {
            Text(
                "当前使用本机或模拟器开发地址的 HTTP 连接；正式服务器必须使用 HTTPS。",
                color = MaterialTheme.colorScheme.tertiary,
            )
        }
        state.error?.let {
            Text(it, color = MaterialTheme.colorScheme.error, modifier = Modifier.testTag(errorTag))
        }
        status?.let {
            Text(it, color = MaterialTheme.colorScheme.primary, modifier = Modifier.testTag("server-connection-status"))
        }
        actions()
    }
}

/**
 * Shared username/password/login controls used by the root login screen and the
 * Settings account section. First-run hands off to the same root login screen
 * after a successful connection.
 */
@Composable
fun AccountCredentialsForm(
    username: String,
    password: String,
    showPassword: Boolean,
    isBusy: Boolean,
    status: String?,
    statusIsError: Boolean,
    usernameTag: String,
    passwordTag: String,
    toggleTag: String,
    submitTag: String,
    statusTag: String,
    onUsernameChange: (String) -> Unit,
    onPasswordChange: (String) -> Unit,
    onTogglePassword: () -> Unit,
    onSubmit: () -> Unit,
    modifier: Modifier = Modifier,
    submitEnabled: Boolean = !isBusy && username.isNotBlank() && password.isNotBlank(),
) {
    Column(
        modifier = modifier.fillMaxWidth().testTag("account-credentials-form"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        OutlinedTextField(
            value = username,
            onValueChange = onUsernameChange,
            modifier = Modifier.fillMaxWidth().testTag(usernameTag),
            enabled = !isBusy,
            label = { Text("用户名或邮箱") },
            singleLine = true,
            keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.None),
        )
        OutlinedTextField(
            value = password,
            onValueChange = onPasswordChange,
            modifier = Modifier.fillMaxWidth().testTag(passwordTag),
            enabled = !isBusy,
            label = { Text("密码") },
            singleLine = true,
            visualTransformation = if (showPassword) {
                VisualTransformation.None
            } else {
                PasswordVisualTransformation()
            },
            keyboardOptions = KeyboardOptions(
                capitalization = KeyboardCapitalization.None,
                keyboardType = KeyboardType.Password,
            ),
            trailingIcon = {
                IconButton(onClick = onTogglePassword, modifier = Modifier.testTag(toggleTag)) {
                    Icon(
                        if (showPassword) Icons.Default.VisibilityOff else Icons.Default.Visibility,
                        contentDescription = if (showPassword) "隐藏密码" else "显示密码",
                    )
                }
            },
        )
        status?.let {
            Text(
                it,
                color = if (statusIsError) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.primary,
                modifier = Modifier.testTag(statusTag),
            )
        }
        androidx.compose.material3.Button(
            onClick = onSubmit,
            enabled = submitEnabled,
            modifier = Modifier.fillMaxWidth().testTag(submitTag),
        ) {
            Text(if (isBusy) "登录中" else "登录")
        }
    }
}
