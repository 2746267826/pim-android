package com.pim.app.notes

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Path
import java.io.File
import java.security.MessageDigest
import kotlin.math.min
import kotlin.math.roundToInt
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.float
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put

/**
 * Non-destructive photo edit recipe stored beside the original photo block.
 *
 * The original asset bytes remain the material identity. The derived JPEG is only a
 * display projection and can always be rebuilt from the original plus this recipe.
 */
internal data class PhotoEdit(
    val crop: PhotoCrop = PhotoCrop.Full,
    val strokes: List<PhotoStroke> = emptyList(),
    val extras: JsonObject = JsonObject(emptyMap()),
) {
    val isIdentity: Boolean get() = crop.isFull && strokes.isEmpty()

    fun validate() {
        crop.validate()
        require(strokes.size <= MAX_STROKES) { "图片圈画笔数超过上限" }
        require(strokes.sumOf { it.points.size.toLong() } <= MAX_POINTS.toLong()) { "图片圈画点数超过上限" }
        strokes.forEach { it.validate() }
    }

    fun encode(): JsonObject = buildJsonObject {
        put("schemaVersion", SCHEMA_VERSION)
        put("crop", crop.encode())
        put("strokes", JsonArray(strokes.map { it.encode() }))
        extras.forEach { (key, value) -> if (key !in CONTROLLED_KEYS) put(key, value) }
    }

    fun digest(): String = MessageDigest.getInstance("SHA-256")
        .digest(encode().toString().toByteArray(Charsets.UTF_8))
        .joinToString("") { "%02x".format(it) }

    companion object {
        const val KEY = "edit"
        const val SCHEMA_VERSION = 1
        const val MAX_STROKES = 500
        const val MAX_POINTS = 20_000
        private val CONTROLLED_KEYS = setOf("schemaVersion", "crop", "strokes")

        fun parse(block: JsonObject): PhotoEdit? = when (val value = block[KEY]) {
            null, kotlinx.serialization.json.JsonNull -> null
            is JsonObject -> fromJson(value)
            else -> throw IllegalArgumentException("图片编辑信息必须是对象")
        }

        fun fromJson(value: JsonObject): PhotoEdit {
            require(value.getValue("schemaVersion").jsonPrimitive.int == SCHEMA_VERSION) {
                "Unsupported photo edit version"
            }
            val crop = value["crop"] as? JsonObject ?: throw IllegalArgumentException("图片裁剪范围无效")
            val strokes = (value["strokes"] as? JsonArray)?.map { element ->
                val stroke = element as? JsonObject ?: throw IllegalArgumentException("图片圈画笔迹无效")
                PhotoStroke.fromJson(stroke)
            } ?: emptyList()
            val edit = PhotoEdit(
                crop = PhotoCrop.fromJson(crop),
                strokes = strokes,
                extras = JsonObject(value.filterKeys { it !in CONTROLLED_KEYS }),
            )
            edit.validate()
            return edit
        }
    }
}

internal data class PhotoCrop(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
    val extras: JsonObject = JsonObject(emptyMap()),
) {
    val isFull: Boolean get() = left == 0f && top == 0f && right == 1f && bottom == 1f
    val width: Float get() = right - left
    val height: Float get() = bottom - top

    fun validate() {
        require(listOf(left, top, right, bottom).all { it.isFinite() }) { "图片裁剪范围无效" }
        require(left in 0f..1f && top in 0f..1f && right in 0f..1f && bottom in 0f..1f) {
            "图片裁剪范围超出画布"
        }
        require(width >= MIN_SIZE && height >= MIN_SIZE) { "图片裁剪范围过小" }
    }

    fun encode(): JsonObject = buildJsonObject {
        put("left", left); put("top", top); put("right", right); put("bottom", bottom)
        extras.forEach { (key, value) -> if (key !in CONTROLLED_KEYS) put(key, value) }
    }

    companion object {
        const val MIN_SIZE = 0.02f
        val Full = PhotoCrop(0f, 0f, 1f, 1f)
        private val CONTROLLED_KEYS = setOf("left", "top", "right", "bottom")

        fun fromJson(value: JsonObject) = PhotoCrop(
            left = value.requiredFloat("left"),
            top = value.requiredFloat("top"),
            right = value.requiredFloat("right"),
            bottom = value.requiredFloat("bottom"),
            extras = JsonObject(value.filterKeys { it !in CONTROLLED_KEYS }),
        )
    }
}

