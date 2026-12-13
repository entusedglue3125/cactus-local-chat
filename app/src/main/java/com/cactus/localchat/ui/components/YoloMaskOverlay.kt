package com.cactus.localchat.ui.components

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathEffect
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.drawText
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.rememberTextMeasurer
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import coil3.compose.AsyncImage
import com.cactus.localchat.model.MirageDetectedObject
import com.cactus.localchat.model.MirageOcrResult
import com.cactus.localchat.model.MirageRleMask
import com.cactus.localchat.model.OcrBoundingBox
import com.cactus.localchat.ui.theme.CactusColors
import java.io.File
import java.util.Locale

private val YoloPalette = listOf(
    Color(0xFF34D399), // Emerald
    Color(0xFF38BDF8), // Sky
    Color(0xFFFBBF24), // Amber
    Color(0xFFA78BFA), // Violet
    Color(0xFFFB7185), // Coral
    Color(0xFF2DD4BF), // Teal
)

private val OcrRegionColor = Color(0xFF67E8F9)

fun yoloObjectColor(index: Int): Color = YoloPalette[index.mod(YoloPalette.size)]

/**
 * Computes upright aspect ratio (accounting for EXIF rotation) from a local image path so YOLO
 * bounding boxes and segmentation masks align 1-to-1 over the displayed photo.
 */
fun resolveUprightImageAspectRatio(imagePath: String, defaultRatio: Float = 4f / 3f): Float {
    val file = File(imagePath)
    if (!file.isFile) return defaultRatio
    return runCatching {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, opts)
        var w = opts.outWidth
        var h = opts.outHeight
        if (w <= 0 || h <= 0) return@runCatching defaultRatio
        val orientation = android.media.ExifInterface(file.absolutePath).getAttributeInt(
            android.media.ExifInterface.TAG_ORIENTATION,
            android.media.ExifInterface.ORIENTATION_NORMAL,
        )
        if (orientation == android.media.ExifInterface.ORIENTATION_ROTATE_90 ||
            orientation == android.media.ExifInterface.ORIENTATION_ROTATE_270 ||
            orientation == android.media.ExifInterface.ORIENTATION_TRANSPOSE ||
            orientation == android.media.ExifInterface.ORIENTATION_TRANSVERSE
        ) {
            val tmp = w
            w = h
            h = tmp
        }
        (w.toFloat() / h.toFloat()).coerceIn(0.45f, 2.2f)
    }.getOrDefault(defaultRatio)
}

/**
 * Decodes Mirage COCO/RLE mask counts into a translucent tinted [ImageBitmap].
 */
fun decodeRleToImageBitmap(
    rle: MirageRleMask,
    tint: Color,
    bbox: OcrBoundingBox? = null,
): ImageBitmap? {
    val w = rle.width
    val h = rle.height
    if (w <= 0 || h <= 0 || w > 1024 || h > 1024 || rle.counts.isEmpty()) return null
    val totalPixels = w * h
    val fillColor = tint.copy(alpha = 0.36f).toArgb()

    // Support standard alternating counts (bg, fg, bg, fg...)
    val rowMajor = IntArray(totalPixels)
    var pos = 0
    var isFg = false
    for (run in rle.counts) {
        val len = run.coerceAtLeast(0)
        if (isFg) {
            val end = (pos + len).coerceAtMost(totalPixels)
            for (i in pos until end) {
                rowMajor[i] = fillColor
            }
        }
        pos += len
        if (pos >= totalPixels) break
        isFg = !isFg
    }

    // Verify if COCO column-major overlaps bbox noticeably better than row-major when bbox exists.
    val pixels = if (bbox != null && w != h) {
        val rowScore = bboxOverlapScore(rowMajor, w, h, bbox, columnMajor = false)
        val colScore = bboxOverlapScore(rowMajor, w, h, bbox, columnMajor = true)
        if (colScore > rowScore) transposePixels(rowMajor, w, h) else rowMajor
    } else {
        rowMajor
    }

    return Bitmap.createBitmap(pixels, w, h, Bitmap.Config.ARGB_8888).asImageBitmap()
}

