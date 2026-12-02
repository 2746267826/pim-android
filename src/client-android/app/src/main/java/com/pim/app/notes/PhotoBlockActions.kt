package com.pim.app.notes

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.rememberTransformableState
import androidx.compose.foundation.gestures.transformable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.StrokeJoin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.FileProvider
import com.pim.app.ui.theme.PimPhotoViewerBackground
import com.pim.app.ui.theme.PimPhotoViewerForeground
import com.pim.app.ui.theme.PimTheme
import com.pim.app.ui.theme.pimColor
import java.io.File
import java.util.UUID
import kotlin.math.min
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.int
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.long
import kotlinx.serialization.json.put

internal val PhotoPenColors = listOf(
    "#b8373c" to "红",
    "#252b35" to "墨",
    "#245fba" to "蓝",
    "#216e4e" to "绿",
)

internal val PhotoPenWidths = listOf(
    0.004f to "细",
    0.008f to "中",
    0.014f to "粗",
)

internal data class DeletedPhoto(
    val noteId: String,
    val index: Int,
    val revision: Long,
    val block: JsonObject,
) {
    fun encode(): String = buildJsonObject {
        put("schemaVersion", 1)
        put("noteId", noteId)
        put("index", index)
        put("revision", revision)
        put("block", block)
    }.toString()

    companion object {
        fun decode(text: String): DeletedPhoto? = runCatching {
            val root = NoteJson.parseToJsonElement(text).jsonObject
            require(root.getValue("schemaVersion").jsonPrimitive.int == 1)
            DeletedPhoto(
                noteId = root.getValue("noteId").jsonPrimitive.content,
                index = root.getValue("index").jsonPrimitive.int,
                revision = root.getValue("revision").jsonPrimitive.long,
                block = root.getValue("block").jsonObject,
            )
        }.getOrNull()
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun PhotoBlockItem(
    block: JsonObject,
    displayFile: () -> File,
    actionsEnabled: Boolean,
    onView: () -> Unit,
    onEdit: () -> Unit,
    onRestoreOriginal: () -> Unit,
    onCopy: () -> Unit,
    onCut: () -> Unit,
    onCopyToClipboard: () -> Unit,
    onDelete: () -> Unit,
) {
    val id = block.string("id")
    var menu by remember { mutableStateOf(false) }
    val bitmap by produceState<Bitmap?>(null, block.toString()) {
        value = withContext(Dispatchers.IO) {
            runCatching { NoteFileStore.photoPreview(displayFile(), 1200) }.getOrNull()
        }
    }
    val hasEdit = block[PhotoEdit.KEY] is JsonObject
    Box(
        Modifier.fillMaxWidth().testTag("note-photo-$id")
            .combinedClickable(
                onClickLabel = null,
                onLongClickLabel = "打开图片操作菜单",
                onLongClick = { menu = true },
                onClick = {},
            ),
    ) {
        PhotoBlockImage(bitmap)
        DropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
            DropdownMenuItem(
                text = { Text("查看大图") },
                leadingIcon = { Icon(Icons.Default.Visibility, null) },
                modifier = Modifier.testTag("photo-view-$id"),
                onClick = { menu = false; onView() },
            )
            DropdownMenuItem(
                text = { Text("编辑图片") },
                leadingIcon = { Icon(Icons.Default.Edit, null) },
                enabled = actionsEnabled,
                modifier = Modifier.testTag("photo-edit-$id"),
                onClick = { menu = false; onEdit() },
            )
            if (hasEdit) {
                DropdownMenuItem(
                    text = { Text("还原原图") },
                    leadingIcon = { Icon(Icons.Default.Restore, null) },
                    enabled = actionsEnabled,
                    modifier = Modifier.testTag("photo-restore-$id"),
                    onClick = { menu = false; onRestoreOriginal() },
                )
            }
            DropdownMenuItem(
                text = { Text("复制图片") },
                leadingIcon = { Icon(Icons.Default.ContentCopy, null) },
                enabled = actionsEnabled,
                modifier = Modifier.testTag("photo-copy-$id"),
                onClick = { menu = false; onCopy() },
            )
            DropdownMenuItem(
                text = { Text("剪切图片") },
                leadingIcon = { Icon(Icons.Default.ContentCut, null) },
                enabled = actionsEnabled,
                modifier = Modifier.testTag("photo-cut-$id"),
                onClick = { menu = false; onCut() },
            )
            DropdownMenuItem(
                text = { Text("复制到剪贴板") },
                leadingIcon = { Icon(Icons.Default.ContentPaste, null) },
                enabled = actionsEnabled,
                modifier = Modifier.testTag("photo-clipboard-$id"),
                onClick = { menu = false; onCopyToClipboard() },
            )
            DropdownMenuItem(
                text = { Text("删除图片") },
                leadingIcon = { Icon(Icons.Default.Delete, null) },
                enabled = actionsEnabled,
                modifier = Modifier.testTag("photo-delete-$id"),
                onClick = { menu = false; onDelete() },
            )
        }
    }
}

@Composable
internal fun PhotoViewerDialog(displayFile: () -> File, onClose: () -> Unit) {
    val bitmap by produceState<Bitmap?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching { NoteFileStore.photoPreview(displayFile(), 2400) }.getOrNull()
        }
    }
    var scale by remember { mutableStateOf(1f) }
    var offset by remember { mutableStateOf(Offset.Zero) }
    val transform = rememberTransformableState { zoomChange, panChange, _ ->
        scale = (scale * zoomChange).coerceIn(1f, 5f)
        offset = if (scale == 1f) Offset.Zero else offset + panChange
    }
    Dialog(
        onDismissRequest = onClose,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Box(
            Modifier.fillMaxSize().background(PimPhotoViewerBackground)
                .testTag("photo-viewer"),
        ) {
            val image = bitmap
            if (image != null) {
                Image(
                    image.asImageBitmap(),
                    "笔记照片大图",
                    Modifier.fillMaxSize().graphicsLayer(
                        scaleX = scale, scaleY = scale,
                        translationX = offset.x, translationY = offset.y,
                    ).transformable(transform),
                    contentScale = ContentScale.Fit,
                )
            } else {
                Text(
                    "照片读取中或原文件不可读取；原材料仍保留",
                    Modifier.align(Alignment.Center),
                    color = PimPhotoViewerForeground,
                )
            }
            IconButton(
                onClick = onClose,
                modifier = Modifier.align(Alignment.TopEnd).padding(16.dp)
                    .background(PimPhotoViewerBackground.copy(alpha = 0.45f), CircleShape)
                    .testTag("photo-viewer-close"),
            ) { Icon(Icons.Default.Close, "关闭大图", tint = PimPhotoViewerForeground) }
        }
    }
}

