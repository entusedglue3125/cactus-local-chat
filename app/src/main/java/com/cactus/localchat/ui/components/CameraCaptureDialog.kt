package com.cactus.localchat.ui.components

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Matrix
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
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
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.AutoAwesome
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cactus.localchat.R
import com.cactus.localchat.model.MirageOcrResult
import com.cactus.localchat.model.MirageTaskConfig
import com.cactus.localchat.model.MirageTaskMode
import com.cactus.localchat.ui.theme.CactusColors
import kotlinx.coroutines.launch
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

@Composable
fun CameraCaptureDialog(
    onImageCaptured: (String) -> Unit,
    onDismiss: () -> Unit,
    mirageConfig: MirageTaskConfig = MirageTaskConfig(),
    deepDocumentOcr: Boolean = false,
    onUpdateMirageConfig: (MirageTaskConfig) -> Unit = {},
    onToggleDeepDocumentOcr: (Boolean) -> Unit = {},
    onAnalyzeLiveFrame: (suspend (ByteArray, Int, Int, MirageTaskConfig) -> MirageOcrResult?)? = null,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val coroutineScope = rememberCoroutineScope()

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.CAMERA,
            ) == PackageManager.PERMISSION_GRANTED
        )
    }
    var cameraError by remember { mutableStateOf<String?>(null) }
    var isCapturing by remember { mutableStateOf(false) }
    var liveMaskingEnabled by remember { mutableStateOf(onAnalyzeLiveFrame != null) }
    var liveResult by remember { mutableStateOf<MirageOcrResult?>(null) }
    var liveFrameWidth by remember { mutableIntStateOf(448) }
    var liveFrameHeight by remember { mutableIntStateOf(448) }

    val currentLiveMasking by rememberUpdatedState(liveMaskingEnabled)
    val currentConfig by rememberUpdatedState(mirageConfig)
    val currentAnalyzerCallback by rememberUpdatedState(onAnalyzeLiveFrame)
    val isLiveInferenceBusy = remember { AtomicBoolean(false) }
    val lastAnalyzedMs = remember { mutableLongStateOf(0L) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasCameraPermission = granted
    }

    LaunchedEffect(hasCameraPermission) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val imageCapture = remember {
        ImageCapture.Builder()
            .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
            .build()
    }
    val imageAnalysis = remember {
        ImageAnalysis.Builder()
            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
            .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
            .build()
    }

    var boundCameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(imageAnalysis) {
        imageAnalysis.setAnalyzer(analysisExecutor) { imageProxy ->
            val callback = currentAnalyzerCallback
            val enabled = currentLiveMasking
            val nowMs = System.currentTimeMillis()
            if (!enabled || callback == null ||
                (nowMs - lastAnalyzedMs.longValue) < 350L ||
                !isLiveInferenceBusy.compareAndSet(false, true)
            ) {
                imageProxy.close()
                return@setAnalyzer
            }

            val rgbFrame = extractUprightRgbFrame(imageProxy, maxEdge = 448)
            imageProxy.close()
            if (rgbFrame == null) {
                isLiveInferenceBusy.set(false)
                return@setAnalyzer
            }
            lastAnalyzedMs.longValue = System.currentTimeMillis()

            coroutineScope.launch {
                try {
                    val result = callback(
                        rgbFrame.rgbBytes,
                        rgbFrame.width,
                        rgbFrame.height,
                        currentConfig,
                    )
                    if (result != null && currentLiveMasking) {
                        liveFrameWidth = rgbFrame.width
                        liveFrameHeight = rgbFrame.height
                        liveResult = result
                    }
                } finally {
                    isLiveInferenceBusy.set(false)
                }
            }
        }
        onDispose {
            imageAnalysis.clearAnalyzer()
            runCatching { boundCameraProvider?.unbindAll() }
            analysisExecutor.shutdownNow()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            color = CactusColors.Background,
            shape = RoundedCornerShape(18.dp),
            border = BorderStroke(1.dp, CactusColors.Outline),
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(14.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Capture & Live Vision",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        if (onAnalyzeLiveFrame != null) {
                            FilterChip(
                                selected = liveMaskingEnabled,
                                onClick = {
                                    liveMaskingEnabled = !liveMaskingEnabled
                                    if (!liveMaskingEnabled) liveResult = null
                                },
                                label = {
                                    Text(
                                        text = if (liveMaskingEnabled) "Live Masking ON" else "Live Masking",
                                        style = MaterialTheme.typography.labelSmall,
                                    )
                                },
                                leadingIcon = {
                                    Icon(
                                        imageVector = Icons.Outlined.AutoAwesome,
                                        contentDescription = null,
                                        modifier = Modifier.size(14.dp),
                                    )
                                },
                                colors = FilterChipDefaults.filterChipColors(
                                    containerColor = CactusColors.SurfaceVariant,
                                    labelColor = CactusColors.OnSurfaceVariant,
                                    selectedContainerColor = CactusColors.PrimaryContainer,
                                    selectedLabelColor = CactusColors.Primary,
                                ),
                                modifier = Modifier.testTag("camera_live_masking_toggle"),
                            )
                        }
                        IconButton(onClick = onDismiss) {
                            Icon(
                                imageVector = Icons.Outlined.Close,
                                contentDescription = "Close camera",
                                tint = CactusColors.OnSurfaceVariant,
                            )
                        }
                    }
                }

                Spacer(modifier = Modifier.height(8.dp))

                if (!hasCameraPermission) {
                    Surface(
                        color = CactusColors.SurfaceVariant,
                        shape = RoundedCornerShape(12.dp),
                        border = BorderStroke(1.dp, CactusColors.Outline),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Column(
                            modifier = Modifier.padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            Text(
                                text = stringResource(R.string.camera_permission_rationale),
                                style = MaterialTheme.typography.bodyMedium,
                            )
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.End,
                            ) {
                                OutlinedButton(onClick = onDismiss) {
                                    Text("Cancel")
                                }
                                Spacer(modifier = Modifier.width(8.dp))
                                Button(
                                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                                    colors = ButtonDefaults.buttonColors(
                                        containerColor = CactusColors.PrimaryContainer,
                                        contentColor = CactusColors.Primary,
                                    ),
                                ) {
                                    Text("Allow Camera")
                                }
                            }
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(3f / 4f)
                            .clip(RoundedCornerShape(12.dp))
                            .background(Color.Black),
                        contentAlignment = Alignment.Center,
                    ) {
                        AndroidView(
                            factory = { viewContext ->
                                val previewView = PreviewView(viewContext).apply {
                                    scaleType = PreviewView.ScaleType.FILL_CENTER
                                }
                                val cameraProviderFuture = ProcessCameraProvider.getInstance(viewContext)
                                cameraProviderFuture.addListener(
                                    {
                                        runCatching {
                                            val cameraProvider = cameraProviderFuture.get()
                                            boundCameraProvider = cameraProvider
                                            val preview = Preview.Builder().build().apply {
                                                surfaceProvider = previewView.surfaceProvider
                                            }
                                            cameraProvider.unbindAll()
                                            cameraProvider.bindToLifecycle(
                                                lifecycleOwner,
                                                CameraSelector.DEFAULT_BACK_CAMERA,
                                                preview,
                                                imageCapture,
                                                imageAnalysis,
                                            )
                                        }.onFailure { throwable ->
                                            cameraError = throwable.message ?: "Camera unavailable on this device."
                                        }
                                    },
                                    ContextCompat.getMainExecutor(viewContext),
                                )
                                previewView
                            },
                            modifier = Modifier.fillMaxSize(),
                        )

                        if (liveMaskingEnabled) {
                            YoloMaskOverlay(
                                result = liveResult,
                                showBoxes = true,
                                showMasks = true,
                                showOcrRegions = true,
                                sourceWidth = liveFrameWidth,
                                sourceHeight = liveFrameHeight,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .testTag("camera_live_mask_overlay"),
                            )
                        }

                        // Real-time "What it is" live identification HUD
                        val activeLive = liveResult
                        if (liveMaskingEnabled && activeLive != null) {
                            Surface(
                                color = CactusColors.Background.copy(alpha = 0.84f),
                                shape = RoundedCornerShape(10.dp),
                                modifier = Modifier
                                    .align(Alignment.BottomCenter)
                                    .fillMaxWidth()
                                    .padding(8.dp)
                                    .specularCardBorder(RoundedCornerShape(10.dp))
                                    .testTag("camera_live_what_it_is_hud"),
                            ) {
                                Column(
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 7.dp),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    if (activeLive.sceneDescription.isNotBlank()) {
                                        Text(
                                            text = "What it is: ${activeLive.sceneDescription}",
                                            style = MaterialTheme.typography.labelMedium.copy(
                                                color = CactusColors.OnBackground,
                                            ),
                                            maxLines = 2,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (activeLive.detectedObjects.isNotEmpty()) {
                                        val objLine = activeLive.detectedObjects.take(5).joinToString(" • ") { obj ->
                                            val pct = if (obj.confidence > 0f) " ${(obj.confidence * 100).toInt()}%" else ""
                                            val desc = obj.description.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: ""
                                            "${obj.name}$pct$desc"
                                        }
                                        Text(
                                            text = objLine,
                                            style = MaterialTheme.typography.labelSmall.copy(
                                                fontFamily = FontFamily.Monospace,
                                                color = CactusColors.Primary,
                                            ),
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                        )
                                    }
                                    if (activeLive.textBlocks.isNotEmpty()) {
                                        val ocrLine = activeLive.textBlocks
                                            .mapNotNull { it.text.trim().takeIf(String::isNotEmpty) }
                                            .take(3)
                                            .joinToString(" | ")
                                        if (ocrLine.isNotEmpty()) {
                                            Text(
                                                text = "OCR: $ocrLine",
                                                style = MaterialTheme.typography.labelSmall.copy(
                                                    fontFamily = FontFamily.Monospace,
                                                    color = Color(0xFF67E8F9),
                                                ),
                                                maxLines = 1,
                                                overflow = TextOverflow.Ellipsis,
                                            )
                                        }
                                    }
                                }
                            }
                        }

                        if (cameraError != null) {
                            Surface(
                                color = CactusColors.Surface.copy(alpha = 0.92f),
                                shape = RoundedCornerShape(10.dp),
                                border = BorderStroke(1.dp, CactusColors.Outline),
                                modifier = Modifier.padding(16.dp),
                            ) {
                                Text(
                                    text = cameraError.orEmpty(),
                                    style = MaterialTheme.typography.bodySmall,
                                    modifier = Modifier.padding(12.dp),
                                )
                            }
                        }
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Text(
                        text = "What should Cactus do?",
                        style = MaterialTheme.typography.labelMedium,
                    )
                    Spacer(modifier = Modifier.height(4.dp))
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .horizontalScroll(rememberScrollState()),
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        val chipColors = FilterChipDefaults.filterChipColors(
                            containerColor = CactusColors.SurfaceVariant,
                            labelColor = CactusColors.OnSurfaceVariant,
                            selectedContainerColor = CactusColors.PrimaryContainer,
                            selectedLabelColor = CactusColors.Primary,
                        )
                        MirageTaskMode.entries.forEach { mode ->
                            val selected = !deepDocumentOcr && mode in mirageConfig.selectedTasks
                            FilterChip(
                                selected = selected,
                                onClick = {
                                    if (deepDocumentOcr) onToggleDeepDocumentOcr(false)
                                    val updated = if (mode in mirageConfig.selectedTasks) {
                                        (mirageConfig.selectedTasks - mode).ifEmpty { setOf(mode) }
                                    } else {
                                        mirageConfig.selectedTasks + mode
                                    }
                                    onUpdateMirageConfig(mirageConfig.copy(selectedTasks = updated))
                                },
                                label = {
                                    Text(
                                        text = mode.shortLabel,
                                        style = MaterialTheme.typography.labelSmall,
                                        maxLines = 1,
                                    )
                                },
                                colors = chipColors,
                                border = FilterChipDefaults.filterChipBorder(
                                    enabled = true,
                                    selected = selected,
                                    borderColor = CactusColors.Outline,
                                    selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                                ),
                                modifier = Modifier.testTag("camera_task_${mode.sectionKey}"),
                            )
                        }
                        FilterChip(
                            selected = deepDocumentOcr,
                            onClick = { onToggleDeepDocumentOcr(!deepDocumentOcr) },
                            label = {
                                Text(
                                    text = "Deep Doc (E4B)",
                                    style = MaterialTheme.typography.labelSmall,
                                    maxLines = 1,
                                )
                            },
                            colors = chipColors,
                            border = FilterChipDefaults.filterChipBorder(
                                enabled = true,
                                selected = deepDocumentOcr,
                                borderColor = CactusColors.Outline,
                                selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                            ),
                            modifier = Modifier.testTag("camera_deep_doc_chip"),
                        )
                    }

                    Spacer(modifier = Modifier.height(10.dp))

                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        OutlinedButton(onClick = onDismiss) {
                            Text("Cancel")
                        }

                        Button(
                            enabled = !isCapturing && cameraError == null,
                            onClick = {
                                isCapturing = true
                                val capturesDir = File(context.cacheDir, "captures").apply { mkdirs() }
                                val outputFile = File(capturesDir, "capture_${System.currentTimeMillis()}.jpg")
                                val outputOptions = ImageCapture.OutputFileOptions.Builder(outputFile).build()
                                imageCapture.takePicture(
                                    outputOptions,
                                    ContextCompat.getMainExecutor(context),
                                    object : ImageCapture.OnImageSavedCallback {
                                        override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                                            isCapturing = false
                                            onImageCaptured(outputFile.absolutePath)
                                        }

                                        override fun onError(exception: ImageCaptureException) {
                                            isCapturing = false
                                            cameraError = exception.message ?: "Capture failed."
                                        }
                                    },
                                )
                            },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CactusColors.PrimaryContainer,
                                contentColor = CactusColors.Primary,
                            ),
                            modifier = Modifier.testTag("camera_capture_shutter"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.PhotoCamera,
                                contentDescription = null,
                                modifier = Modifier.size(18.dp),
                            )
                            Spacer(modifier = Modifier.width(8.dp))
                            Text(if (isCapturing) "Capturing..." else "Capture")
                        }
                    }
                }
            }
        }
    }
}

