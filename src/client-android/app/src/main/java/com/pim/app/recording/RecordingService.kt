package com.pim.app.recording

import android.app.NotificationManager
import android.app.Service
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import androidx.core.app.ServiceCompat
import com.pim.app.notes.NoteMaterialSaveCoordinator
import dagger.hilt.android.AndroidEntryPoint
import javax.inject.Inject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch

@AndroidEntryPoint
class RecordingService : Service() {
    @Inject lateinit var repository: RecordingRepository
    @Inject lateinit var materialSaves: NoteMaterialSaveCoordinator
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val commands = Channel<Command>(Channel.UNLIMITED)
    private var started = false
    internal var openInput: (onSilenced: () -> Unit) -> PcmInput = { AndroidPcmInput(it) }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val action = intent?.action
        if (!started) {
            val continuingId = when (action) {
                RecordingController.START -> null
                RecordingController.CONTINUE -> intent?.getStringExtra(RecordingController.SESSION)
                    ?: run { stopSelf(); return START_NOT_STICKY }
                else -> { stopSelf(); return START_NOT_STICKY }
            }
            RecordingPermissionsInspector.inspect(this).startProblem()?.let {
                repository.report(it); stopSelf(); return START_NOT_STICKY
            }
            val available = noBackupFilesDir.usableSpace
            val storageBlocked = if (continuingId == null) {
                !RecordingStoragePolicy.canStart(available)
            } else {
                !RecordingStoragePolicy.canContinue(available)
            }
            if (storageBlocked) {
                repository.report(
                    RecordingProblem.Storage,
                    RecordingStorageNotice(available),
                    intent?.getStringExtra(RecordingController.NOTE),
                )
                stopSelf()
                return START_NOT_STICKY
            }
            RecordingNotifications.createChannel(this)
            try {
                val notification = RecordingNotifications.build(this, RecordingState(preparing = true))
                if (Build.VERSION.SDK_INT >= 30) startForeground(RecordingNotifications.ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
                else startForeground(RecordingNotifications.ID, notification)
            } catch (_: Exception) {
                repository.report(RecordingProblem.Foreground); stopSelf(); return START_NOT_STICKY
            }
            started = true
            scope.launch {
                capture(
                    noteId = intent?.getStringExtra(RecordingController.NOTE),
                    continuingId = continuingId,
                )
            }
        } else if (action != null && action != RecordingController.START && action != RecordingController.CONTINUE) {
            val sessionId = intent.getStringExtra(RecordingController.SESSION)
            var endSignalCommitted = true
            if (action == RecordingController.FINISH) {
                // Commit the system-owned end signal at the entry boundary, before the command is
                // queued: a capture thread blocked in read() must not leave a window where the
                // service has acknowledged FINISH but the process can die with no durable signal.
                val current = repository.state.value.session
                if (sessionId != null && current != null && current.active && current.id == sessionId) {
                    endSignalCommitted = repository.markEndRequested(sessionId)
                }
            }
            commands.trySend(Command(action, sessionId, endSignalCommitted = endSignalCommitted))
        }
        return START_NOT_STICKY
    }

