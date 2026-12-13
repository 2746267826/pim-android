package com.pim.app.mobile.diagnostics

import android.content.Context
import android.os.Build
import android.os.StatFs
import androidx.room.withTransaction
import com.pim.app.data.AppDatabase
import com.pim.app.forensics.CrashTraceStore
import com.pim.app.location.PolicyTransitionWriteFailure
import com.pim.app.location.PolicyTransitionWriteFailureSource
import com.pim.app.location.service.ForegroundLocationRuntimeState
import com.pim.app.mobile.logs.StructuredLogFileRef
import com.pim.app.mobile.logs.StructuredLogRepository
import com.pim.app.mobile.sync.MobileSyncCoordinator
import com.pim.app.permissions.PermissionStatusRepository
import com.pim.app.schedule.ScheduleCacheFreshness
import com.pim.app.schedule.ScheduleCacheSnapshot
import com.pim.app.schedule.ScheduleRefreshErrorKind
import com.pim.app.schedule.ScheduleWindowRepository
import com.pim.app.settings.TrackingSettingsStore
import com.pim.app.status.ConnectionProbeStore
import com.pim.app.status.PermissionStatusSnapshot
import dagger.hilt.android.qualifiers.ApplicationContext
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.FileNotFoundException
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.StandardCopyOption
import java.nio.file.attribute.BasicFileAttributes
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import javax.inject.Inject
import javax.inject.Singleton
import kotlin.coroutines.cancellation.CancellationException

interface DiagnosticOperations {
    suspend fun export(includeRecentLocations: Boolean): DiagnosticExportResult
    suspend fun clearDiagnostics()
}

data class DiagnosticExportResult(
    val file: File,
    val coordinateCount: Int,
    val isPartial: Boolean = false,
    val summary: String = ""
)

internal data class DiagnosticAppVersion(
    val versionName: String,
    val versionCode: Long
)

class DiagnosticExportException(
    val code: String,
    override val message: String,
    override val cause: Throwable? = null
) : Exception(message, cause)

private data class LogFileExport(
    val name: String,
    val originalBytes: Long,
    val readBytes: Long,
    val includedBytes: Long,
    val exportedBytes: Long,
    val allocatedBytes: Long,
    val strategy: String,
    val omittedMiddleBytes: Long,
    val oversizedLineCount: Int,
    val reasons: Set<String>
) {
    val suppressedBytes: Long get() = (originalBytes - includedBytes).coerceAtLeast(0L)
}

private data class OmittedLogFile(
    val name: String,
    val originalBytes: Long,
    val reason: String
)

private data class LogFileWriteResult(
    val readBytes: Long,
    val file: LogFileExport
)

private data class LogSegmentWriteResult(
    val readBytes: Long,
    val representedBytes: Long,
    val exportedBytes: Long,
    val oversizedLineCount: Int,
    val addedReasons: Set<String>
)

private data class LogExportSummary(
    val files: MutableList<LogFileExport> = mutableListOf(),
    val omittedFiles: MutableList<OmittedLogFile> = mutableListOf()
) {
    fun add(file: LogFileExport) {
        files += file
    }

    fun omitFile(ref: StructuredLogFileRef, reason: String) {
        omittedFiles += OmittedLogFile("logs/${ref.fileName}", ref.lengthBytes, reason)
    }

    fun toSummary(maxLineBytes: Int, maxFileBytes: Long, maxTotalBytes: Long) = LogExportView(
        limits = LogExportLimits(maxLineBytes, maxFileBytes, maxTotalBytes),
        files = files.toList(),
        omittedFiles = omittedFiles.toList()
    )
}

private data class SpooledCoreEntry(
    val entryName: String,
    val file: File,
    val rowCount: Int,
    val bytes: Long
)

private data class LogExportLimits(
    val maxLineBytes: Int,
    val maxFileBytes: Long,
    val maxTotalBytes: Long
)

private data class LogExportView(
    val limits: LogExportLimits,
    val files: List<LogFileExport>,
    val omittedFiles: List<OmittedLogFile>
) {
    val includedBytes: Long = files.sumOf { it.includedBytes }
    val suppressedBytes: Long = files.sumOf { it.suppressedBytes } +
        omittedFiles.sumOf { it.originalBytes }
    val oversizedLineCount: Int = files.sumOf { it.oversizedLineCount }
    val reasons: Set<String> = buildSet {
        files.forEach { addAll(it.reasons) }
        omittedFiles.forEach { add(it.reason) }
    }
    val isPartial: Boolean get() = suppressedBytes > 0L || omittedFiles.isNotEmpty()
    val userSummary: String
        get() = if (isPartial) {
            "日志导出不完整：省略 $suppressedBytes 字节、${omittedFiles.size} 个文件、" +
                "$oversizedLineCount 条超长行；详见 manifest.json"
        } else {
            "日志完整导出"
        }
}

