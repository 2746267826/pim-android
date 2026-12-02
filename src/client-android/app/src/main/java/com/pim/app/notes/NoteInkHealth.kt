package com.pim.app.notes

import java.io.File

enum class InkCardProblem {
    SourceDamaged,
    PreviewDamaged,
    PairMismatch,
    Unavailable,
}

/**
 * Per-card handwriting health. A bad card only disables that card; the document and every
 * other Markdown/photo/ink card remain readable and editable.
 */
data class InkMaterialHealth(
    val blockId: String,
    val problem: InkCardProblem? = null,
    val sourceAvailable: Boolean = true,
    val canEdit: Boolean = true,
    val previewFile: File? = null,
    val expectedHash: String? = null,
    val recoveredHash: String? = null,
    val message: String = "",
) {
    val degraded: Boolean get() = problem != null
    val showsRecoveredImage: Boolean get() = previewFile != null && (!sourceAvailable || problem == InkCardProblem.PairMismatch)

    companion object {
        fun healthy(blockId: String, previewFile: File? = null, hash: String? = null) = InkMaterialHealth(
            blockId = blockId,
            previewFile = previewFile,
            expectedHash = hash,
        )
    }
}
