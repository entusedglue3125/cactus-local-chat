package com.cactus.localchat.ui.components

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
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
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import com.cactus.localchat.R
import com.cactus.localchat.model.MirageTaskConfig
import com.cactus.localchat.model.MirageTaskMode
import com.cactus.localchat.ui.theme.CactusColors
import java.io.File

@Composable
fun CameraCaptureDialog(
    onImageCaptured: (String) -> Unit,
    onDismiss: () -> Unit,
    mirageConfig: MirageTaskConfig = MirageTaskConfig(),
    deepDocumentOcr: Boolean = false,
    onUpdateMirageConfig: (MirageTaskConfig) -> Unit = {},
    onToggleDeepDocumentOcr: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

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

    var boundCameraProvider by remember { mutableStateOf<ProcessCameraProvider?>(null) }

    DisposableEffect(Unit) {
        onDispose {
            boundCameraProvider?.unbindAll()
        }
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            shape = RoundedCornerShape(16.dp),
            color = CactusColors.Surface,
            border = BorderStroke(1.dp, CactusColors.Outline),
        ) {
            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(16.dp),
            ) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(
                        text = "Capture for Local OCR",
                        style = MaterialTheme.typography.titleMedium,
                    )
                    IconButton(onClick = onDismiss) {
                        Icon(
                            imageVector = Icons.Outlined.Close,
                            contentDescription = "Close camera",
                            tint = CactusColors.OnSurfaceVariant,
                        )
                    }
                }

                Spacer(modifier = Modifier.height(12.dp))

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
                            .height(360.dp)
                            .clip(RoundedCornerShape(12.dp)),
                        contentAlignment = Alignment.Center,
                    ) {
                        AndroidView(
                            factory = { viewContext ->
                                val previewView = PreviewView(viewContext)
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

                    Spacer(modifier = Modifier.height(12.dp))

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
