package com.pim.app.notes

import com.pim.core.network.AuthRefreshCoordinator
import java.io.IOException
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import retrofit2.HttpException
import timber.log.Timber

internal sealed interface QuickNoteResult {
    data object Working : QuickNoteResult
    data class Server(val message: String? = null) : QuickNoteResult
    data class Login(val message: String? = null, val username: String = "") : QuickNoteResult
    data class Retry(val message: String) : QuickNoteResult
    data class Ready(val noteId: String, val target: NoteUploadTarget) : QuickNoteResult
    data object Done : QuickNoteResult
}

/**
 * Reserve the note UUID as the request ID before sign-in. SavedStateHandle retains it across
 * recreation and the existing on-disk binding fixes its owner before the first publication.
 * Only a successful handoff (or explicit cancellation) releases the next external action.
 */
@Singleton
internal class QuickNoteCoordinator @Inject constructor(
    private val notes: NoteRepository,
    private val bindings: NoteSearchBindingStore,
    private val uploads: NoteUploadRepository,
    private val refresh: AuthRefreshCoordinator,
) {
    private val creation = Mutex()
    @Volatile private var activeId: String? = null

    @Synchronized fun begin(restoredId: String? = null): String {
        val restored = restoredId?.takeIf(::validNoteId)
        if (activeId == null) activeId = restored ?: newNoteId()
        return restored ?: checkNotNull(activeId)
    }

    @Synchronized fun cancel(id: String) {
        if (activeId == id) activeId = null
    }

    suspend fun prepare(id: String, signedInGeneration: Long? = null): QuickNoteResult = withContext(Dispatchers.IO) {
        creation.withLock {
            if (activeId != id) return@withLock QuickNoteResult.Done
            val target = uploads.target() ?: return@withLock QuickNoteResult.Login()
            if (signedInGeneration != null && target.generation != signedInGeneration) return@withLock identityChanged()
            try {
                if (!refresh.refreshIfExpired(target.binding.serverIdentity)) {
                    return@withLock QuickNoteResult.Login("登录已失效，请重新登录后继续。", target.name)
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: IOException) {
                // The existing owner may write offline. A rejected session is cleared by refresh.
            } catch (error: HttpException) {
                if (error.code() !in 500..599) return@withLock QuickNoteResult.Retry("登录状态检查失败，请重试。")
            }
            if (activeId != id) return@withLock QuickNoteResult.Done
            if (!isCurrent(target)) return@withLock identityChanged()
            notes.initialize()
            if (activeId != id) return@withLock QuickNoteResult.Done
            val state = notes.state.value
            if (!state.loaded) {
                Timber.w("Quick note initialization failed")
                return@withLock QuickNoteResult.Retry(state.loadFailure?.reason ?: "本机笔记库暂时无法读取")
            }
            if (!isCurrent(target)) return@withLock identityChanged()
            val marker = bindings.read(id)
            if (marker != null && marker != target.binding) return@withLock identityChanged()
            if (marker == null && (bindings.hasMarker(id) || state.entries.any { it.id == id })) {
                return@withLock QuickNoteResult.Retry("无法确认本机草稿的账号归属，已保留原稿。")
            }
            if (state.entries.any { it.id == id && it.damaged }) {
                notes.retryReadNote(id)
                val damaged = notes.state.value.entries.firstOrNull { it.id == id && it.damaged }
                if (damaged != null) return@withLock QuickNoteResult.Retry(damaged.readProblem ?: "本机草稿暂时无法读取")
            }
            try {
                currentCoroutineContext().ensureActive()
                if (activeId != id) return@withLock QuickNoteResult.Done
                if (!isCurrent(target)) return@withLock identityChanged()
                if (id !in notes.state.value.documents) notes.create(id, target.binding)
                notes.checkpoint(id)
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (error: Exception) {
                Timber.w("Quick note checkpoint failed (%s)", error.javaClass.simpleName)
                return@withLock QuickNoteResult.Retry(noteSaveProblemText(error))
            }
            if (activeId != id) return@withLock QuickNoteResult.Done
            if (!isCurrent(target)) return@withLock identityChanged()
            QuickNoteResult.Ready(id, target)
        }
    }

    @Synchronized fun open(ready: QuickNoteResult.Ready, launch: (String) -> Unit): QuickNoteResult {
        if (activeId != ready.noteId) return QuickNoteResult.Done
        if (!isCurrent(ready.target)) return identityChanged()
        try {
            launch(ready.noteId)
        } catch (error: Exception) {
            Timber.w("Quick note editor launch failed (%s)", error.javaClass.simpleName)
            return QuickNoteResult.Retry("笔记已保存到本机，暂时无法打开编辑页。")
        }
        activeId = null
        return QuickNoteResult.Done
    }

    private fun isCurrent(expected: NoteUploadTarget): Boolean {
        val current = uploads.target() ?: return false
        return current.generation == expected.generation && current.binding == expected.binding
    }

    private fun identityChanged() = QuickNoteResult.Login("账号或服务器已变化，请登录原账号和服务器后继续。")
}