private data class UprightRgbFrame(
    val rgbBytes: ByteArray,
    val width: Int,
    val height: Int,
)

private fun extractUprightRgbFrame(imageProxy: ImageProxy, maxEdge: Int): UprightRgbFrame? {
    return runCatching {
        val rawBmp = imageProxy.toBitmap()
        val rotation = imageProxy.imageInfo.rotationDegrees
        val uprightBmp = if (rotation != 0) {
            val matrix = Matrix().apply { postRotate(rotation.toFloat()) }
            Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, matrix, true).also {
                if (it !== rawBmp) rawBmp.recycle()
            }
        } else {
            rawBmp
        }

        val maxDim = maxOf(uprightBmp.width, uprightBmp.height)
        val scaledBmp = if (maxDim > maxEdge) {
            val scale = maxEdge.toFloat() / maxDim.toFloat()
            val tw = (uprightBmp.width * scale).toInt().coerceAtLeast(1)
            val th = (uprightBmp.height * scale).toInt().coerceAtLeast(1)
            Bitmap.createScaledBitmap(uprightBmp, tw, th, true).also {
                if (it !== uprightBmp) uprightBmp.recycle()
            }
        } else {
            uprightBmp
        }

        val w = scaledBmp.width
        val h = scaledBmp.height
        val argb = IntArray(w * h)
        scaledBmp.getPixels(argb, 0, w, 0, 0, w, h)
        scaledBmp.recycle()

        val rgb = ByteArray(w * h * 3)
        for (i in argb.indices) {
            val px = argb[i]
            val out = i * 3
            rgb[out] = ((px shr 16) and 0xFF).toByte()
            rgb[out + 1] = ((px shr 8) and 0xFF).toByte()
            rgb[out + 2] = (px and 0xFF).toByte()
        }
        UprightRgbFrame(rgbBytes = rgb, width = w, height = h)
    }.getOrNull()
}