@Singleton
class DiagnosticExportRepository internal constructor(
    @ApplicationContext private val context: Context,
    private val db: AppDatabase,
    private val structuredLogRepository: StructuredLogRepository,
    private val trackingSettingsStore: TrackingSettingsStore,
    private val redactor: DiagnosticRedactor,
    private val connectionProbeStore: ConnectionProbeStore,
    private val permissionSnapshot: () -> PermissionStatusSnapshot,
    private val serviceRunning: () -> Boolean,
    private val dispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clearProbe: () -> Boolean = { connectionProbeStore.clear() },
    private val nowMillis: () -> Long = System::currentTimeMillis,
    private val maxLogLineBytes: Int = DEFAULT_MAX_LOG_LINE_BYTES,
    private val maxLogFileBytes: Long = DEFAULT_MAX_LOG_FILE_BYTES,
    private val maxLogTotalBytes: Long = DEFAULT_MAX_LOG_TOTAL_BYTES,
    private val corePageSize: Int = DEFAULT_CORE_PAGE_SIZE,
    private val onCorePageSpooled: (entryName: String, pageRows: Int, totalRows: Int) -> Unit =
        { _, _, _ -> },
    private val availableBytes: () -> Long = {
        File(context.filesDir, "diagnostics/exports").mkdirs()
        StatFs(File(context.filesDir, "diagnostics/exports").path).availableBytes
    },
    private val publish: (tmp: File, final: File) -> Unit = { tmp, final ->
        try {
            Files.move(tmp.toPath(), final.toPath(), StandardCopyOption.ATOMIC_MOVE)
        } catch (e: AtomicMoveNotSupportedException) {
            Files.move(tmp.toPath(), final.toPath())
        } catch (e: UnsupportedOperationException) {
            Files.move(tmp.toPath(), final.toPath())
        }
    },
    private val deleteExportFile: (File) -> Boolean = { it.delete() },
    private val deleteSpoolDirectory: (File) -> Boolean = { it.deleteRecursively() },
    private val openCoreSpoolOutput: (File) -> OutputStream = File::outputStream,
    private val mutex: Mutex = Mutex(),
    private val scheduleSnapshot: () -> ScheduleCacheSnapshot = {
        ScheduleCacheSnapshot(
            serverIdentity = "",
            windows = emptyList(),
            freshness = ScheduleCacheFreshness.Missing,
            lastAttemptAtMillis = null,
            lastSuccessAtMillis = null,
            lastError = null,
            errorKind = null
        )
    },
    private val runtimeSnapshot: () -> ForegroundLocationRuntimeState = {
        ForegroundLocationRuntimeState()
    },
    /**
     * WO-ANDROID-POLICY-TRANSITION-20260928 REQ-3：策略切换写入失败状态
     * （连续失败次数 + 最近失败时间），随诊断导出一起给出（AC-3.1 ③）。
     */
    private val policyTransitionWriteFailure: () -> PolicyTransitionWriteFailure = {
        PolicyTransitionWriteFailure.None
    },
    private val usageTerminalLifecycleRepository: UsageTerminalLifecycleRepository? = null,
    private val crashTraceStore: CrashTraceStore? = null,
    private val appVersionSnapshot: () -> DiagnosticAppVersion = {
        val packageInfo = runCatching {
            context.packageManager.getPackageInfo(context.packageName, 0)
        }.getOrNull()
        val versionCode = if (packageInfo != null) {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                packageInfo.longVersionCode
            } else {
                @Suppress("DEPRECATION")
                packageInfo.versionCode.toLong()
            }
        } else {
            0L
        }
        DiagnosticAppVersion(
            versionName = packageInfo?.versionName ?: "unknown",
            versionCode = versionCode
        )
    },
    private val afterLogSnapshot: () -> Unit = {}
) : DiagnosticOperations {
    @Inject constructor(
        @ApplicationContext context: Context,
        db: AppDatabase,
        structuredLogRepository: StructuredLogRepository,
        trackingSettingsStore: TrackingSettingsStore,
        redactor: DiagnosticRedactor,
        connectionProbeStore: ConnectionProbeStore,
        permissionStatusRepository: PermissionStatusRepository,
        scheduleWindowRepository: ScheduleWindowRepository,
        policyTransitionWriteFailureSource: PolicyTransitionWriteFailureSource,
        usageTerminalLifecycleRepository: UsageTerminalLifecycleRepository,
        crashTraceStore: CrashTraceStore
    ) : this(
        context = context,
        db = db,
        structuredLogRepository = structuredLogRepository,
        trackingSettingsStore = trackingSettingsStore,
        redactor = redactor,
        connectionProbeStore = connectionProbeStore,
        permissionSnapshot = { permissionStatusRepository.snapshot() },
        serviceRunning = { com.pim.app.location.service.ForegroundLocationService.isRunning() },
        scheduleSnapshot = { scheduleWindowRepository.snapshot.value },
        runtimeSnapshot = { com.pim.app.location.service.ForegroundLocationService.runtimeState.value },
        policyTransitionWriteFailure = { policyTransitionWriteFailureSource.state.value },
        usageTerminalLifecycleRepository = usageTerminalLifecycleRepository,
        crashTraceStore = crashTraceStore
    )

    init {
        require(corePageSize > 0) { "corePageSize must be positive" }
    }

    override suspend fun export(includeRecentLocations: Boolean): DiagnosticExportResult = withContext(dispatcher) {
        mutex.withLock {
            val dao = db.mobileDataDao()
            val exportNow = nowMillis()
            val exportDir = File(context.filesDir, "diagnostics/exports")
            exportDir.mkdirs()
            val tmpFile = File(exportDir, "pim-diagnostics-$exportNow.zip.tmp")
            val finalFile = File(exportDir, "pim-diagnostics-$exportNow.zip")
            val spoolDir = File(exportDir, "${tmpFile.name}.spool")

            try {
                val fixedCoreEntries = linkedMapOf<String, String>()
                fixedCoreEntries["status.json"] = buildStatus(exportNow, dao).toString()
                fixedCoreEntries["settings.json"] = buildSettings().toString()
                fixedCoreEntries["database-counts.json"] = buildDatabaseCounts(dao).toString()
                fixedCoreEntries["sync-history.json"] = buildSyncHistory(dao).toString()
                fixedCoreEntries["usage-terminal-lifecycle.json"] =
                    buildUsageTerminalLifecycle(dao).toString()
                val crashTraceContent = try {
                    crashTraceStore?.readForExport().orEmpty()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    structuredLogRepository.warn(
                        "diagnostics-export",
                        "读取崩溃堆栈文件失败，诊断包继续导出：${e.message ?: e::class.java.simpleName}"
                    )
                    ""
                }
                fixedCoreEntries["crash-traces.jsonl"] = crashTraceContent

                val logRefs = structuredLogRepository.snapshotFileRefs()
                val logFileIdentities = logRefs.associate { ref ->
                    ref.fileName to fileIdentity(File(context.filesDir, "logs/${ref.fileName}"))
                }
                afterLogSnapshot()
                val selectedLogBytes = selectedLogInputBytes(logRefs)
                val fixedCoreBytes = fixedCoreEntries.entries.sumOf { (name, content) ->
                    name.toByteArray(Charsets.UTF_8).size.toLong() +
                        content.toByteArray(Charsets.UTF_8).size.toLong()
                }
                ensureStorage(requiredBytes = fixedCoreBytes + selectedLogBytes)

                val spooledCoreEntries = spoolCoreEntries(
                    dao = dao,
                    exportNow = exportNow,
                    includeRecentLocations = includeRecentLocations,
                    spoolDir = spoolDir
                )
                val coreSpoolBytes = spooledCoreEntries.sumOf { it.bytes }
                ensureStorage(
                    requiredBytes = fixedCoreBytes + coreSpoolBytes + selectedLogBytes
                )

                val logSummary = LogExportSummary()
                val writtenNames = linkedSetOf<String>()
                var coordinateCount = 0
                BufferedOutputStream(tmpFile.outputStream()).use { bos ->
                    ZipOutputStream(bos).use { zos ->
                        for ((name, content) in fixedCoreEntries) {
                            writeRedactedEntry(zos, name, content)
                            writtenNames.add(name)
                        }

                        for (entry in spooledCoreEntries) {
                            currentCoroutineContext().ensureActive()
                            writeSpooledEntry(zos, entry)
                            writtenNames.add(entry.entryName)
                            when (entry.entryName) {
                                "locations.jsonl" -> coordinateCount = entry.rowCount
                            }
                        }
                        val droppedLocationCount = spooledCoreEntries
                            .first { it.entryName == "dropped-locations.jsonl" }
                            .rowCount
                        val forensicEventCount = spooledCoreEntries
                            .first { it.entryName == "forensics.jsonl" }
                            .rowCount

                        var totalReadBytes = 0L
                        val logBudgets = allocateLogBudgets(logRefs)
                        for ((index, ref) in logRefs.withIndex()) {
                            val entryName = "logs/${ref.fileName}"
                            require(isValidLogName(entryName)) { "Invalid log entry name: $entryName" }
                            require(!redactor.isUnsafeEntryName(entryName)) { "Unsafe entry name: $entryName" }

                            if (ref.lengthBytes <= 0L) continue
                            val readBudget = logBudgets[index]
                            if (readBudget <= 0L) {
                                logSummary.omitFile(ref, "total-limit")
                                continue
                            }

                            val logFile = File(context.filesDir, "logs/${ref.fileName}")
                            val result = try {
                                writeLogEntry(
                                    zos = zos,
                                    file = logFile,
                                    entryName = entryName,
                                    originalBytes = ref.lengthBytes,
                                    readBudget = readBudget,
                                    snapshotFileIdentity = logFileIdentities[ref.fileName]
                                )
                            } catch (e: CancellationException) {
                                throw e
                            } catch (_: FileNotFoundException) {
                                logSummary.omitFile(
                                    ref,
                                    if (logFile.exists()) "unreadable-file" else "missing-file"
                                )
                                continue
                            }
                            totalReadBytes += result.readBytes
                            logSummary.add(result.file)
                            writtenNames.add(entryName)
                        }

                        val summary = logSummary.toSummary(
                            maxLineBytes = maxLogLineBytes,
                            maxFileBytes = maxLogFileBytes,
                            maxTotalBytes = maxLogTotalBytes
                        )
                        val manifest = buildManifest(
                            includeRecentLocations = includeRecentLocations,
                            exportNow = exportNow,
                            coordinateCount = coordinateCount,
                            droppedLocationCount = droppedLocationCount,
                            forensicEventCount = forensicEventCount,
                            crashTraceContent = crashTraceContent,
                            entries = writtenNames + "manifest.json",
                            logExport = summary
                        ).toString()
                        writeRedactedEntry(zos, "manifest.json", manifest)
                        writtenNames.add("manifest.json")
                    }
                }

                val expectedNames = writtenNames.toSet()
                ZipFile(tmpFile).use { zip ->
                    val actualNames = mutableSetOf<String>()
                    for (entry in zip.entries().asSequence()) {
                        val name = entry.name
                        require(actualNames.add(name)) { "Duplicate entry: $name" }
                        require(!redactor.isUnsafeEntryName(name)) { "Unsafe entry name after write: $name" }
                        require(name in expectedNames) { "Unexpected entry after write: $name" }
                    }
                    require(actualNames == expectedNames) {
                        "ZIP entry mismatch: expected $expectedNames, got $actualNames"
                    }
                }

                currentCoroutineContext().ensureActive()
                if (spoolDir.exists() && !spoolDir.deleteRecursively()) {
                    throw DiagnosticExportException(
                        "EXPORT_FAILED",
                        "Failed to remove diagnostic core spool"
                    )
                }
                publish(tmpFile, finalFile)
                val summary = logSummary.toSummary(
                    maxLineBytes = maxLogLineBytes,
                    maxFileBytes = maxLogFileBytes,
                    maxTotalBytes = maxLogTotalBytes
                )
                DiagnosticExportResult(
                    file = finalFile,
                    coordinateCount = coordinateCount,
                    isPartial = summary.isPartial,
                    summary = summary.userSummary
                )
            } catch (e: CancellationException) {
                tmpFile.delete()
                throw e
            } catch (e: DiagnosticExportException) {
                tmpFile.delete()
                throw e
            } catch (e: IOException) {
                tmpFile.delete()
                if (isStorageFailure(e)) {
                    throw DiagnosticExportException(
                        "INSUFFICIENT_STORAGE",
                        "Not enough storage space for export",
                        e
                    )
                }
                throw DiagnosticExportException(
                    "EXPORT_FAILED",
                    "Diagnostic export failed",
                    e
                )
            } catch (e: Exception) {
                tmpFile.delete()
                throw DiagnosticExportException(
                    "EXPORT_FAILED",
                    "Diagnostic export failed",
                    e
                )
            } finally {
                if (spoolDir.exists()) {
                    spoolDir.deleteRecursively()
                }
            }
        }
    }
    override suspend fun clearDiagnostics() = withContext(dispatcher) {
        mutex.withLock {
            var probeFailed = false
            try {
                if (!clearProbe()) {
                    probeFailed = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                probeFailed = true
            }

            var logClearFailed = false
            try {
                logClearFailed = !structuredLogRepository.clear()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logClearFailed = true
            }

            var roomClearFailed = false
            try {
                val dao = db.mobileDataDao()
                db.withTransaction {
                    dao.deleteAllMobileLogs()
                    dao.deleteAllMobileLocationDroppedDiagnostics()
                    dao.deleteAllMobileLocationPolicyTransitions()
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                roomClearFailed = true
            }

            val exportDir = File(context.filesDir, "diagnostics/exports")
            var anyDeleteFailed = false
            if (exportDir.isDirectory) {
                exportDir.listFiles()?.forEach { file ->
                    if (file.isFile && EXPORT_FILE_PATTERN.matches(file.name)) {
                        try {
                            if (!deleteExportFile(file)) {
                                anyDeleteFailed = true
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            anyDeleteFailed = true
                        }
                    } else if (file.isDirectory && CORE_SPOOL_PATTERN.matches(file.name)) {
                        try {
                            if (!deleteSpoolDirectory(file)) {
                                anyDeleteFailed = true
                            }
                        } catch (e: CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            anyDeleteFailed = true
                        }
                    }
                }
            }
            var crashTraceClearFailed = false
            try {
                if (crashTraceStore?.clear() == false) {
                    crashTraceClearFailed = true
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                crashTraceClearFailed = true
            }
            if (
                probeFailed ||
                logClearFailed ||
                roomClearFailed ||
                anyDeleteFailed ||
                crashTraceClearFailed
            ) {
                throw DiagnosticExportException(
                    "CLEAR_FAILED",
                    "Failed to clear diagnostics"
                )
            }
        }
    }

    private fun selectedLogInputBytes(refs: List<StructuredLogFileRef>): Long {
        return allocateLogBudgets(refs).sum()
    }

    /**
     * Water-fills the total budget across all current log files. Large/newest
     * files cannot consume another day's entire allowance; any leftover from a
     * small file is redistributed to the remaining files.
     */
    private fun allocateLogBudgets(refs: List<StructuredLogFileRef>): LongArray {
        val budgets = LongArray(refs.size)
        var remaining = maxLogTotalBytes.coerceAtLeast(0L)
        var active = refs.indices.filter { index ->
            minOf(refs[index].lengthBytes, maxLogFileBytes) > 0L
        }
        while (remaining > 0L && active.isNotEmpty()) {
            val share = (remaining / active.size).coerceAtLeast(1L)
            var progressed = false
            for (index in active) {
                if (remaining <= 0L) break
                val cap = minOf(refs[index].lengthBytes, maxLogFileBytes)
                val need = cap - budgets[index]
                if (need <= 0L) continue
                val grant = minOf(need, share, remaining)
                if (grant > 0L) {
                    budgets[index] += grant
                    remaining -= grant
                    progressed = true
                }
            }
            active = active.filter { index ->
                budgets[index] < minOf(refs[index].lengthBytes, maxLogFileBytes)
            }
            if (!progressed) break
        }
        return budgets
    }

    private fun writeRedactedEntry(zos: ZipOutputStream, name: String, content: String) {
        require(!redactor.isUnsafeEntryName(name)) { "Unsafe entry name: $name" }
        val redacted = content.lines()
            .filter { it.isNotBlank() }
            .joinToString("\n") { line -> redactor.redactJsonLine(line) }
        require(redactor.findCredentialLeaks(redacted).isEmpty()) { "Credential leak in $name" }
        zos.putNextEntry(ZipEntry(name))
        zos.write(redacted.toByteArray(Charsets.UTF_8))
        zos.closeEntry()
    }

    private suspend fun writeLogEntry(
        zos: ZipOutputStream,
        file: File,
        entryName: String,
        originalBytes: Long,
        readBudget: Long,
        snapshotFileIdentity: String?
    ): LogFileWriteResult {
        val reasons = linkedSetOf<String>()
        val sampled = originalBytes > readBudget
        if (sampled) {
            reasons.add("sampled")
            reasons.add(
                if (readBudget >= maxLogFileBytes && originalBytes > maxLogFileBytes) {
                    "file-limit"
                } else {
                    "total-limit"
                }
            )
        }

        var actualReadBytes = 0L
        var representedBytes = 0L
        var exportedBytes = 0L
        var oversizedLineCount = 0
        var omittedMiddleBytes = 0L
        val strategy: String

        zos.putNextEntry(ZipEntry(entryName))
        try {
            if (!sampled) {
                strategy = "full"
                val result = writeLogSegment(
                    zos = zos,
                    entryName = entryName,
                    input = file.inputStream(),
                    readLimit = originalBytes,
                    trailingOmissionReason = "snapshot-boundary"
                )
                actualReadBytes += result.readBytes
                representedBytes += result.representedBytes
                exportedBytes += result.exportedBytes
                oversizedLineCount += result.oversizedLineCount
                reasons += result.addedReasons
            } else {
                strategy = "head-tail"
                // Reserve every byte up front: head sample, line-alignment scan,
                // and tail sample together can never exceed the file allocation.
                val headBudget = (readBudget / 3L).coerceAtLeast(
                    if (readBudget > 0L) 1L else 0L
                )
                val remainingAfterHead = readBudget - headBudget
                val tailScanBudget = if (remainingAfterHead > 0L) {
                    maxOf(remainingAfterHead / 2L, 1L)
                } else {
                    0L
                }
                val tailReadBudget = remainingAfterHead - tailScanBudget
                val head = writeLogSegment(
                    zos = zos,
                    entryName = entryName,
                    input = file.inputStream(),
                    readLimit = headBudget,
                    trailingOmissionReason = "sample-boundary"
                )
                actualReadBytes += head.readBytes
                representedBytes += head.representedBytes
                exportedBytes += head.exportedBytes
                oversizedLineCount += head.oversizedLineCount
                reasons += head.addedReasons

                if (tailScanBudget > 0L || tailReadBudget > 0L) {
                    val rawTailStart = (
                        originalBytes - tailScanBudget - tailReadBudget
                    ).coerceAtLeast(head.readBytes)
                    val alignment = alignToNextLine(
                        file = file,
                        start = rawTailStart,
                        maxScanBytes = tailScanBudget.coerceAtMost(
                            (originalBytes - rawTailStart).coerceAtLeast(0L)
                        )
                    )
                    actualReadBytes += alignment.bytesScanned
                    val alignedStart = if (alignment.foundLineBoundary) {
                        alignment.alignedStart
                    } else {
                        originalBytes
                    }
                    val gapBytes = (alignedStart - head.readBytes).coerceAtLeast(0L)
                    if (gapBytes > 0L) {
                        omittedMiddleBytes += gapBytes
                        val marker = omissionBytes("sample-gap", gapBytes)
                        zos.write(marker)
                        exportedBytes += marker.size
                    }
                    if (alignedStart < originalBytes && tailReadBudget > 0L) {
                        val tailReadLimit = minOf(
                            originalBytes - alignedStart,
                            tailReadBudget
                        )
                        val tailInput = java.io.FileInputStream(file).apply {
                            channel.position(alignedStart)
                        }
                        val tail = writeLogSegment(
                            zos = zos,
                            entryName = entryName,
                            input = tailInput,
                            readLimit = tailReadLimit,
                            trailingOmissionReason = "snapshot-boundary"
                        )
                        actualReadBytes += tail.readBytes
                        representedBytes += tail.representedBytes
                        exportedBytes += tail.exportedBytes
                        oversizedLineCount += tail.oversizedLineCount
                        reasons += tail.addedReasons
                    } else if (gapBytes == 0L) {
                        val marker = omissionBytes("sample-gap", originalBytes - head.readBytes)
                        zos.write(marker)
                        exportedBytes += marker.size
                        omittedMiddleBytes += originalBytes - head.readBytes
                    }
                } else {
                    val remaining = (originalBytes - head.readBytes).coerceAtLeast(0L)
                    if (remaining > 0L) {
                        val marker = omissionBytes("sample-gap", remaining)
                        zos.write(marker)
                        exportedBytes += marker.size
                        omittedMiddleBytes += remaining
                    }
                }
            }
            check(actualReadBytes <= readBudget) {
                "Log read budget exceeded for $entryName: $actualReadBytes > $readBudget"
            }
            zos.closeEntry()
        } catch (ex: Exception) {
            runCatching { zos.closeEntry() }
            throw ex
        }

        val currentLength = runCatching { file.length() }.getOrDefault(-1L)
        if (
            currentLength != originalBytes ||
            snapshotFileIdentity != fileIdentity(file)
        ) {
            reasons.add("file-changed")
        }
        if (representedBytes + omittedMiddleBytes > originalBytes) {
            reasons.add("accounting-anomaly")
        }
        val summary = LogFileExport(
            name = entryName,
            originalBytes = originalBytes,
            readBytes = actualReadBytes,
            includedBytes = representedBytes,
            exportedBytes = exportedBytes,
            allocatedBytes = readBudget,
            strategy = strategy,
            omittedMiddleBytes = omittedMiddleBytes,
            oversizedLineCount = oversizedLineCount,
            reasons = reasons
        )
        if (summary.suppressedBytes > 0L && summary.reasons.isEmpty()) {
            reasons.add("incomplete-line")
        }
        return LogFileWriteResult(
            readBytes = actualReadBytes,
            file = summary.copy(reasons = reasons.toSet())
        )
    }

    private suspend fun writeLogSegment(
        zos: ZipOutputStream,
        entryName: String,
        input: InputStream,
        readLimit: Long,
        trailingOmissionReason: String
    ): LogSegmentWriteResult {
        var representedBytes = 0L
        var exportedBytes = 0L
        var oversizedLineCount = 0
        var lineBytes = 0L
        var oversizedLine = false
        val reasons = linkedSetOf<String>()
        val lineBuffer = ByteArrayOutputStream(minOf(maxLogLineBytes, 8192))
        // Bound the raw source before buffering so BufferedInputStream cannot
        // prefetch bytes beyond the caller's snapshot/read allocation.
        val boundedInput = boundedBufferedInput(input, readLimit)

        fun writeText(text: String) {
            val encoded = text.toByteArray(Charsets.UTF_8)
            zos.write(encoded)
            exportedBytes += encoded.size.toLong()
        }

        fun resetLine() {
            lineBytes = 0L
            oversizedLine = false
            lineBuffer.reset()
        }

        boundedInput.use { stream ->
            val chunk = ByteArray(8192)
            while (true) {
                currentCoroutineContext().ensureActive()
                val read = stream.read(chunk)
                if (read < 0) break
                for (index in 0 until read) {
                    val value = chunk[index]
                    if (value == '\n'.code.toByte()) {
                        if (oversizedLine) {
                            oversizedLineCount++
                            reasons.add("line-limit")
                            writeText(omissionLine("line-limit", lineBytes + 1L) + "\n")
                        } else {
                            representedBytes += lineBytes + 1L
                            if (lineBytes > 0L) {
                                val raw = lineBuffer.toByteArray()
                                val end = if (raw.lastOrNull() == '\r'.code.toByte()) {
                                    raw.size - 1
                                } else {
                                    raw.size
                                }
                                val line = String(raw, 0, end, Charsets.UTF_8)
                                if (line.isNotBlank()) {
                                    val redacted = redactor.redactJsonLine(line)
                                    require(redactor.findCredentialLeaks(redacted).isEmpty()) {
                                        "Credential leak in $entryName"
                                    }
                                    writeText(redacted + "\n")
                                }
                            }
                        }
                        resetLine()
                    } else {
                        lineBytes++
                        if (!oversizedLine && lineBytes > maxLogLineBytes) {
                            oversizedLine = true
                            lineBuffer.reset()
                        } else if (!oversizedLine) {
                            lineBuffer.write(value.toInt())
                        }
                    }
                }
            }
        }

        if (lineBytes > 0L || oversizedLine) {
            reasons.add(trailingOmissionReason)
            if (oversizedLine) {
                oversizedLineCount++
                reasons.add("line-limit")
            }
            writeText(omissionLine(trailingOmissionReason, lineBytes) + "\n")
        }
        return LogSegmentWriteResult(
            readBytes = boundedInput.bytesRead,
            representedBytes = representedBytes,
            exportedBytes = exportedBytes,
            oversizedLineCount = oversizedLineCount,
            addedReasons = reasons
        )
    }

    private data class LineAlignment(
        val alignedStart: Long,
        val bytesScanned: Long,
        val foundLineBoundary: Boolean
    )

    private fun alignToNextLine(
        file: File,
        start: Long,
        maxScanBytes: Long
    ): LineAlignment {
        if (start <= 0L) return LineAlignment(0L, 0L, foundLineBoundary = true)
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(start)
            var scanned = 0L
            while (scanned < maxScanBytes) {
                val value = raf.read()
                if (value < 0) break
                scanned++
                if (value == '\n'.code) {
                    return LineAlignment(raf.filePointer, scanned, foundLineBoundary = true)
                }
            }
            return LineAlignment(
                alignedStart = minOf(raf.length(), start + scanned),
                bytesScanned = scanned,
                foundLineBoundary = false
            )
        }
    }

    private fun fileIdentity(file: File): String? = runCatching {
        val attributes = Files.readAttributes(
            file.toPath(),
            BasicFileAttributes::class.java,
            LinkOption.NOFOLLOW_LINKS
        )
        "${attributes.fileKey()}|${attributes.creationTime()}|${attributes.lastModifiedTime()}"
    }.getOrNull()

    private fun omissionBytes(reason: String, originalBytes: Long): ByteArray =
        (omissionLine(reason, originalBytes) + "\n").toByteArray(Charsets.UTF_8)

    private fun omissionLine(reason: String, originalBytes: Long): String =
        JSONObject()
            .put(
                "exportOmission",
                JSONObject()
                    .put("reason", reason)
                    .put("originalBytes", originalBytes)
            )
            .toString()

    private fun buildManifest(
        includeRecentLocations: Boolean,
        exportNow: Long,
        coordinateCount: Int,
        droppedLocationCount: Int,
        forensicEventCount: Int,
        crashTraceContent: String,
        entries: Set<String>,
        logExport: LogExportView
    ): JSONObject {
        val appVersion = appVersionSnapshot()
        val crashTraces = buildCrashTraceManifest(crashTraceContent, appVersion)

        val result = JSONObject()
            .put("formatVersion", 1)
            .put("createdAtUtc", exportNow)
            .put("appVersionName", appVersion.versionName)
            .put("appVersionCode", appVersion.versionCode)
            .put("includeRecentLocations", includeRecentLocations)
            .put("coordinateCount", coordinateCount)
            .put("entries", JSONArray(entries.sorted()))
            .put(
                "coreExport",
                JSONObject()
                    .put("droppedLocationCount", droppedLocationCount)
                    .put("forensicEventCount", forensicEventCount)
                    .put("crashTraceCount", crashTraces.getInt("count"))
                    .put("recentLocationCount", coordinateCount)
                    .put("pageSize", corePageSize)
            )
            .put("crashTraces", crashTraces)
            .put("logExport", logExport.toJson())

        if (includeRecentLocations) {
            result.put("coordinateRangeStartUtc", exportNow - 24L * 3600_000L)
            result.put("coordinateRangeEndUtc", exportNow)
        } else {
            result.put("coordinateRangeStartUtc", JSONObject.NULL)
            result.put("coordinateRangeEndUtc", JSONObject.NULL)
        }
        return result
    }

    /**
     * Q05: legacy v1 crash records predate app-version capture and are marked
     * version-behind. v2 records without a version, or without a version field
     * that can be compared with the exporting app, are unknown. The record-format
     * `version` field is never promoted to an app version and no old version
     * number is invented.
     */
    private fun buildCrashTraceManifest(
        content: String,
        currentVersion: DiagnosticAppVersion
    ): JSONObject {
        val lines = content.lineSequence().filter { it.isNotBlank() }.toList()
        val records = JSONArray()
        var behindCount = 0
        var currentCount = 0
        var unverifiedCount = 0
        for (line in lines) {
            val parsed = runCatching { JSONObject(line) }.getOrNull()
            if (parsed == null) {
                unverifiedCount++
                records.put(
                    JSONObject()
                        .put("recordFormatVersion", JSONObject.NULL)
                        .put("occurredAtUtc", JSONObject.NULL)
                        .put("appVersionName", JSONObject.NULL)
                        .put("appVersionCode", JSONObject.NULL)
                        .put("versionStatus", "unknown")
                        .put("versionReason", "record-unreadable")
                )
                continue
            }

            val recordFormatVersion = (parsed.opt("version") as? Number)?.toInt()
            val recordedName = parsed.optString("appVersionName", "")
                .takeIf { it.isNotBlank() }
            val recordedCode = parsed.optLong("appVersionCode", 0L).takeIf { it > 0L }
            val hasRecordedVersion = recordedName != null || recordedCode != null
            val exportingName = currentVersion.versionName
                .takeIf { it.isNotBlank() && it != "unknown" }
            val exportingCode = currentVersion.versionCode.takeIf { it > 0L }
            val nameComparable = recordedName != null && exportingName != null
            val codeComparable = recordedCode != null && exportingCode != null
            val hasCommonVersionField = nameComparable || codeComparable
            val currentVersionComparable = exportingName != null || exportingCode != null
            val matchesCurrent = hasCommonVersionField &&
                (!nameComparable || recordedName == exportingName) &&
                (!codeComparable || recordedCode == exportingCode)

            val record = JSONObject()
                .put("recordFormatVersion", recordFormatVersion ?: JSONObject.NULL)
                .put(
                    "occurredAtUtc",
                    parsed.opt("occurredAtUtc").takeIf { it is Number } ?: JSONObject.NULL
                )
                .put("appVersionName", recordedName ?: JSONObject.NULL)
                .put("appVersionCode", recordedCode ?: JSONObject.NULL)
            when {
                recordFormatVersion == null -> {
                    unverifiedCount++
                    record.put("versionStatus", "unknown")
                        .put("versionReason", "record-format-unknown")
                }

                !hasRecordedVersion -> {
                    if (recordFormatVersion >= 2) {
                        unverifiedCount++
                        record.put("versionStatus", "unknown")
                            .put("versionReason", "app-version-unavailable")
                    } else {
                        behindCount++
                        record.put("versionStatus", "behind")
                            .put("versionReason", "app-version-not-recorded")
                    }
                }

                !currentVersionComparable -> {
                    unverifiedCount++
                    record.put("versionStatus", "unknown")
                        .put("versionReason", "exporting-version-unavailable")
                }

                !hasCommonVersionField -> {
                    unverifiedCount++
                    record.put("versionStatus", "unknown")
                        .put("versionReason", "no-common-version-field")
                }

                matchesCurrent -> {
                    currentCount++
                    record.put("versionStatus", "current")
                        .put("versionReason", "matches-exporting-app")
                }

                else -> {
                    behindCount++
                    record.put("versionStatus", "behind")
                        .put("versionReason", "recorded-version-differs-from-exporting-app")
                }
            }
            records.put(record)
        }
        val status = when {
            lines.isEmpty() -> "none"
            behindCount == lines.size -> "behind"
            currentCount == lines.size -> "current"
            unverifiedCount == lines.size -> "unknown"
            else -> "mixed"
        }
        return JSONObject()
            .put("count", lines.size)
            .put("versionBehind", behindCount > 0)
            .put("versionBehindCount", behindCount)
            .put("versionCurrentCount", currentCount)
            .put("versionUnverifiedCount", unverifiedCount)
            .put("versionStatus", status)
            .put("records", records)
            .put(
                "note",
                "旧 v1 记录未保存应用发布版本时标记为 behind；" +
                    "v2 记录缺少版本或无法与导出端核对时标记为 unknown；" +
                    "记录格式 version 不作为应用版本，不推断或伪造旧版号。"
            )
    }

    private fun LogExportView.toJson(): JSONObject = JSONObject()
        .put("completeness", if (isPartial) "partial" else "complete")
        .put(
            "limits",
            JSONObject()
                .put("maxLineBytes", limits.maxLineBytes)
                .put("maxFileBytes", limits.maxFileBytes)
                .put("maxTotalBytes", limits.maxTotalBytes)
        )
        .put("includedBytes", includedBytes)
        .put("suppressedBytes", suppressedBytes)
        .put("omittedFileCount", omittedFiles.size)
        .put("oversizedLineCount", oversizedLineCount)
        .put("suppressionReasons", JSONArray(reasons.sorted()))
        .put(
            "files",
            JSONArray(
                files.map { file ->
                    JSONObject()
                        .put("name", file.name)
                        .put("originalBytes", file.originalBytes)
                        .put("readBytes", file.readBytes)
                        .put("includedBytes", file.includedBytes)
                        .put("exportedBytes", file.exportedBytes)
                        .put("allocatedBytes", file.allocatedBytes)
                        .put("strategy", file.strategy)
                        .put("suppressedBytes", file.suppressedBytes)
                        .put("omittedMiddleBytes", file.omittedMiddleBytes)
                        .put("oversizedLineCount", file.oversizedLineCount)
                        .put("suppressionReasons", JSONArray(file.reasons.sorted()))
                }
            )
        )
        .put(
            "omittedFiles",
            JSONArray(
                omittedFiles.map { file ->
                    JSONObject()
                        .put("name", file.name)
                        .put("originalBytes", file.originalBytes)
                        .put("reason", file.reason)
                }
            )
        )
    companion object {
        private const val DEFAULT_MAX_LOG_LINE_BYTES = 64 * 1024
        private const val DEFAULT_MAX_LOG_FILE_BYTES = 8L * 1024 * 1024
        private const val DEFAULT_MAX_LOG_TOTAL_BYTES = 24L * 1024 * 1024
        private const val DEFAULT_CORE_PAGE_SIZE = 128
        private const val MIN_FREE_BYTES = 1_048_576L
        private const val SPACE_RECHECK_BYTES = 1_048_576L
        private val LOG_NAME_PATTERN = Regex("""^logs/mobile-\d{4}-\d{2}-\d{2}\.jsonl$""")
        private val EXPORT_FILE_PATTERN = Regex("""^pim-diagnostics-\d+\.zip(?:\.tmp)?$""")
        private val CORE_SPOOL_PATTERN =
            Regex("""^pim-diagnostics-\d+\.zip\.tmp\.spool$""")
        private val CORE_ENTRIES = setOf(
            "manifest.json", "status.json", "settings.json",
            "database-counts.json", "sync-history.json", "usage-terminal-lifecycle.json",
            "crash-traces.jsonl",
            // REQ-9 / REQ-1~REQ-4：取证两件套随包导出（丢弃明细 + 死因台账）。
            "dropped-locations.jsonl", "forensics.jsonl"
        )

        private fun buildExpectedEntrySet(
            validatedLogEntryNames: List<String>,
            includeRecentLocations: Boolean
        ): Set<String> {
            val result = CORE_ENTRIES.toMutableSet()
            result.addAll(validatedLogEntryNames)
            if (includeRecentLocations) {
                result.add("locations.jsonl")
            }
            return result
        }

        internal fun isValidLogName(name: String): Boolean =
            LOG_NAME_PATTERN.matches(name)
    }

    private suspend fun buildStatus(
        exportNow: Long,
        dao: com.pim.app.data.MobileDataDao
    ): JSONObject {
        val snap = permissionSnapshot()

        val settings = trackingSettingsStore.read()

        val probeResult = connectionProbeStore.result.value

        val status = JSONObject()
            .put("generatedAtUtc", exportNow)
            .put("notificationGranted", snap.notificationGranted)
            .put("preciseLocationGranted", snap.preciseLocationGranted)
            .put("backgroundLocationGranted", snap.backgroundLocationGranted)
            .put("usageAccessGranted", snap.usageAccessGranted)
            .put("activityRecognitionGranted", snap.activityRecognitionGranted)
            .put("batteryOptimizationGranted", snap.batteryOptimizationGranted)
            .put("collectionIntentEnabled", settings.continuousCollectionEnabled)
            .put("serviceRunning", serviceRunning())
            .put("probeOutcome", probeResult?.outcome?.name ?: JSONObject.NULL)
            .put("probeCheckedAtUtc", probeResult?.checkedAtUtcMillis ?: JSONObject.NULL)

        status.put("appUsagePendingCount", db.appUsageDao().unsyncedCount().first())
        status.put("usageEventsPendingCount", dao.pendingUsageEventCount().first())
        status.put("usageSummariesPendingCount", dao.pendingUsageSummaryCount().first())
        status.put("appMetadataPendingCount", dao.pendingAppMetadataCount().first())
        status.put("locationPointsPendingCount", dao.pendingLocationPointCount().first())
        status.put("syncBatchesPendingCount", dao.pendingSyncBatchCount().first())
        status.put("deviceProfilePendingCount", dao.pendingDeviceProfileCount().first())
        status.put("aggregateRejectedCount", dao.aggregateRejectedCount().first())

        // 同步存活度（#568）：事故里"有心搏、但一次同步都没真正开始"无法从包里一眼看出，
        // 这里把"最近一次尝试/成功/当前是否有 run 在跑/被跳过多少次"直接摊平。
        val syncPrefs = context.getSharedPreferences(
            MobileSyncCoordinator.PREFS_NAME_FOR_DIAGNOSTICS,
            Context.MODE_PRIVATE
        )
        status.put(
            "lastSyncAttemptAt",
            syncPrefs.getString(MobileSyncCoordinator.LAST_ATTEMPTED_UPLOAD_AT_KEY, null) ?: JSONObject.NULL
        )
        status.put(
            "lastSyncSuccessAt",
            syncPrefs.getString(MobileSyncCoordinator.LAST_SUCCESSFUL_UPLOAD_AT_KEY, null) ?: JSONObject.NULL
        )
        // 与 Coordinator 同一口径：超过失效上限的标记说明上一进程被强杀残留，不能报"正在同步"（#568）。
        val syncRunStartedAt = syncPrefs.getLong(MobileSyncCoordinator.SYNC_RUN_STARTED_AT_KEY, 0L)
        val syncRunAge = nowMillis() - syncRunStartedAt
        val syncRunActive = syncRunStartedAt > 0L &&
            syncRunAge >= 0L &&
            syncRunAge <= MobileSyncCoordinator.SYNC_RUN_MARKER_STALE_AFTER_MS
        status.put(
            "syncRunStartedAtUtcMillis",
            if (syncRunActive) syncRunStartedAt else JSONObject.NULL
        )
        status.put(
            "syncSkippedBusyCount",
            syncPrefs.getLong(MobileSyncCoordinator.SYNC_SKIPPED_BUSY_COUNT_KEY, 0L)
        )
        val terminalUsage = usageTerminalLifecycleRepository?.refresh()
        if (terminalUsage != null) {
            status.put("rejectedUsageSummaryCount", terminalUsage.rejectedCount)
            status.put("rejectedUsageSummaryReclaimableCount", terminalUsage.reclaimableCount)
            status.put("rejectedUsageSummaryRetentionDays", terminalUsage.retentionDays)
            status.put("rejectedUsageSummaryArchivedCount", terminalUsage.archivedCount)
            status.put("rejectedUsageSummaryLastError", terminalUsage.lastError ?: JSONObject.NULL)
        }
        status.put(
            "crashTraceCount",
            try {
                crashTraceStore?.count() ?: 0
            } catch (e: Exception) {
                structuredLogRepository.warn(
                    "diagnostics-export",
                    "读取崩溃堆栈计数失败：${e.message ?: e::class.java.simpleName}"
                )
                0
            }
        )

        val sched = scheduleSnapshot()
        status.put("scheduleFreshness", sched.freshness.name)
        status.put("scheduleLastSuccessAtUtc", sched.lastSuccessAtMillis ?: JSONObject.NULL)
        status.put("scheduleLastAttemptAtUtc", sched.lastAttemptAtMillis ?: JSONObject.NULL)
        status.put("scheduleLastError", mapErrorKindToSummary(sched.lastError, sched.errorKind))

        val rt = runtimeSnapshot()
        status.put("currentPolicyMode", rt.currentPolicyMode)
        status.put("currentPolicyReason", rt.currentPolicyReason ?: JSONObject.NULL)
        status.put("currentPolicyRequestIntervalMillis", rt.requestIntervalMillis ?: JSONObject.NULL)

        // REQ-3：写入失败可见化——导出新增「连续失败次数 + 最近一次失败时间」（AC-3.1 ③）。
        val writeFailure = policyTransitionWriteFailure()
        status.put("policyTransitionWriteFailureCount", writeFailure.consecutiveFailures)
        status.put(
            "policyTransitionWriteLastFailureAtUtc",
            writeFailure.lastFailureAtUtcMillis ?: JSONObject.NULL
        )

        val transitions = dao.recentPolicyTransitions(limit = 20).first()
        val transitionsArr = JSONArray()
        for (t in transitions) {
            transitionsArr.put(
                JSONObject()
                    .put("fromMode", t.fromMode ?: JSONObject.NULL)
                    .put("toMode", t.toMode)
                    .put("reason", t.reason)
                    .put("occurredAtUtc", t.occurredAtUtc)
            )
        }
        status.put("recentPolicyTransitions", transitionsArr)

        return status
    }

    private fun mapErrorKindToSummary(
        lastError: String?,
        errorKind: ScheduleRefreshErrorKind?
    ): Any {
        if (lastError == null) return JSONObject.NULL
        return when (errorKind) {
            ScheduleRefreshErrorKind.Authentication -> "认证失败"
            ScheduleRefreshErrorKind.Network -> "网络错误"
            ScheduleRefreshErrorKind.Server -> "服务器错误"
            ScheduleRefreshErrorKind.Cache -> "缓存错误"
            null -> "未知错误"
        }
    }

    /**
     * Materializes a stable database snapshot into bounded JSONL spool files.
     *
     * Only the three core-table reads and spool writes run in the Room transaction.
     * ZIP compression, log reads, verification and publication happen after it ends.
     */
    private suspend fun spoolCoreEntries(
        dao: com.pim.app.data.MobileDataDao,
        exportNow: Long,
        includeRecentLocations: Boolean,
        spoolDir: File
    ): List<SpooledCoreEntry> {
        if (!spoolDir.mkdirs() && !spoolDir.isDirectory) {
            throw IOException("Failed to create diagnostic core spool directory")
        }
        return try {
            db.withTransaction {
                val entries = mutableListOf<SpooledCoreEntry>()
                entries += spoolCoreJsonLines(
                    file = File(spoolDir, "dropped-locations.jsonl"),
                    entryName = "dropped-locations.jsonl",
                    readPage = { afterTimeUtc, afterId, limit ->
                        dao.diagnosticDroppedDetailPage(afterTimeUtc, afterId, limit)
                    },
                    timestampOf = { it.recordedAtUtc },
                    idOf = { it.id },
                    toJson = { row ->
                        JSONObject()
                            .put("recordedAtUtc", row.recordedAtUtc)
                            .put("reason", row.reason)
                            .put(
                                "accuracyMeters",
                                row.accuracyMeters?.toDouble() ?: JSONObject.NULL
                            )
                            .put("provider", row.provider ?: JSONObject.NULL)
                            .put("policyMode", row.policyMode)
                    }
                )

                val forensicDao = db.forensicEventDao()
                entries += spoolCoreJsonLines(
                    file = File(spoolDir, "forensics.jsonl"),
                    entryName = "forensics.jsonl",
                    readPage = { afterTimeUtc, afterId, limit ->
                        forensicDao.eventsInRangePage(
                            fromUtc = 0L,
                            toUtc = exportNow,
                            afterOccurredAtUtc = afterTimeUtc,
                            afterId = afterId,
                            pageSize = limit
                        )
                    },
                    timestampOf = { it.occurredAtUtc },
                    idOf = { it.id },
                    toJson = { row ->
                        JSONObject()
                            .put("eventType", row.eventType)
                            .put("occurredAtUtc", row.occurredAtUtc)
                            .put("clientItemKey", row.clientItemKey)
                            .put("syncStatus", row.syncStatus)
                            .put("payload", payloadOf(row.payloadJson))
                    }
                )

                if (includeRecentLocations) {
                    entries += spoolCoreJsonLines(
                        file = File(spoolDir, "locations.jsonl"),
                        entryName = "locations.jsonl",
                        readPage = { afterTimeUtc, afterId, limit ->
                            dao.diagnosticLocationPage(
                                from = exportNow - 24L * 3600_000L,
                                to = exportNow,
                                afterRecordedAtUtc = afterTimeUtc,
                                afterId = afterId,
                                pageSize = limit
                            )
                        },
                        timestampOf = { it.recordedAtUtc },
                        idOf = { it.id },
                        toJson = ::locationToJson
                    )
                }
                entries
            }
        } catch (e: IOException) {
            if (isStorageFailure(e)) {
                throw DiagnosticExportException(
                    "INSUFFICIENT_STORAGE",
                    "Not enough storage space for diagnostic core spool",
                    e
                )
            }
            throw e
        }
    }

    /**
     * Streams one complete row set into an owned spool file. The working set is
     * one page plus one row and its redacted JSON encoding; no row is truncated.
     */
    private suspend fun <T> spoolCoreJsonLines(
        file: File,
        entryName: String,
        readPage: suspend (afterTimeUtc: Long, afterId: Long, limit: Int) -> List<T>,
        timestampOf: (T) -> Long,
        idOf: (T) -> Long,
        toJson: (T) -> JSONObject
    ): SpooledCoreEntry {
        var afterTimeUtc = Long.MIN_VALUE
        var afterId = Long.MIN_VALUE
        var rowCount = 0

        BufferedOutputStream(openCoreSpoolOutput(file)).use { output ->
            while (true) {
                currentCoroutineContext().ensureActive()
                var freeAtPageStart = ensureStorage(requiredBytes = 0L)
                var bytesSinceStorageCheck = 0L
                val page = readPage(afterTimeUtc, afterId, corePageSize)
                if (page.isEmpty()) break

                for (row in page) {
                    currentCoroutineContext().ensureActive()
                    val line = redactedJsonLine(entryName, toJson(row))
                    val lineBytes = line.toByteArray(Charsets.UTF_8)
                    val pendingBytes = bytesSinceStorageCheck + lineBytes.size + 1L
                    val freeForPending = freeAtPageStart - MIN_FREE_BYTES
                    if (pendingBytes > freeForPending || pendingBytes < bytesSinceStorageCheck) {
                        throw insufficientStorage()
                    }
                    output.write(lineBytes)
                    output.write('\n'.code)
                    bytesSinceStorageCheck = pendingBytes

                    if (bytesSinceStorageCheck >= SPACE_RECHECK_BYTES) {
                        freeAtPageStart = ensureStorage(requiredBytes = 0L)
                        bytesSinceStorageCheck = 0L
                    }
                }

                rowCount += page.size
                val last = page.last()
                val nextTimeUtc = timestampOf(last)
                val nextId = idOf(last)
                check(
                    nextTimeUtc > afterTimeUtc ||
                        (nextTimeUtc == afterTimeUtc && nextId > afterId)
                ) { "Pagination cursor did not advance for $entryName" }
                afterTimeUtc = nextTimeUtc
                afterId = nextId
                onCorePageSpooled(entryName, page.size, rowCount)
            }
        }

        return SpooledCoreEntry(
            entryName = entryName,
            file = file,
            rowCount = rowCount,
            bytes = file.length()
        )
    }

    private suspend fun writeSpooledEntry(
        zos: ZipOutputStream,
        entry: SpooledCoreEntry
    ) {
        zos.putNextEntry(ZipEntry(entry.entryName))
        var copied = 0L
        try {
            entry.file.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val read = input.read(buffer)
                    if (read < 0) break
                    if (read == 0) continue
                    zos.write(buffer, 0, read)
                    copied += read
                }
            }
            check(copied == entry.bytes) {
                "Core spool changed while exporting ${entry.entryName}"
            }
            zos.closeEntry()
        } catch (e: Exception) {
            runCatching { zos.closeEntry() }
            throw e
        }
    }

    private suspend fun redactedJsonLine(entryName: String, value: JSONObject): String {
        currentCoroutineContext().ensureActive()
        val redacted = redactor.redactJsonLine(value.toString())
        require(redactor.findCredentialLeaks(redacted).isEmpty()) {
            "Credential leak in $entryName"
        }
        return redacted
    }

    private fun ensureStorage(requiredBytes: Long): Long {
        val available = availableBytes()
        if (
            requiredBytes < 0L ||
            available < MIN_FREE_BYTES ||
            requiredBytes > available - MIN_FREE_BYTES
        ) {
            throw insufficientStorage()
        }
        return available
    }

    private fun insufficientStorage() = DiagnosticExportException(
        "INSUFFICIENT_STORAGE",
        "Not enough storage space for export"
    )

    private fun isStorageFailure(error: IOException): Boolean {
        val message = generateSequence(error as Throwable?) { it.cause }
            .take(8)
            .mapNotNull { it.message }
            .joinToString(" ")
            .lowercase()
        if (
            "enospc" in message ||
            "no space left" in message ||
            "not enough space" in message ||
            "disk full" in message ||
            "insufficient storage" in message
        ) {
            return true
        }
        return runCatching { availableBytes() < MIN_FREE_BYTES }.getOrDefault(false)
    }

    private fun payloadOf(json: String): Any = try {
        JSONObject(json)
    } catch (_: Exception) {
        json
    }

    private fun buildSettings(): JSONObject {
        val s = trackingSettingsStore.read()
        val verboseEnabled = s.verboseLoggingUntilUtcMillis != null &&
            s.verboseLoggingUntilUtcMillis > nowMillis()
        return JSONObject()
            .put("profile", s.profile)
            .put("continuousCollectionEnabled", s.continuousCollectionEnabled)
            .put("normalIntervalMillis", s.normalIntervalMillis)
            .put("scheduleLowFrequencyIntervalMillis", s.scheduleLowFrequencyIntervalMillis)
            .put("movementIntervalMillis", s.movementIntervalMillis)
            .put("scheduleRecoveryThresholdMeters", s.scheduleRecoveryThresholdMeters)
            .put("altitudeWaitTimeoutMillis", s.altitudeWaitTimeoutMillis)
            .put("syncOnUnmeteredOnly", s.syncOnUnmeteredOnly)
            .put("logRetentionDays", s.logRetentionDays)
            .put("verboseLoggingEnabled", verboseEnabled)
            .put(
                "verboseLoggingUntilUtcMillis",
                s.verboseLoggingUntilUtcMillis ?: JSONObject.NULL
            )
    }

    private suspend fun buildDatabaseCounts(
        dao: com.pim.app.data.MobileDataDao
    ): JSONObject {
        val c = dao.diagnosticDatabaseCounts()
        return JSONObject()
            .put("appUsageRowCount", c.appUsageRowCount)
            .put("mobileUsageEventsRowCount", c.mobileUsageEventsRowCount)
            .put("mobileUsageSummariesRowCount", c.mobileUsageSummariesRowCount)
            .put("mobileAppMetadataRowCount", c.mobileAppMetadataRowCount)
            .put("mobileLocationPointsRowCount", c.mobileLocationPointsRowCount)
            .put("mobileLocationDroppedDiagnosticsRowCount", c.mobileLocationDroppedDiagnosticsRowCount)
            .put("mobileLocationPolicyTransitionsRowCount", c.mobileLocationPolicyTransitionsRowCount)
            .put("mobileSyncBatchesRowCount", c.mobileSyncBatchesRowCount)
            .put("mobileLogsRowCount", c.mobileLogsRowCount)
            .put("mobileDeviceProfileRowCount", c.mobileDeviceProfileRowCount)
            .put("mobileForensicEventsRowCount", c.mobileForensicEventsRowCount)
    }

    private suspend fun buildSyncHistory(
        dao: com.pim.app.data.MobileDataDao
    ): JSONArray {
        val rows = dao.diagnosticSyncHistory(limit = 100)
        val arr = JSONArray()
        for (row in rows) {
            val obj = JSONObject()
                .put("entityType", row.entityType)
                .put("rowCount", row.rowCount)
                .put("startedAtUtc", row.startedAtUtc ?: JSONObject.NULL)
                .put("finishedAtUtc", row.finishedAtUtc ?: JSONObject.NULL)
                .put("syncStatus", row.syncStatus)
                .put("createdAtUtc", row.createdAtUtc)
            if (!row.failureReason.isNullOrBlank()) {
                obj.put("failureReason", redactor.redactText(row.failureReason).take(240))
            }
            arr.put(obj)
        }
        return arr
    }

    private suspend fun buildUsageTerminalLifecycle(
        dao: com.pim.app.data.MobileDataDao
    ): JSONObject {
        val snapshot = usageTerminalLifecycleRepository?.refresh()
        val now = nowMillis()
        val retentionDays = snapshot?.retentionDays
            ?: UsageTerminalLifecycleRepository.DEFAULT_RETENTION_DAYS
        val cutoff = now - retentionDays.toLong() * 24L * 60L * 60L * 1_000L
        val currentStats = dao.rejectedUsageSummaryStats(
            limit = UsageTerminalLifecycleRepository.MAX_REASONS
        )
        val reclaimableStats = dao.rejectedUsageSummaryStatsOlderThan(
            cutoffUtc = cutoff,
            limit = UsageTerminalLifecycleRepository.MAX_REASONS
        )
        val archiveHistory = snapshot?.archiveHistory.orEmpty()
            .takeLast(UsageTerminalLifecycleRepository.MAX_ARCHIVE_HISTORY)
        return JSONObject()
            .put("generatedAtUtc", now)
            .put("status", snapshot?.statusText ?: "读取失败")
            .put(
                "rejectedCount",
                snapshot?.rejectedCount ?: dao.countUsageSummariesBySyncStatus(
                    com.pim.app.data.MobileSyncStatus.REJECTED
                )
            )
            .put("reclaimableCount", dao.countRejectedUsageSummariesOlderThan(cutoff))
            .put("retentionDays", retentionDays)
            .put("nextEligibleAtUtc", snapshot?.nextEligibleAtUtc ?: JSONObject.NULL)
            .put("reasons", statsJson(currentStats))
            .put("reclaimableReasons", statsJson(reclaimableStats))
            .put("archivedCount", snapshot?.archivedCount ?: 0L)
            .put("lastReclaimedAtUtc", snapshot?.lastReclaimedAtUtc ?: JSONObject.NULL)
            .put("lastReclaimedCount", snapshot?.lastReclaimedCount ?: 0L)
            .put("lastReclaimedReasons", terminalReasonsJson(snapshot?.lastReclaimedReasons.orEmpty()))
            .put("archiveHistory", terminalArchiveJson(archiveHistory))
            .put("lastError", snapshot?.lastError ?: JSONObject.NULL)
    }

    private fun terminalReasonsJson(reasons: List<TerminalReasonCount>): JSONArray = JSONArray().apply {
        reasons.take(UsageTerminalLifecycleRepository.MAX_REASONS).forEach { item ->
            put(JSONObject().put("reason", item.reason).put("count", item.count))
        }
    }

    private fun terminalArchiveJson(
        history: List<TerminalArchiveEntry>
    ): JSONArray = JSONArray().apply {
        history.forEach { entry ->
            put(
                JSONObject()
                    .put("archivedAtUtc", entry.archivedAtUtc)
                    .put("cutoffUtc", entry.cutoffUtc)
                    .put("count", entry.count)
                    .put("reasons", terminalReasonsJson(entry.reasons))
            )
        }
    }

    private fun statsJson(
        stats: List<com.pim.app.data.RejectedUsageSummaryStat>
    ): JSONArray = JSONArray().apply {
        stats.forEach { stat ->
            put(
                JSONObject()
                    .put("reason", redactor.redactText(stat.reason).take(160))
                    .put("count", stat.count)
                    .put("oldestUpdatedAtUtc", stat.oldestUpdatedAtUtc)
                    .put("newestUpdatedAtUtc", stat.newestUpdatedAtUtc)
            )
        }
    }

    private fun locationToJson(loc: com.pim.app.data.DiagnosticLocationRow): JSONObject {
        return JSONObject()
            .put("latitude", loc.latitude)
            .put("longitude", loc.longitude)
            .put("altitudeMeters", loc.altitudeMeters ?: JSONObject.NULL)
            .put("accuracyMeters", loc.accuracyMeters?.toDouble() ?: JSONObject.NULL)
            .put("speedMetersPerSecond", loc.speedMetersPerSecond?.toDouble() ?: JSONObject.NULL)
            .put("bearingDegrees", loc.bearingDegrees?.toDouble() ?: JSONObject.NULL)
            .put("provider", loc.provider ?: JSONObject.NULL)
            .put("recordedAtUtc", loc.recordedAtUtc)
            .put("source", loc.source)
            .put("policyMode", loc.policyMode)
            .put("scheduleLowFrequency", loc.scheduleLowFrequency)
            .put("motionState", loc.motionState ?: JSONObject.NULL)
            .put("syncStatus", loc.syncStatus)
    }
}

internal class BoundedInputStream(
    private val delegate: InputStream,
    val limit: Long
) : InputStream() {
    init {
        require(limit >= 0L) { "limit must not be negative" }
    }

    var bytesRead: Long = 0L
        private set
    var reachedLimit: Boolean = false
        private set

    override fun read(): Int {
        if (bytesRead >= limit) {
            reachedLimit = true
            return -1
        }
        val value = delegate.read()
        if (value >= 0) bytesRead++
        return value
    }

    override fun read(buffer: ByteArray, offset: Int, length: Int): Int {
        if (length == 0) return 0
        if (bytesRead >= limit) {
            reachedLimit = true
            return -1
        }
        val allowed = minOf(length.toLong(), limit - bytesRead).toInt()
        val read = delegate.read(buffer, offset, allowed)
        if (read > 0) bytesRead += read
        return read
    }

    override fun close() = delegate.close()
}

internal fun boundedBufferedInput(
    input: InputStream,
    readLimit: Long
): BoundedBufferedInput = BoundedBufferedInput(input, readLimit)

internal class BoundedBufferedInput(
    input: InputStream,
    readLimit: Long
) : BufferedInputStream(BoundedInputStream(input, readLimit)) {
    private val boundedSource = `in` as BoundedInputStream

    val bytesRead: Long get() = boundedSource.bytesRead
}