private fun bboxOverlapScore(
    rawPixels: IntArray,
    w: Int,
    h: Int,
    bbox: OcrBoundingBox,
    columnMajor: Boolean,
): Int {
    val bx0 = normalizeFraction(bbox.left, w.toFloat())
    val by0 = normalizeFraction(bbox.top, h.toFloat())
    val bx1 = normalizeFraction(bbox.right, w.toFloat())
    val by1 = normalizeFraction(bbox.bottom, h.toFloat())
    var hits = 0
    for (idx in rawPixels.indices step 4) {
        if (rawPixels[idx] == 0) continue
        val px = if (columnMajor) idx / h else idx % w
        val py = if (columnMajor) idx % h else idx / w
        val fx = px.toFloat() / w.toFloat()
        val fy = py.toFloat() / h.toFloat()
        if (fx in bx0..bx1 && fy in by0..by1) hits += 1 else hits -= 1
    }
    return hits
}

private fun transposePixels(colMajor: IntArray, w: Int, h: Int): IntArray {
    val out = IntArray(w * h)
    for (x in 0 until w) {
        for (y in 0 until h) {
            out[y * w + x] = colMajor[x * h + y]
        }
    }
    return out
}

private fun normalizeFraction(value: Float, pixelDim: Float): Float {
    return when {
        value <= 1.05f -> value.coerceIn(0f, 1f)
        value <= 1000.5f -> (value / 1000f).coerceIn(0f, 1f)
        pixelDim > 1f -> (value / pixelDim).coerceIn(0f, 1f)
        else -> (value / 1000f).coerceIn(0f, 1f)
    }
}

/**
 * GPU-friendly Compose Canvas drawing YOLO bounding boxes, segmentation polygon/RLE masks,
 * OCR text regions, and "what it is" object label badges directly atop images and live camera frames.
 */
