package com.pim.app.notes

import java.io.File
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.floatOrNull

enum class InkCardProblem {
    SourceDamaged,
    PreviewDamaged,
    PairMismatch,
    Unavailable,
}

/** Geometry retained by the ink payload even when the stroke list or preview is no longer readable. */
data class InkCardGeometry(val width: Float, val height: Float) {
    init {
        require(width.isFinite() && height.isFinite() && width > 0f && height > 0f) {
            "Ink card geometry must be positive and finite"
        }
    }
}

/**
 * Reads only the schema dimensions. A damaged stroke list must not erase a still-valid card size.
 * Invalid or missing dimensions fall back to the caller's generic placeholder.
 */
internal fun inkCardGeometry(block: JsonObject): InkCardGeometry? {
    val ink = block["ink"] as? JsonObject ?: return null
    fun dimension(key: String): Float? {
        val primitive = ink[key] as? JsonPrimitive ?: return null
        if (primitive.isString) return null
        return primitive.floatOrNull?.takeIf { it.isFinite() }
    }
    val width = dimension("width") ?: return null
    val height = dimension("height") ?: return null
    if (width !in 80f..2048f || height !in 80f..4096f) return null
    return InkCardGeometry(width, height)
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
    val geometry: InkCardGeometry? = null,
    val message: String = "",
) {
    val degraded: Boolean get() = problem != null
    val showsRecoveredImage: Boolean get() = previewFile != null && (!sourceAvailable || problem == InkCardProblem.PairMismatch)

    companion object {
        fun healthy(
            blockId: String,
            previewFile: File? = null,
            hash: String? = null,
            geometry: InkCardGeometry? = null,
        ) = InkMaterialHealth(
            blockId = blockId,
            previewFile = previewFile,
            expectedHash = hash,
            geometry = geometry,
        )
    }
}