@Composable
@OptIn(ExperimentalMaterial3Api::class)
internal fun PhotoEditDialog(
    originalFile: () -> File,
    initialEdit: PhotoEdit?,
    onCancel: () -> Unit,
    onSave: (PhotoEdit?, (Boolean) -> Unit) -> Unit,
) {
    val bitmap by produceState<Bitmap?>(null) {
        value = withContext(Dispatchers.IO) {
            runCatching { NoteFileStore.photoPreview(originalFile(), 2400) }.getOrNull()
        }
    }
    var mode by remember { mutableStateOf(PhotoEditMode.Crop) }
    var crop by remember(initialEdit) { mutableStateOf(initialEdit?.crop ?: PhotoCrop.Full) }
    var strokes by remember(initialEdit) { mutableStateOf(initialEdit?.strokes ?: emptyList()) }
    var draft by remember { mutableStateOf<PhotoStroke?>(null) }
    var penColor by remember { mutableStateOf(PhotoPenColors.first().first) }
    var penWidth by remember { mutableStateOf(PhotoPenWidths[1].first) }
    var boxSize by remember { mutableStateOf(IntSize.Zero) }
    var saving by remember { mutableStateOf(false) }
    var saveError by remember { mutableStateOf<String?>(null) }
    val handleRadius = with(LocalDensity.current) { 22.dp.toPx() }
    val extras = initialEdit?.extras ?: JsonObject(emptyMap())
    val cropHandleColor = MaterialTheme.colorScheme.primary
    val cropShadeColor = PimPhotoViewerBackground.copy(alpha = 0.48f)
    val cropHandleFill = PimPhotoViewerForeground

    fun save() {
        if (saving) return
        val edit = PhotoEdit(crop, strokes, extras)
        val normalized = if (edit.isIdentity) null else edit
        try {
            normalized?.validate()
        } catch (error: Exception) {
            saveError = error.message?.takeIf { it.isNotBlank() } ?: "图片裁剪范围或圈画无效，未保存"
            return
        }
        saving = true
        saveError = null
        try {
            onSave(normalized) { success ->
                saving = false
                if (!success) saveError = "图片编辑未保存；裁剪、圈画和原图仍保留。请修正后重试。"
            }
        } catch (error: Exception) {
            saving = false
            saveError = error.message?.takeIf { it.isNotBlank() }
                ?: "图片编辑未保存；裁剪、圈画和原图仍保留。请修正后重试。"
        }
    }

    Dialog(
        onDismissRequest = onCancel,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(Modifier.fillMaxSize().testTag("photo-editor"), color = MaterialTheme.colorScheme.surface) {
            Column(Modifier.fillMaxSize()) {
                Row(
                    Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text("编辑图片", Modifier.weight(1f), style = MaterialTheme.typography.titleMedium)
                    TextButton(onClick = onCancel, modifier = Modifier.testTag("photo-edit-cancel")) {
                        Text("取消")
                    }
                    TextButton(
                        onClick = ::save,
                        enabled = bitmap != null && !saving,
                        modifier = Modifier.testTag("photo-edit-save"),
                    ) { Text(if (saving) "保存中" else "保存") }
                }
                saveError?.let {
                    Text(
                        it,
                        color = MaterialTheme.colorScheme.error,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = PimTheme.dimensions.spaceLarge)
                            .testTag("photo-edit-error"),
                    )
                }
                Box(
                    Modifier.weight(1f).fillMaxWidth().background(PimPhotoViewerBackground)
                        .onSizeChanged { boxSize = it }
                        .testTag("photo-editor-canvas"),
                ) {
                    val image = bitmap
                    if (image != null) {
                        val rect = photoFitRect(image, boxSize)
                        Image(
                            image.asImageBitmap(),
                            "待编辑照片",
                            Modifier.fillMaxSize().testTag("photo-editor-image"),
                            contentScale = ContentScale.Fit,
                        )
                        Canvas(
                            Modifier.fillMaxSize().pointerInput(
                                mode, boxSize, image, handleRadius, penColor, penWidth,
                            ) {
                                val imageRect = photoFitRect(image, boxSize)
                                if (mode == PhotoEditMode.Crop) {
                                    var drag: CropDrag? = null
                                    var startCrop = PhotoCrop.Full
                                    var total = Offset.Zero
                                    detectDragGestures(
                                        onDragStart = { point ->
                                            startCrop = crop
                                            total = Offset.Zero
                                            drag = cropDragAt(point, startCrop, imageRect, handleRadius)
                                        },
                                        onDrag = { change, amount ->
                                            val kind = drag
                                            if (kind != null) {
                                                change.consume()
                                                total += amount
                                                crop = dragCrop(kind, startCrop, total, imageRect)
                                            }
                                        },
                                        onDragEnd = { drag = null },
                                        onDragCancel = { drag = null },
                                    )
                                } else {
                                    var active = false
                                    detectDragGestures(
                                        onDragStart = { point ->
                                            val normalized = normalizePhotoPoint(point, imageRect)
                                            active = normalized != null
                                            draft = normalized?.let {
                                                PhotoStroke(penWidth, penColor, listOf(PhotoPoint(it.x, it.y)))
                                            }
                                        },
                                        onDrag = { change, _ ->
                                            if (active) {
                                                change.consume()
                                                val normalized = normalizePhotoPoint(change.position, imageRect)
                                                val current = draft
                                                if (normalized != null && current != null &&
                                                    current.points.size < PhotoStroke.MAX_POINTS_PER_STROKE
                                                ) {
                                                    val last = current.points.last()
                                                    if ((normalized - Offset(last.x, last.y)).getDistance() >= 0.002f) {
                                                        draft = current.copy(
                                                            points = current.points + PhotoPoint(normalized.x, normalized.y)
                                                        )
                                                    }
                                                }
                                            }
                                        },
                                        onDragEnd = {
                                            val finished = draft
                                            if (active && finished != null && finished.points.isNotEmpty()) {
                                                strokes = strokes + finished
                                            }
                                            draft = null
                                            active = false
                                        },
                                        onDragCancel = {
                                            draft = null
                                            active = false
                                        },
                                    )
                                }
                            },
                        ) {
                            val rect = photoFitRect(image, boxSize)
                            val previewStrokes = draft?.let { strokes + it } ?: strokes
                            previewStrokes.forEach { stroke -> drawPhotoStroke(stroke, rect) }
                            if (mode == PhotoEditMode.Crop) {
                                drawCropOverlay(
                                    crop, rect, handleRadius,
                                    cropHandleColor,
                                    cropShadeColor,
                                    cropHandleFill,
                                )
                            }
                            if (rect != Rect.Zero) {
                                drawRect(
                                    Color.Transparent,
                                    topLeft = rect.topLeft,
                                    size = rect.size,
                                    style = Stroke(width = 1.dp.toPx()),
                                )
                            }
                        }
                        if (mode == PhotoEditMode.Crop) {
                            Text(
                                "拖动裁剪框或四角调整范围",
                                Modifier.align(Alignment.BottomCenter).padding(12.dp)
                                    .background(
                                        PimPhotoViewerBackground.copy(alpha = 0.55f),
                                        MaterialTheme.shapes.small,
                                    )
                                    .padding(horizontal = 12.dp, vertical = 6.dp),
                                color = PimPhotoViewerForeground,
                                style = MaterialTheme.typography.labelMedium,
                            )
                        }
                    } else {
                        Text(
                            "照片读取中或原文件不可读取；原材料仍保留",
                            Modifier.align(Alignment.Center),
                            color = PimPhotoViewerForeground,
                        )
                    }
                }
                Column(Modifier.fillMaxWidth().padding(PimTheme.dimensions.spaceMedium)) {
                    Row(
                        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        FilterChip(
                            selected = mode == PhotoEditMode.Crop,
                            onClick = { mode = PhotoEditMode.Crop },
                            label = { Text("裁剪") },
                            modifier = Modifier.testTag("photo-edit-crop"),
                        )
                        FilterChip(
                            selected = mode == PhotoEditMode.Draw,
                            onClick = { mode = PhotoEditMode.Draw },
                            label = { Text("圈画") },
                            modifier = Modifier.testTag("photo-edit-draw"),
                        )
                        TextButton(
                            onClick = { if (strokes.isNotEmpty()) strokes = strokes.dropLast(1) },
                            enabled = strokes.isNotEmpty(),
                            modifier = Modifier.testTag("photo-edit-undo"),
                        ) { Text("撤销笔画") }
                        TextButton(
                            onClick = {
                                crop = PhotoCrop.Full
                                strokes = emptyList()
                                draft = null
                            },
                            modifier = Modifier.testTag("photo-edit-reset"),
                        ) { Text("还原原图") }
                    }
                    if (mode == PhotoEditMode.Draw) {
                        Row(
                            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp),
                            horizontalArrangement = Arrangement.spacedBy(PimTheme.dimensions.spaceSmall),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            PhotoPenColors.forEach { (color, label) ->
                                FilterChip(
                                    selected = penColor == color,
                                    onClick = { penColor = color },
                                    label = { Text(label) },
                                    leadingIcon = {
                                        Box(
                                            Modifier.size(12.dp).background(
                                                pimColor(android.graphics.Color.parseColor(color)),
                                                CircleShape,
                                            )
                                        )
                                    },
                                    modifier = Modifier.testTag("photo-edit-color-$label"),
                                )
                            }
                            PhotoPenWidths.forEach { (width, label) ->
                                FilterChip(
                                    selected = penWidth == width,
                                    onClick = { penWidth = width },
                                    label = { Text(label) },
                                    modifier = Modifier.testTag("photo-edit-width-$label"),
                                )
                            }
                        }
                    }
                }
            }
        }
    }
}