@Composable
fun YoloMaskOverlay(
    result: MirageOcrResult?,
    modifier: Modifier = Modifier,
    showBoxes: Boolean = true,
    showMasks: Boolean = true,
    showOcrRegions: Boolean = true,
    selectedObjectIndex: Int? = null,
    sourceWidth: Int = 1000,
    sourceHeight: Int = 1000,
) {
    if (result == null) return
    val textMeasurer = rememberTextMeasurer()

    val rleBitmaps = remember(result.detectedObjects, showMasks) {
        if (!showMasks) emptyMap()
        else result.detectedObjects.mapIndexedNotNull { index, obj ->
            val rle = obj.rleMask ?: return@mapIndexedNotNull null
            val bmp = decodeRleToImageBitmap(rle, yoloObjectColor(index), obj.boundingBox)
                ?: return@mapIndexedNotNull null
            index to bmp
        }.toMap()
    }

    Canvas(modifier = modifier) {
        val canvasW = size.width
        val canvasH = size.height
        if (canvasW <= 1f || canvasH <= 1f) return@Canvas
        val dimW = sourceWidth.coerceAtLeast(1000).toFloat()
        val dimH = sourceHeight.coerceAtLeast(1000).toFloat()

        // 1. Segmentation masks (polygons, RLE bitmaps, or bbox contours)
        if (showMasks) {
            result.detectedObjects.forEachIndexed { index, obj ->
                val color = yoloObjectColor(index)
                val isSelected = selectedObjectIndex == index
                val rleBmp = rleBitmaps[index]
                if (rleBmp != null) {
                    drawImage(
                        image = rleBmp,
                        dstOffset = IntOffset.Zero,
                        dstSize = IntSize(canvasW.toInt(), canvasH.toInt()),
                    )
                }

                if (obj.maskPolygons.isNotEmpty()) {
                    obj.maskPolygons.forEach { ring ->
                        if (ring.size >= 3) {
                            val path = Path().apply {
                                ring.forEachIndexed { ptIdx, pt ->
                                    val px = normalizeFraction(pt.x, dimW) * canvasW
                                    val py = normalizeFraction(pt.y, dimH) * canvasH
                                    if (ptIdx == 0) moveTo(px, py) else lineTo(px, py)
                                }
                                close()
                            }
                            drawPath(
                                path = path,
                                color = color.copy(alpha = if (isSelected) 0.40f else 0.24f),
                            )
                            drawPath(
                                path = path,
                                color = color.copy(alpha = 0.92f),
                                style = Stroke(width = if (isSelected) 2.5.dp.toPx() else 1.5.dp.toPx()),
                            )
                        }
                    }
                } else if (obj.hasMask && rleBmp == null && obj.boundingBox != null) {
                    val left = normalizeFraction(obj.boundingBox.left, dimW) * canvasW
                    val top = normalizeFraction(obj.boundingBox.top, dimH) * canvasH
                    val right = normalizeFraction(obj.boundingBox.right, dimW) * canvasW
                    val bottom = normalizeFraction(obj.boundingBox.bottom, dimH) * canvasH
                    if (right > left && bottom > top) {
                        drawRoundRect(
                            color = color.copy(alpha = if (isSelected) 0.34f else 0.20f),
                            topLeft = Offset(left, top),
                            size = Size(right - left, bottom - top),
                            cornerRadius = CornerRadius(12.dp.toPx(), 12.dp.toPx()),
                        )
                    }
                }
            }
        }

        // 2. YOLO object bounding boxes + corner brackets + "What It Is" labels
        if (showBoxes) {
            result.detectedObjects.forEachIndexed { index, obj ->
                val bbox = obj.boundingBox ?: return@forEachIndexed
                val left = normalizeFraction(bbox.left, dimW) * canvasW
                val top = normalizeFraction(bbox.top, dimH) * canvasH
                val right = normalizeFraction(bbox.right, dimW) * canvasW
                val bottom = normalizeFraction(bbox.bottom, dimH) * canvasH
                val boxW = right - left
                val boxH = bottom - top
                if (boxW <= 2f || boxH <= 2f) return@forEachIndexed

                val color = yoloObjectColor(index)
                val isSelected = selectedObjectIndex == index
                val strokePx = if (isSelected) 2.4.dp.toPx() else 1.5.dp.toPx()

                drawRect(
                    color = color.copy(alpha = 0.85f),
                    topLeft = Offset(left, top),
                    size = Size(boxW, boxH),
                    style = Stroke(width = strokePx),
                )

                // YOLO L-shaped corner brackets
                val cornerLen = minOf(boxW, boxH, 28.dp.toPx()) * 0.32f
                val cornerStroke = Stroke(width = strokePx * 1.6f)
                val corners = Path().apply {
                    moveTo(left, top + cornerLen); lineTo(left, top); lineTo(left + cornerLen, top)
                    moveTo(right - cornerLen, top); lineTo(right, top); lineTo(right, top + cornerLen)
                    moveTo(left, bottom - cornerLen); lineTo(left, bottom); lineTo(left + cornerLen, bottom)
                    moveTo(right - cornerLen, bottom); lineTo(right, bottom); lineTo(right, bottom - cornerLen)
                }
                drawPath(corners, color = color, style = cornerStroke)

                val badgeText = buildString {
                    if (obj.id != null) append("#${obj.id} ")
                    append(obj.name)
                    if (obj.confidence > 0f) append(" ${(obj.confidence * 100).toInt()}%")
                }
                val measured = textMeasurer.measure(
                    text = badgeText,
                    style = TextStyle(
                        color = Color.Black,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.SemiBold,
                        fontFamily = FontFamily.Monospace,
                    ),
                )
                val padX = 5.dp.toPx()
                val padY = 2.dp.toPx()
                val pillW = measured.size.width + padX * 2f
                val pillH = measured.size.height + padY * 2f
                val pillY = if (top >= pillH + 2f) top - pillH else top
                val pillX = left.coerceIn(0f, (canvasW - pillW).coerceAtLeast(0f))

                drawRoundRect(
                    color = color,
                    topLeft = Offset(pillX, pillY),
                    size = Size(pillW, pillH),
                    cornerRadius = CornerRadius(4.dp.toPx(), 4.dp.toPx()),
                )
                drawText(
                    textLayoutResult = measured,
                    topLeft = Offset(pillX + padX, pillY + padY),
                )
            }
        }

        // 3. OCR text detection regions + read strings
        if (showOcrRegions) {
            val dashEffect = PathEffect.dashPathEffect(floatArrayOf(10f, 6f), 0f)
            result.textBlocks.forEach { block ->
                val bbox = block.boundingBox ?: return@forEach
                val left = normalizeFraction(bbox.left, dimW) * canvasW
                val top = normalizeFraction(bbox.top, dimH) * canvasH
                val right = normalizeFraction(bbox.right, dimW) * canvasW
                val bottom = normalizeFraction(bbox.bottom, dimH) * canvasH
                val boxW = right - left
                val boxH = bottom - top
                if (boxW <= 2f || boxH <= 2f) return@forEach

                drawRect(
                    color = OcrRegionColor.copy(alpha = 0.14f),
                    topLeft = Offset(left, top),
                    size = Size(boxW, boxH),
                )
                drawRect(
                    color = OcrRegionColor,
                    topLeft = Offset(left, top),
                    size = Size(boxW, boxH),
                    style = Stroke(width = 1.3.dp.toPx(), pathEffect = dashEffect),
                )
                if (block.text.isNotBlank()) {
                    val snippet = if (block.text.length > 22) block.text.take(20) + ".." else block.text
                    val measured = textMeasurer.measure(
                        text = snippet,
                        style = TextStyle(
                            color = Color.Black,
                            fontSize = 9.sp,
                            fontWeight = FontWeight.Medium,
                            fontFamily = FontFamily.Monospace,
                        ),
                    )
                    val padX = 4.dp.toPx()
                    val padY = 1.5.dp.toPx()
                    val pillW = measured.size.width + padX * 2f
                    val pillH = measured.size.height + padY * 2f
                    val pillX = left.coerceIn(0f, (canvasW - pillW).coerceAtLeast(0f))
                    val pillY = if (bottom + pillH <= canvasH) bottom else (top - pillH).coerceAtLeast(0f)
                    drawRoundRect(
                        color = OcrRegionColor.copy(alpha = 0.92f),
                        topLeft = Offset(pillX, pillY),
                        size = Size(pillW, pillH),
                        cornerRadius = CornerRadius(3.dp.toPx(), 3.dp.toPx()),
                    )
                    drawText(
                        textLayoutResult = measured,
                        topLeft = Offset(pillX + padX, pillY + padY),
                    )
                }
            }
        }
    }
}

