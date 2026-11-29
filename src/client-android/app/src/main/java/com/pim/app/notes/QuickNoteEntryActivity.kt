package com.pim.app.notes

import android.content.Intent
import android.os.Bundle
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.lifecycle.lifecycleScope
import com.pim.app.MainActivity
import com.pim.core.auth.TokenManager
import com.pim.core.settings.ServerSettingsStore
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import timber.log.Timber

@AndroidEntryPoint
class QuickNoteEntryActivity : AppCompatActivity() {

    @Inject
    lateinit var notes: NoteRepository

    @Inject
    lateinit var entries: ExternalNoteCreationStore

    @Inject
    lateinit var tokenManager: TokenManager

    @Inject
    lateinit var serverSettings: ServerSettingsStore

    private var requestToken: String? = null
    private var started = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        requestToken = intent.getStringExtra(QuickNoteEntry.EXTRA_REQUEST_TOKEN)
            ?: savedInstanceState?.getString(STATE_TOKEN)
            ?: entries.newRequestToken()
        openOrRequestLogin()
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        intent.getStringExtra(QuickNoteEntry.EXTRA_REQUEST_TOKEN)
            ?.takeIf { it.isNotBlank() }
            ?.let { requestToken = it }
        if (!started) openOrRequestLogin()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putString(STATE_TOKEN, requestToken)
        super.onSaveInstanceState(outState)
    }

    private fun openOrRequestLogin() {
        if (started) return
        val token = requestToken ?: return
        if (!hasCurrentSession()) {
            entries.markPendingLogin(token)
            startActivity(MainActivity.intentForPendingQuickNote(this))
            finish()
            return
        }
        started = true
        lifecycleScope.launch {
            try {
                notes.initialize()
                if (notes.state.value.loadFailed) {
                    throw IllegalStateException("本机笔记库无法读取")
                }
                val resolved = entries.createOrResume(
                    requestToken = token,
                    noteExists = { notes.state.value.documents.containsKey(it) },
                    create = notes::create,
                )
                entries.clearPendingLogin(token)
                startActivity(
                    NativeNotesActivity.intent(
                        context = this@QuickNoteEntryActivity,
                        id = resolved.noteId,
                        fromLibrary = true,
                        startRecording = true,
                    )
                )
                finish()
            } catch (error: CancellationException) {
                throw error
            } catch (error: Exception) {
                Timber.e(error, "系统快捷入口无法创建或打开笔记")
                showCreationFailure(error)
            }
        }
    }

    private fun showCreationFailure(error: Exception) {
        if (isFinishing || isDestroyed) return
        AlertDialog.Builder(this)
            .setTitle("无法新建笔记")
            .setMessage(
                "${error.message ?: "本机笔记库不可用"}\n\n" +
                    "原请求与已有草稿均保留。可以在这里重试，或关闭后从原入口再次新建。"
            )
            .setPositiveButton("重试") { dialog, _ ->
                dialog.dismiss()
                started = false
                openOrRequestLogin()
            }
            .setNegativeButton("关闭") { dialog, _ ->
                entries.clearPendingLogin(requestToken)
                dialog.dismiss()
                finish()
            }
            .setOnCancelListener {
                entries.clearPendingLogin(requestToken)
                finish()
            }
            .show()
    }

    private fun hasCurrentSession(): Boolean {
        val baseUrl = serverSettings.getBaseUrl()
        return !baseUrl.isBlank() &&
            !tokenManager.getAccessTokenForServer(baseUrl).isNullOrBlank()
    }

    companion object {
        private const val STATE_TOKEN = "quick-note-request-token"
    }
}