internal fun copyPhotoToSystemClipboard(context: Context, source: File): Result<Unit> = runCatching {
    require(source.isFile) { "Photo file is missing" }
    val directory = File(context.cacheDir, "note-clipboard").apply {
        check(isDirectory || mkdirs()) { "Cannot create photo clipboard directory" }
    }
    directory.listFiles()?.forEach { it.delete() }
    val extension = source.extension.lowercase().takeIf { it in setOf("jpg", "jpeg", "png", "webp") } ?: "jpg"
    val target = File(directory, "${UUID.randomUUID()}.$extension")
    source.copyTo(target, overwrite = true)
    val uri = FileProvider.getUriForFile(context, "${context.packageName}.note-camera", target)
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        ?: error("Clipboard service is unavailable")
    val clip = runCatching { ClipData.newUri(context.contentResolver, "PIM 笔记照片", uri) }
        .getOrElse { ClipData.newRawUri("PIM 笔记照片", uri) }
    clipboard.setPrimaryClip(clip)
}

private enum class PhotoEditMode { Crop, Draw }

private enum class CropDrag { Move, TopLeft, TopRight, BottomLeft, BottomRight }

private fun photoFitRect(bitmap: Bitmap, box: IntSize): Rect {
    if (bitmap.width <= 0 || bitmap.height <= 0 || box.width <= 0 || box.height <= 0) return Rect.Zero
    val scale = min(box.width.toFloat() / bitmap.width, box.height.toFloat() / bitmap.height)
    val width = bitmap.width * scale
    val height = bitmap.height * scale
    val left = (box.width - width) / 2f
    val top = (box.height - height) / 2f
    return Rect(left, top, left + width, top + height)
}