internal data class PhotoStroke(
    val width: Float,
    val color: String,
    val points: List<PhotoPoint>,
    val extras: JsonObject = JsonObject(emptyMap()),
) {
    fun validate() {
        require(width.isFinite() && width in MIN_WIDTH..MAX_WIDTH) { "图片圈画笔宽无效" }
        require(color.matches(COLOR_PATTERN)) { "图片圈画颜色无效" }
        require(points.isNotEmpty() && points.size <= MAX_POINTS_PER_STROKE) { "图片圈画点数无效" }
        points.forEach { it.validate() }
    }

    fun encode(): JsonObject = buildJsonObject {
        put("width", width); put("color", color)
        put("points", JsonArray(points.map { it.encode() }))
        extras.forEach { (key, value) -> if (key !in CONTROLLED_KEYS) put(key, value) }
    }

    companion object {
        const val MIN_WIDTH = 0.0005f
        const val MAX_WIDTH = 0.2f
        const val MAX_POINTS_PER_STROKE = 5_000
        private val COLOR_PATTERN = Regex("""#[0-9A-Fa-f]{6}""")
        private val CONTROLLED_KEYS = setOf("width", "color", "points")

        fun fromJson(value: JsonObject) = PhotoStroke(
            width = value["width"]?.jsonPrimitive?.float ?: 0.008f,
            color = value["color"]?.jsonPrimitive?.content ?: "#b8373c",
            points = (value["points"] as? JsonArray)?.map { element ->
                PhotoPoint.fromJson(element as? JsonObject ?: throw IllegalArgumentException("图片圈画点无效"))
            } ?: emptyList(),
            extras = JsonObject(value.filterKeys { it !in CONTROLLED_KEYS }),
        )
    }
}

internal data class PhotoPoint(
    val x: Float,
    val y: Float,
    val pressure: Float = 1f,
    val extras: JsonObject = JsonObject(emptyMap()),
) {
    fun validate() {
        require(x.isFinite() && y.isFinite() && pressure.isFinite()) { "图片圈画坐标无效" }
        require(x in 0f..1f && y in 0f..1f && pressure in 0f..1f) { "图片圈画坐标超出画布" }
    }

    fun encode(): JsonObject = buildJsonObject {
        put("x", x); put("y", y); put("pressure", pressure)
        extras.forEach { (key, value) -> if (key !in CONTROLLED_KEYS) put(key, value) }
    }

    companion object {
        private val CONTROLLED_KEYS = setOf("x", "y", "pressure")

        fun fromJson(value: JsonObject) = PhotoPoint(
            x = value.requiredFloat("x"),
            y = value.requiredFloat("y"),
            pressure = value["pressure"]?.jsonPrimitive?.float ?: 1f,
            extras = JsonObject(value.filterKeys { it !in CONTROLLED_KEYS }),
        )
    }
}

internal object PhotoEditRenderer {
    fun render(original: File, edit: PhotoEdit?, maxSize: Int = 1600): Bitmap? {
        val oriented = NoteFileStore.photoPreview(original, maxSize) ?: return null
        if (edit == null || edit.isIdentity) return oriented
        edit.validate()

        val sourceWidth = oriented.width
        val sourceHeight = oriented.height
        val left = (edit.crop.left * sourceWidth).roundToInt().coerceIn(0, sourceWidth - 1)
        val top = (edit.crop.top * sourceHeight).roundToInt().coerceIn(0, sourceHeight - 1)
        val right = (edit.crop.right * sourceWidth).roundToInt().coerceIn(left + 1, sourceWidth)
        val bottom = (edit.crop.bottom * sourceHeight).roundToInt().coerceIn(top + 1, sourceHeight)
        val cropped = Bitmap.createBitmap(oriented, left, top, right - left, bottom - top)
        if (cropped !== oriented) oriented.recycle()
        if (edit.strokes.isEmpty()) return cropped

        val mutable = cropped.copy(Bitmap.Config.ARGB_8888, true)
        if (mutable != null) cropped.recycle()
        val target = mutable ?: cropped
        val canvas = Canvas(target)
        val scale = min(target.width, target.height).toFloat()
        edit.strokes.forEach { stroke ->
            val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                style = Paint.Style.STROKE
                strokeCap = Paint.Cap.ROUND
                strokeJoin = Paint.Join.ROUND
                color = Color.parseColor(stroke.color)
                strokeWidth = (stroke.width * scale).coerceAtLeast(1f)
            }
            val path = Path()
            stroke.points.forEachIndexed { index, point ->
                val x = point.x * sourceWidth - left
                val y = point.y * sourceHeight - top
                if (index == 0) path.moveTo(x, y) else path.lineTo(x, y)
            }
            if (stroke.points.size == 1) {
                val point = stroke.points.single()
                canvas.drawCircle(
                    point.x * sourceWidth - left,
                    point.y * sourceHeight - top,
                    paint.strokeWidth / 2f,
                    paint,
                )
            } else {
                canvas.drawPath(path, paint)
            }
        }
        return target
    }
}

private fun JsonObject.requiredFloat(key: String): Float =
    getValue(key).jsonPrimitive.float