    private suspend fun capture(noteId: String?, continuingId: String?) {
        var input: PcmInput? = null
        var failure: RecordingProblem? = null
        var resumeAttempted = false
        var pendingContinue = continuingId != null
        var automaticContinue = false
        var resumed = false
        var userStoppedAtMillis: Long? = null
        val wake = getSystemService(PowerManager::class.java).newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "PIM:recording").apply {
            setReferenceCounted(false)
        }
        try {
            try {
                if (continuingId == null) repository.start(noteId)
                else repository.prepareContinue(continuingId, noteId)
            } catch (error: Exception) {
                failure = RecordingStoragePolicy.problemFor(error); return
            }
            val buffer = ShortArray(RecordingPolicy.SAMPLE_RATE / 10)
            var lastNotification = 0L
            capture@ while (true) {
                val inputToken = Any()
                val inputSession = checkNotNull(repository.state.value.session)
                val opened = try {
                    openInput {
                        commands.trySend(Command(INPUT_LOST, inputSession.id, inputToken))
                    }
                } catch (error: Exception) {
                    Log.w(TAG, "recording input open failed: ${error.javaClass.simpleName}")
                    failure = RecordingStoragePolicy.problemFor(error); null
                }
                if (opened != null) {
                    try {
                        opened.start()
                        input = opened
                    } catch (error: Exception) {
                        Log.w(TAG, "recording input start failed: ${error.javaClass.simpleName}")
                        try { opened.close() } catch (_: Exception) {}
                        failure = RecordingStoragePolicy.problemFor(error)
                        input = null
                    }
                } else {
                    input = null
                }
                if (input == null) {
                    if (resumeAfterInterruption(failure, resumeAttempted)) {
                        resumeAttempted = true
                        pendingContinue = true
                        automaticContinue = true
                        continue@capture
                    }
                    break@capture
                }
                if (pendingContinue) {
                    try {
                        repository.continueAfterInterruption(automatic = automaticContinue)
                        pendingContinue = false
                        resumed = automaticContinue
                        if (automaticContinue) {
                            Log.i(TAG, "recording automatic recovery succeeded")
                        }
                        automaticContinue = false
                        failure = null
                        lastNotification = 0
                    } catch (error: Exception) {
                        Log.e(
                            TAG,
                            "recording automatic recovery failed while opening the next segment: ${error.javaClass.simpleName}",
                        )
                        failure = RecordingProblem.Storage
                        repository.report(
                            RecordingProblem.Storage,
                            RecordingStorageNotice(noBackupFilesDir.usableSpace),
                            repository.state.value.session?.noteId,
                        )
                        try { input?.close() } catch (_: Exception) {}
                        input = null
                        break@capture
                    }
                }
                wake.acquire()
                var lastInput = SystemClock.elapsedRealtime()
                var lastHealthCheck = lastInput
                var finished = false
                recording@ while (true) {
                    currentCoroutineContext().ensureActive()
                    val active = input ?: break@recording
                    val command = if (repository.state.value.session?.phase == RecordingPhase.Paused) {
                        commands.receive()
                    } else commands.tryReceive().getOrNull()
                    if (command != null) {
                        val session = checkNotNull(repository.state.value.session)
                        if (command.action == INPUT_LOST && command.inputToken !== inputToken) continue@recording
                        if (command.action == INPUT_LOST && session.phase == RecordingPhase.Paused) continue@recording
                        if (command.action == INPUT_LOST) {
                            Log.w(TAG, "recording input was silenced; automatic recovery may be attempted")
                            failure = RecordingProblem.Silenced
                            break@recording
                        }
                        // Old notification actions must never control a later recording.
                        if (command.sessionId != session.id) continue@recording
                        when (command.action) {
                            RecordingController.FINISH -> {
                                userStoppedAtMillis = System.currentTimeMillis()
                                finished = true
                                // The entry boundary already made the single authoritative mark.
                                // Never call mark() again to wash a partial failure into success.
                                if (!command.endSignalCommitted) failure = RecordingProblem.Storage
                                break@recording
                            }
                            RecordingController.PAUSE -> if (session.phase == RecordingPhase.Recording) {
                                try {
                                    active.pause()
                                    repository.pause()
                                    if (wake.isHeld) wake.release()
                                } catch (error: Exception) {
                                    Log.w(TAG, "recording pause failed: ${error.javaClass.simpleName}")
                                    failure = RecordingStoragePolicy.problemFor(error)
                                    break@recording
                                }
                            }
                            RecordingController.RESUME -> if (session.phase == RecordingPhase.Paused) {
                                val available = noBackupFilesDir.usableSpace
                                if (!RecordingStoragePolicy.canContinue(available)) {
                                    repository.report(
                                        RecordingProblem.Storage,
                                        RecordingStorageNotice(available),
                                        session.noteId,
                                    )
                                    failure = RecordingProblem.Storage
                                    break@recording
                                }
                                try {
                                    repository.resume()
                                    active.start()
                                    wake.acquire()
                                    lastInput = SystemClock.elapsedRealtime()
                                } catch (error: Exception) {
                                    Log.w(TAG, "recording resume failed: ${error.javaClass.simpleName}")
                                    failure = RecordingStoragePolicy.problemFor(error)
                                    break@recording
                                }
                            }
                        }
                        lastNotification = 0
                    }
                    if (repository.state.value.session?.phase == RecordingPhase.Recording) {
                        if (SystemClock.elapsedRealtime() - lastHealthCheck >= 1000) {
                            lastHealthCheck = SystemClock.elapsedRealtime()
                            val permissions = RecordingPermissionsInspector.inspect(this)
                            if (permissions.microphoneGranted.not()) {
                                failure = RecordingProblem.Permission; break@recording
                            }
                            val blocked = permissions.startProblem()
                            if (blocked != null) {
                                failure = blocked
                                break@recording
                            }
                        }
                        val count = try {
                            active.read(buffer)
                        } catch (error: Exception) {
                            Log.w(
                                TAG,
                                "recording input read failed: ${error.javaClass.simpleName}; automatic recovery may be attempted",
                            )
                            failure = RecordingProblem.Input
                            break@recording
                        }
                        if (count < 0) {
                            Log.w(TAG, "recording input returned end-of-stream; automatic recovery may be attempted")
                            failure = RecordingProblem.Input
                            break@recording
                        }
                        if (count > 0) {
                            try { repository.append(buffer, count) }
                            catch (error: Exception) { failure = RecordingStoragePolicy.problemFor(error); break@recording }
                            lastInput = SystemClock.elapsedRealtime()
                        } else if (SystemClock.elapsedRealtime() - lastInput > 5000) {
                            Log.w(TAG, "recording input produced no samples for 5 seconds; automatic recovery may be attempted")
                            failure = RecordingProblem.Input; break@recording
                        } else delay(10)
                    }
                    if (SystemClock.elapsedRealtime() - lastNotification >= 1000) {
                        notifyState(resumed = resumed)
                        resumed = false
                        lastNotification = SystemClock.elapsedRealtime()
                    }
                }
                try { input?.close() } catch (_: Exception) { if (failure == null && !finished) failure = RecordingProblem.Input }
                input = null
                if (wake.isHeld) wake.release()
                if (finished) break@capture
                if (resumeAfterInterruption(failure, resumeAttempted)) {
                    resumeAttempted = true
                    pendingContinue = true
                    automaticContinue = true
                    continue@capture
                }
                break@capture
            }
        } catch (_: CancellationException) { failure = RecordingProblem.ProcessEnded }
        catch (error: Exception) { failure = RecordingStoragePolicy.problemFor(error) }
        finally {
            try { input?.close() } catch (_: Exception) { if (failure == null) failure = RecordingProblem.Input }
            if (wake.isHeld) wake.release()
            repository.finish(interruptionReason(failure))
            val stoppedAt = userStoppedAtMillis
            val stopped = repository.state.value.session
            val stoppedNoteId = stopped?.noteId
            if (stoppedAt != null && stopped != null && stoppedNoteId != null && stopped.materializable) {
                try { materialSaves.accountStopped(stoppedNoteId, stopped.id, stoppedAt) }
                catch (_: Exception) {
                    // 本机笔记保存失败不能阻止录音服务收尾；NoteRepository 会记录该篇的保存问题。
                }
            }
            ServiceCompat.stopForeground(this, ServiceCompat.STOP_FOREGROUND_REMOVE)
            if (repository.state.value.problem != null) notifyState(interrupted = true)
            stopSelf()
        }
    }

    private fun resumeAfterInterruption(problem: RecordingProblem?, attempted: Boolean): Boolean {
        if (problem == null) return false
        val permissions = RecordingPermissionsInspector.inspect(this)
        val storageAvailable = RecordingStoragePolicy.canContinue(noBackupFilesDir.usableSpace)
        val shouldRetry = RecordingRecoveryPolicy.shouldRetry(
            problem = problem,
            automaticAttempts = if (attempted) 1 else 0,
            permissions = permissions,
            storageAvailable = storageAvailable,
        )
        if (shouldRetry) {
            Log.i(TAG, "recording automatic recovery attempt scheduled: cause=${problem.name}")
        } else {
            Log.w(
                TAG,
                "recording automatic recovery stopped: cause=${problem.name}, attempts=${if (attempted) 1 else 0}, " +
                    "microphone=${permissions.microphoneGranted}, notifications=${permissions.notificationsReady}, " +
                    "storageAvailable=$storageAvailable",
            )
        }
        return shouldRetry
    }

    private fun interruptionReason(problem: RecordingProblem?): RecordingProblem? {
        if (problem == null) return null
        if (problem != RecordingProblem.Input && problem != RecordingProblem.Silenced) return problem
        RecordingPermissionsInspector.inspect(this).startProblem()?.let { return it }
        return problem
    }

    private fun notifyState(interrupted: Boolean = false, resumed: Boolean = false) {
        try {
            getSystemService(NotificationManager::class.java).notify(RecordingNotifications.ID,
                RecordingNotifications.build(this, repository.state.value, interrupted, resumed))
        } catch (_: SecurityException) {
            // Notification permission can be revoked during capture; the probe shows its actual visibility.
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private data class Command(
        val action: String,
        val sessionId: String?,
        val inputToken: Any? = null,
        val endSignalCommitted: Boolean = true,
    )

    companion object {
        private const val INPUT_LOST = "input-silenced"
        private const val TAG = "PimRecording"
    }
}