private fun normalizePhotoPoint(point: Offset, rect: Rect): Offset? {
    if (rect.width <= 0f || rect.height <= 0f) return null
    val x = (point.x - rect.left) / rect.width
    val y = (point.y - rect.top) / rect.height
    if (x !in 0f..1f || y !in 0f..1f) return null
    return Offset(x, y)
}

private fun cropDragAt(point: Offset, crop: PhotoCrop, rect: Rect, handleRadius: Float): CropDrag? {
    val left = rect.left + crop.left * rect.width
    val top = rect.top + crop.top * rect.height
    val right = rect.left + crop.right * rect.width
    val bottom = rect.top + crop.bottom * rect.height
    val corners = listOf(
        CropDrag.TopLeft to Offset(left, top),
        CropDrag.TopRight to Offset(right, top),
        CropDrag.BottomLeft to Offset(left, bottom),
        CropDrag.BottomRight to Offset(right, bottom),
    )
    corners.firstOrNull { (_, center) -> (center - point).getDistance() <= handleRadius }
        ?.let { return it.first }
    if (point.x in left..right && point.y in top..bottom) return CropDrag.Move
    return null
}

private fun dragCrop(kind: CropDrag, start: PhotoCrop, total: Offset, rect: Rect): PhotoCrop {
    val dx = total.x / rect.width
    val dy = total.y / rect.height
    val minimum = PhotoCrop.MIN_SIZE
    val next = when (kind) {
        CropDrag.Move -> {
            val width = start.width
            val height = start.height
            val left = (start.left + dx).coerceIn(0f, 1f - width)
            val top = (start.top + dy).coerceIn(0f, 1f - height)
            start.copy(left = left, top = top, right = left + width, bottom = top + height)
        }
        CropDrag.TopLeft -> start.copy(
            left = (start.left + dx).coerceIn(0f, start.right - minimum),
            top = (start.top + dy).coerceIn(0f, start.bottom - minimum),
        )
        CropDrag.TopRight -> start.copy(
            right = (start.right + dx).coerceIn(start.left + minimum, 1f),
            top = (start.top + dy).coerceIn(0f, start.bottom - minimum),
        )
        CropDrag.BottomLeft -> start.copy(
            left = (start.left + dx).coerceIn(0f, start.right - minimum),
            bottom = (start.bottom + dy).coerceIn(start.top + minimum, 1f),
        )
        CropDrag.BottomRight -> start.copy(
            right = (start.right + dx).coerceIn(start.left + minimum, 1f),
            bottom = (start.bottom + dy).coerceIn(start.top + minimum, 1f),
        )
    }
    return next.ensureValidMinimum()
}

