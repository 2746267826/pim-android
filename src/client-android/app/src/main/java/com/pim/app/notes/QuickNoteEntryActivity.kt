package com.pim.app.notes

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.input.PasswordVisualTransformation
import androidx.compose.ui.text.input.VisualTransformation
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import com.pim.app.R
import com.pim.app.ui.theme.AppearancePreference
import com.pim.app.ui.theme.PimAppTheme
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.launch

@AndroidEntryPoint
class QuickNoteEntryActivity : ComponentActivity() {
    private val model: QuickNoteViewModel by viewModels()
    @Inject lateinit var appearancePreference: AppearancePreference

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        if (intent.action != QuickNoteEntry.ACTION_CREATE) {
            finish()
            return
        }
        setContent {
            val appearance by appearancePreference.mode.collectAsStateWithLifecycle()
            val result by model.result.collectAsStateWithLifecycle()
            BackHandler { model.cancel() }
            PimAppTheme(appearance) { QuickNoteEntryScreen(model, result) }
        }
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                model.result.collect { result ->
                    when (result) {
                        is QuickNoteResult.Ready -> model.open(result) { id ->
                            startActivity(NativeNotesActivity.intent(this@QuickNoteEntryActivity, id, fromLibrary = true))
                            finish()
                        }
                        QuickNoteResult.Done -> finish()
                        else -> Unit
                    }
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        if (!isFinishing) model.resume()
    }
}

@Composable
private fun QuickNoteEntryScreen(model: QuickNoteViewModel, result: QuickNoteResult) {
    var address by rememberSaveable { mutableStateOf(model.serverUrl) }
    Surface(Modifier.fillMaxSize()) {
        Column(
            modifier = Modifier.imePadding().verticalScroll(rememberScrollState()).padding(24.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp, Alignment.CenterVertically),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Text(stringResource(R.string.quick_note_label), style = MaterialTheme.typography.headlineSmall)
            when (result) {
                is QuickNoteResult.Server -> {
                    OutlinedTextField(
                        value = address, onValueChange = { address = it }, singleLine = true,
                        label = { Text("服务器地址") }, placeholder = { Text("https://example.com/api/v1/") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Uri),
                        modifier = Modifier.fillMaxWidth().testTag("quick-note-server"),
                    )
                    result.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(
                        onClick = { model.connect(address) }, enabled = address.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().testTag("quick-note-connect"),
                    ) { Text("连接并继续") }
                }
                is QuickNoteResult.Login -> {
                    Text(model.serverUrl, style = MaterialTheme.typography.bodyMedium)
                    var username by rememberSaveable(model.serverUrl) { mutableStateOf(result.username) }
                    var secret by remember { mutableStateOf("") }
                    var visible by remember { mutableStateOf(false) }
                    OutlinedTextField(
                        value = username, onValueChange = { username = it }, singleLine = true,
                        label = { Text("用户名或邮箱") },
                        modifier = Modifier.fillMaxWidth().testTag("quick-note-user"),
                    )
                    OutlinedTextField(
                        value = secret, onValueChange = { secret = it }, singleLine = true,
                        label = { Text("密码") },
                        keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Password),
                        visualTransformation = if (visible) VisualTransformation.None else PasswordVisualTransformation(),
                        trailingIcon = {
                            TextButton(onClick = { visible = !visible }) { Text(if (visible) "隐藏密码" else "显示密码") }
                        },
                        modifier = Modifier.fillMaxWidth().testTag("quick-note-secret"),
                    )
                    result.message?.let { Text(it, color = MaterialTheme.colorScheme.error) }
                    Button(
                        onClick = { model.signIn(username, secret) },
                        enabled = username.isNotBlank() && secret.isNotBlank(),
                        modifier = Modifier.fillMaxWidth().testTag("quick-note-login"),
                    ) { Text("登录并新建笔记") }
                    TextButton(onClick = model::editServer) { Text("更换服务器") }
                }
                is QuickNoteResult.Retry -> {
                    Text(result.message, color = MaterialTheme.colorScheme.error)
                    Button(onClick = model::retry) { Text("重试") }
                }
                else -> CircularProgressIndicator()
            }
            TextButton(onClick = model::cancel) { Text("取消") }
        }
    }
}
