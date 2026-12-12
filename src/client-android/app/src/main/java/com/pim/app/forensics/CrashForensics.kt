package com.pim.app.forensics

import android.content.Context
import android.os.Build
import android.util.Log
import com.pim.app.mobile.diagnostics.DiagnosticRedactor
import dagger.hilt.android.qualifiers.ApplicationContext
import java.io.File
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import javax.inject.Inject
import javax.inject.Singleton
import org.json.JSONObject

/**
 * Captures a compact, redacted Java stack before delegating to Android's
 * existing uncaught-exception handler.
 */
@Singleton
class CrashForensics internal constructor(
    private val store: CrashTraceStore,
    private val logCaptureFailure: (String, Throwable) -> Unit
) {
    @Inject
    constructor(store: CrashTraceStore) : this(
        store = store,
        logCaptureFailure = { message, error -> Log.e(TAG, message, error) }
    )

    private val installLock = Any()
    private var installed = false

    fun install() {
        synchronized(installLock) {
            if (installed) return
            val previous = Thread.getDefaultUncaughtExceptionHandler()
            Thread.setDefaultUncaughtExceptionHandler(delegatingHandler(previous))
            installed = true
        }
    }

    internal fun delegatingHandler(
        delegate: Thread.UncaughtExceptionHandler?
    ): Thread.UncaughtExceptionHandler = Thread.UncaughtExceptionHandler { thread, throwable ->
        try {
            capture(thread, throwable)
        } finally {
            if (
                delegate != null &&
                delegate !== Thread.getDefaultUncaughtExceptionHandler()
            ) {
                delegate.uncaughtException(thread, throwable)
            } else {
                // There is no safe fallback that can keep the process alive.
                throw throwable
            }
        }
    }

    internal fun capture(
        thread: Thread,
        throwable: Throwable
    ) {
        try {
            store.record(thread, throwable)
        } catch (captureFailure: Throwable) {
            // Never hide the original crash or replace it with a capture error.
            try {
                logCaptureFailure("Failed to persist crash trace", captureFailure)
            } catch (_: Throwable) {
                // Logging is best effort while the process is already crashing.
            }
        }
    }

    companion object {
        private const val TAG = "PimCrashForensics"
    }
}

internal data class CrashTraceAppVersion(
    val versionName: String?,
    val versionCode: Long?
)