/**
 * Float subtraction near the right/bottom edge can produce 0.01999998 for a nominal
 * 0.02 crop. Pull the moving edge inward by a sub-pixel epsilon so the recipe that
 * the control emits always passes [PhotoCrop.validate].
 */
private fun PhotoCrop.ensureValidMinimum(): PhotoCrop {
    var left = this.left
    var top = this.top
    if (right - left < PhotoCrop.MIN_SIZE) {
        left = (right - PhotoCrop.MIN_SIZE - 0.0001f).coerceAtLeast(0f)
    }
    if (bottom - top < PhotoCrop.MIN_SIZE) {
        top = (bottom - PhotoCrop.MIN_SIZE - 0.0001f).coerceAtLeast(0f)
    }
    return copy(left = left, top = top)
}

private fun DrawScope.drawPhotoStroke(stroke: PhotoStroke, rect: Rect) {
    val color = pimColor(android.graphics.Color.parseColor(stroke.color))
    val width = (stroke.width * min(rect.width, rect.height)).coerceAtLeast(1f)
    val points = stroke.points.map { Offset(rect.left + it.x * rect.width, rect.top + it.y * rect.height) }
    if (points.size == 1) {
        drawCircle(color, radius = width / 2f, center = points.single())
        return
    }
    val path = Path().apply {
        moveTo(points.first().x, points.first().y)
        points.drop(1).forEach { lineTo(it.x, it.y) }
    }
    drawPath(path, color, style = Stroke(width = width, cap = StrokeCap.Round, join = StrokeJoin.Round))
}