/**
 * Interactive "What It Is" strip listing each detected object with its entity ID, color dot,
 * score, and semantic attribute description.
 */
@Composable
fun MirageWhatItIsStrip(
    objects: List<MirageDetectedObject>,
    selectedIndex: Int?,
    onSelectIndex: (Int?) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (objects.isEmpty()) return
    Column(
        modifier = modifier
            .fillMaxWidth()
            .testTag("what_it_is_strip"),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            objects.forEachIndexed { index, obj ->
                val color = yoloObjectColor(index)
                val selected = selectedIndex == index
                val shape = RoundedCornerShape(999.dp)
                Surface(
                    onClick = { onSelectIndex(if (selected) null else index) },
                    shape = shape,
                    color = if (selected) CactusColors.SurfaceElevated else CactusColors.SurfaceVariant,
                    modifier = Modifier.specularCardBorder(shape, topHighlightAlpha = if (selected) 0.20f else 0.08f),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 5.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(5.dp),
                    ) {
                        Box(
                            modifier = Modifier
                                .size(7.dp)
                                .clip(CircleShape)
                                .background(color),
                        )
                        Text(
                            text = buildString {
                                if (obj.id != null) append("#${obj.id} ")
                                append(obj.name)
                                if (obj.confidence > 0f) append(" ${(obj.confidence * 100).toInt()}%")
                            },
                            style = MaterialTheme.typography.labelSmall.copy(
                                color = CactusColors.OnBackground,
                            ),
                            maxLines = 1,
                        )
                    }
                }
            }
        }

        val focusedObj = selectedIndex?.let { objects.getOrNull(it) } ?: objects.firstOrNull()
        if (focusedObj != null && (focusedObj.description.isNotBlank() || !focusedObj.position.isNullOrBlank() || focusedObj.hasMask)) {
            val detailText = buildString {
                append(focusedObj.name)
                if (focusedObj.description.isNotBlank()) append(": ${focusedObj.description}")
                if (!focusedObj.position.isNullOrBlank()) append(" • ${focusedObj.position}")
                if (focusedObj.hasMask) {
                    append(if (focusedObj.polygonCount > 0) " • ${focusedObj.polygonCount}-pt mask" else " • segmented")
                }
            }
            Text(
                text = detailText,
                style = MaterialTheme.typography.labelSmall.copy(
                    color = CactusColors.OnSurfaceVariant,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

/**
 * Full-screen interactive YOLO + Segmentation Mask + OCR Inspector modal shown when tapping an analyzed image.
 */
@Composable
fun YoloImageInspectorDialog(
    imagePath: String,
    result: MirageOcrResult,
    onDismiss: () -> Unit,
) {
    var showBoxes by remember { mutableStateOf(true) }
    var showMasks by remember { mutableStateOf(true) }
    var showOcr by remember { mutableStateOf(true) }
    var selectedObjectIndex by remember { mutableStateOf<Int?>(0.takeIf { result.detectedObjects.isNotEmpty() }) }
    val aspect = remember(imagePath) { resolveUprightImageAspectRatio(imagePath) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = CactusColors.Background,
            shape = RoundedCornerShape(18.dp),
            modifier = Modifier
                .fillMaxSize()
                .padding(12.dp)
                .specularCardBorder(RoundedCornerShape(18.dp))
                .testTag("yolo_inspector_dialog"),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(14.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "YOLO, Masks & What It Is",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Close inspector",
                            tint = CactusColors.OnSurfaceVariant,
                        )
                    }
                }

                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState()),
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val chipColors = FilterChipDefaults.filterChipColors(
                        containerColor = CactusColors.SurfaceVariant,
                        labelColor = CactusColors.OnSurfaceVariant,
                        selectedContainerColor = CactusColors.PrimaryContainer,
                        selectedLabelColor = CactusColors.Primary,
                    )
                    FilterChip(
                        selected = showBoxes,
                        onClick = { showBoxes = !showBoxes },
                        label = { Text("YOLO Boxes (${result.detectedObjects.size})") },
                        colors = chipColors,
                    )
                    FilterChip(
                        selected = showMasks,
                        onClick = { showMasks = !showMasks },
                        label = { Text("Masks") },
                        colors = chipColors,
                    )
                    FilterChip(
                        selected = showOcr,
                        onClick = { showOcr = !showOcr },
                        label = { Text("OCR Text (${result.textBlocks.size})") },
                        colors = chipColors,
                    )
                }

                Box(
                    modifier = Modifier
                        .weight(1f)
                        .fillMaxWidth(),
                    contentAlignment = Alignment.Center,
                ) {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(aspect)
                            .clip(RoundedCornerShape(12.dp))
                            .background(CactusColors.CodeBackground),
                    ) {
                        AsyncImage(
                            model = File(imagePath),
                            contentDescription = "Annotated image",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize(),
                        )
                        YoloMaskOverlay(
                            result = result,
                            showBoxes = showBoxes,
                            showMasks = showMasks,
                            showOcrRegions = showOcr,
                            selectedObjectIndex = selectedObjectIndex,
                            modifier = Modifier.fillMaxSize(),
                        )
                    }
                }

                if (result.sceneDescription.isNotBlank()) {
                    Text(
                        text = "What it is: ${result.sceneDescription}",
                        style = MaterialTheme.typography.bodySmall.copy(color = CactusColors.OnBackground),
                    )
                }

                MirageWhatItIsStrip(
                    objects = result.detectedObjects,
                    selectedIndex = selectedObjectIndex,
                    onSelectIndex = { selectedObjectIndex = it },
                )
            }
        }
    }
}