@Singleton
class CrashTraceStore internal constructor(
    private val redactor: DiagnosticRedactor,
    private val traceFile: File,
    private val nowMillis: () -> Long,
    private val appVersionProvider: () -> CrashTraceAppVersion?
) {
    internal constructor(
        redactor: DiagnosticRedactor,
        traceFile: File,
        nowMillis: () -> Long = System::currentTimeMillis
    ) : this(
        redactor = redactor,
        traceFile = traceFile,
        nowMillis = nowMillis,
        appVersionProvider = { null }
    )

    private val lock = Any()

    @Inject
    constructor(
        @ApplicationContext context: Context,
        redactor: DiagnosticRedactor
    ) : this(
        redactor = redactor,
        traceFile = File(context.filesDir, "forensics/crash-traces.jsonl"),
        nowMillis = System::currentTimeMillis,
        appVersionProvider = { readInstalledAppVersion(context) }
    )

    fun record(thread: Thread, throwable: Throwable): Boolean = synchronized(lock) {
        val file = traceFile
        val now = nowMillis()
        val stack = renderCauses(throwable)
        val appVersion = appVersionProvider()
        val record = JSONObject()
            .put("version", 2)
            .put("occurredAtUtc", now)
            .put("threadName", redactor.redactText(thread.name).take(MAX_THREAD_CHARS))
            .put("threadId", thread.id)
            .put(
                "exceptionType",
                redactor.redactText(throwable::class.java.name).take(MAX_TYPE_CHARS)
            )
            .put(
                "message",
                redactor.redactText(throwable.message.orEmpty()).take(MAX_MESSAGE_CHARS)
            )
            .put("stackTrace", stack.value)
            .put("stackTraceTruncated", stack.truncated)
        appVersion?.versionName?.takeIf { it.isNotBlank() }?.let { versionName ->
            record.put(
                "appVersionName",
                redactor.redactText(versionName).take(MAX_VERSION_NAME_CHARS)
            )
        }
        appVersion?.versionCode?.takeIf { it > 0L }?.let { versionCode ->
            record.put("appVersionCode", versionCode)
        }
        val line = record.toString()
        require(redactor.findCredentialLeaks(line).isEmpty()) {
            "Credential leak in crash trace"
        }

        file.parentFile?.mkdirs()
        val existing = readTailLines(MAX_RECORDS - 1, MAX_FILE_BYTES)
        val kept = ArrayDeque<String>()
        var keptBytes = 0
        for (candidate in (existing + line).takeLast(MAX_RECORDS).asReversed()) {
            val candidateBytes = candidate.toByteArray(Charsets.UTF_8).size + 1
            if (keptBytes + candidateBytes > MAX_FILE_BYTES && kept.isNotEmpty()) break
            kept.addFirst(candidate)
            keptBytes += candidateBytes
        }
        val finalBytes = kept.joinToString("\n", postfix = "\n").toByteArray(Charsets.UTF_8)
        val tmp = File(file.parentFile, "${file.name}.tmp")
        tmp.writeBytes(finalBytes)
        try {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING,
                StandardCopyOption.ATOMIC_MOVE
            )
        } catch (_: AtomicMoveNotSupportedException) {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        } catch (_: UnsupportedOperationException) {
            Files.move(
                tmp.toPath(),
                file.toPath(),
                StandardCopyOption.REPLACE_EXISTING
            )
        }
        true
    }

    fun readForExport(): String = synchronized(lock) {
        readTailLines(MAX_RECORDS, MAX_FILE_BYTES)
            .joinToString("\n", postfix = "\n")
    }

    fun count(): Int = synchronized(lock) {
        readTailLines(MAX_RECORDS, MAX_FILE_BYTES).size
    }

    fun clear(): Boolean = synchronized(lock) {
        val tmp = File(traceFile.parentFile, "${traceFile.name}.tmp")
        val traceRemoved = !traceFile.exists() || traceFile.delete()
        val tmpRemoved = !tmp.exists() || tmp.delete()
        traceRemoved && tmpRemoved
    }

    private fun readTailLines(maxRecords: Int, maxBytes: Int): List<String> {
        val file = traceFile
        if (!file.isFile || maxRecords <= 0 || maxBytes <= 0) return emptyList()
        return RandomAccessFile(file, "r").use { input ->
            val start = (input.length() - maxBytes.toLong()).coerceAtLeast(0L)
            input.seek(start)
            val bytes = ByteArray((input.length() - start).coerceAtMost(maxBytes.toLong()).toInt())
            input.readFully(bytes)
            val text = String(bytes, Charsets.UTF_8)
            val completeText = if (start > 0L) text.substringAfter('\n', "") else text
        completeText.lineSequence()
                .filter { it.isNotBlank() }
                .toList()
                .takeLast(maxRecords)
                .toList()
        }
    }

    private fun renderCauses(root: Throwable): RenderedStack {
        val builder = StringBuilder()
        var current: Throwable? = root
        var causeDepth = 0
        var truncated = false
        while (current != null && causeDepth < MAX_CAUSE_DEPTH) {
            if (causeDepth > 0) builder.append("\nCaused by: ")
            builder.append(current::class.java.name)
            current.message?.takeIf { it.isNotBlank() }?.let {
                builder.append(": ").append(it.take(MAX_MESSAGE_CHARS))
            }
            builder.append('\n')
            val frames = current.stackTrace
            val limit = minOf(frames.size, MAX_STACK_FRAMES)
            for (index in 0 until limit) {
                builder.append("\tat ").append(frames[index]).append('\n')
                if (builder.length >= MAX_STACK_CHARS) break
            }
            if (frames.size > limit) truncated = true
            if (builder.length >= MAX_STACK_CHARS) {
                truncated = true
                break
            }
            current = current.cause
            causeDepth++
        }
        if (current?.cause != null) truncated = true
        val redacted = redactor.redactText(builder.toString())
        return RenderedStack(
            value = redacted.take(MAX_STACK_CHARS),
            truncated = truncated || redacted.length > MAX_STACK_CHARS
        )
    }

    private data class RenderedStack(
        val value: String,
        val truncated: Boolean
    )

    companion object {
        private const val MAX_RECORDS = 12
        private const val MAX_FILE_BYTES = 192 * 1024
        private const val MAX_STACK_CHARS = 24_000
        private const val MAX_STACK_FRAMES = 80
        private const val MAX_CAUSE_DEPTH = 6
        private const val MAX_MESSAGE_CHARS = 500
        private const val MAX_TYPE_CHARS = 160
        private const val MAX_THREAD_CHARS = 160
        private const val MAX_VERSION_NAME_CHARS = 120
    }
}

private fun readInstalledAppVersion(context: Context): CrashTraceAppVersion? {
    val packageInfo = runCatching {
        context.packageManager.getPackageInfo(context.packageName, 0)
    }.getOrNull() ?: return null
    val versionCode = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
        packageInfo.longVersionCode
    } else {
        @Suppress("DEPRECATION")
        packageInfo.versionCode.toLong()
    }
    return CrashTraceAppVersion(
        versionName = packageInfo.versionName,
        versionCode = versionCode.takeIf { it > 0L }
    )
}