private fun DrawScope.drawCropOverlay(
    crop: PhotoCrop,
    rect: Rect,
    handleRadius: Float,
    color: Color,
    shade: Color,
    handleFill: Color,
) {
    val left = rect.left + crop.left * rect.width
    val top = rect.top + crop.top * rect.height
    val right = rect.left + crop.right * rect.width
    val bottom = rect.top + crop.bottom * rect.height
    drawRect(shade, Offset(rect.left, rect.top), Size(rect.width, top - rect.top))
    drawRect(shade, Offset(rect.left, bottom), Size(rect.width, rect.bottom - bottom))
    drawRect(shade, Offset(rect.left, top), Size(left - rect.left, bottom - top))
    drawRect(shade, Offset(right, top), Size(rect.right - right, bottom - top))
    drawRect(
        handleFill,
        Offset(left, top),
        Size(right - left, bottom - top),
        style = Stroke(width = 2.dp.toPx()),
    )
    listOf(
        Offset(left, top), Offset(right, top),
        Offset(left, bottom), Offset(right, bottom),
    ).forEach { center ->
        drawCircle(handleFill, radius = handleRadius * 0.55f, center = center)
        drawCircle(color, radius = handleRadius * 0.55f, center = center, style = Stroke(width = 2.dp.toPx()))
    }
}
