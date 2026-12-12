package com.cactus.localchat.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.Send
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import coil3.compose.AsyncImage
import com.cactus.localchat.model.AppUpdateState
import com.cactus.localchat.model.AppUpdateStatus
import com.cactus.localchat.model.ChatMessage
import com.cactus.localchat.model.MessageRole
import com.cactus.localchat.model.MirageOcrResult
import com.cactus.localchat.model.MissingModelError
import com.cactus.localchat.model.ModelDownloadProgress
import com.cactus.localchat.model.ModelDownloadStatus
import com.cactus.localchat.model.ThermalBatteryState
import com.cactus.localchat.ui.components.CactusMarkdownText
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.theme.CactusColors
import java.io.File
import java.util.Locale

@Composable
fun ChatScreen(
    uiState: ChatUiState,
    onToggleModelMode: () -> Unit,
    onOpenModelManager: () -> Unit,
    onDismissMissingModelError: () -> Unit,
    onAttachImageFromCamera: () -> Unit,
    onAttachImageFromGallery: () -> Unit,
    onToggleDeepDocumentOcr: (Boolean) -> Unit,
    onClearAttachment: () -> Unit,
    onSendMessage: (String) -> Unit,
    onStopGeneration: () -> Unit,
    onInstallAppUpdate: () -> Unit = {},
    onDismissAppUpdateBanner: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var draftText by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()

    val lastMessageLength = uiState.messages.lastOrNull()?.content?.length ?: 0
    LaunchedEffect(uiState.messages.size, lastMessageLength) {
        if (uiState.messages.isNotEmpty()) {
            listState.scrollToItem(uiState.messages.lastIndex)
        }
    }

    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CactusColors.Background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            ChatTopBar(
                modelPillLabel = uiState.activeModel.pillLabel,
                thermalState = uiState.thermalState,
                onToggleModelMode = onToggleModelMode,
                onOpenModelManager = onOpenModelManager,
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            uiState.thermalState.statusBannerMessage?.let { bannerMessage ->
                CoolingDownBanner(
                    message = bannerMessage,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            if (!uiState.appUpdateBannerDismissed &&
                (uiState.appUpdateState.status == AppUpdateStatus.UPDATE_AVAILABLE ||
                    uiState.appUpdateState.status == AppUpdateStatus.READY_TO_INSTALL ||
                    uiState.appUpdateState.status == AppUpdateStatus.PERMISSION_REQUIRED)
            ) {
                AppUpdateAvailableBanner(
                    appUpdateState = uiState.appUpdateState,
                    onInstallClick = onInstallAppUpdate,
                    onDismiss = onDismissAppUpdateBanner,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            uiState.missingModelError?.let { error ->
                MissingModelBanner(
                    error = error,
                    onOpenModelManager = onOpenModelManager,
                    onDismiss = onDismissMissingModelError,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            val activeDownload = uiState.downloadProgress.values.firstOrNull {
                it.status == ModelDownloadStatus.DOWNLOADING || it.status == ModelDownloadStatus.PAUSED
            }
            if (activeDownload != null) {
                BackgroundDownloadBanner(
                    progress = activeDownload,
                    onOpenModelManager = onOpenModelManager,
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                )
            }

            uiState.statusMessage?.let { status ->
                if (status != uiState.thermalState.statusBannerMessage) {
                    Surface(
                        color = CactusColors.SurfaceVariant,
                        shape = RoundedCornerShape(10.dp),
                        border = BorderStroke(1.dp, CactusColors.Outline),
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 16.dp, vertical = 4.dp)
                            .testTag("chat_status_banner"),
                    ) {
                        Text(
                            text = status,
                            style = MaterialTheme.typography.bodySmall.copy(
                                color = CactusColors.OnBackground,
                            ),
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                        )
                    }
                }
            }

            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth(),
            ) {
                if (uiState.messages.isEmpty()) {
                    EmptyChatPlaceholder(
                        activeModelName = uiState.activeModel.displayName,
                        modifier = Modifier
                            .align(Alignment.Center)
                            .padding(24.dp),
                    )
                } else {
                    LazyColumn(
                        state = listState,
                        modifier = Modifier.fillMaxSize(),
                        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        items(
                            items = uiState.messages,
                            key = { it.id },
                        ) { message ->
                            ChatMessageCard(message = message)
                        }
                    }
                }
            }

            Column(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 8.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                uiState.pendingAttachment?.let { attachment ->
                    OcrPreviewSheet(
                        attachment = attachment,
                        onToggleDeepDocumentOcr = onToggleDeepDocumentOcr,
                        onClearAttachment = onClearAttachment,
                    )
                }

                ChatComposerBar(
                    draftText = draftText,
                    onDraftChange = { draftText = it },
                    isGenerating = uiState.isGenerating,
                    hasPendingAttachment = uiState.pendingAttachment != null,
                    activeModelName = uiState.activeModel.displayName,
                    onCameraClick = onAttachImageFromCamera,
                    onGalleryClick = onAttachImageFromGallery,
                    onSendClick = {
                        val payload = draftText.trim().ifEmpty {
                            if (uiState.pendingAttachment != null) "Analyze this image." else ""
                        }
                        if (payload.isNotEmpty()) {
                            onSendMessage(payload)
                            draftText = ""
                        }
                    },
                    onStopClick = onStopGeneration,
                )
            }
        }
    }
}

@Composable
private fun ChatTopBar(
    modelPillLabel: String,
    thermalState: ThermalBatteryState,
    onToggleModelMode: () -> Unit,
    onOpenModelManager: () -> Unit,
) {
    Surface(
        color = CactusColors.Background,
        modifier = Modifier
            .fillMaxWidth()
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 16.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = CactusColors.PrimaryContainer,
                    border = BorderStroke(1.dp, CactusColors.Outline),
                    modifier = Modifier
                        .clip(RoundedCornerShape(999.dp))
                        .clickable(onClick = onToggleModelMode)
                        .testTag("model_mode_pill"),
                ) {
                    Row(
                        modifier = Modifier.padding(horizontal = 12.dp, vertical = 7.dp),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Memory,
                            contentDescription = null,
                            tint = CactusColors.Primary,
                            modifier = Modifier.size(15.dp),
                        )
                        Text(
                            text = modelPillLabel,
                            style = MaterialTheme.typography.labelLarge,
                            maxLines = 1,
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    val telemetryText =
                        "${thermalState.batteryTempC.toInt()}°C • ${String.format(Locale.US, "%.1f", thermalState.ramUsedGb)} GB"

                    Surface(
                        shape = RoundedCornerShape(999.dp),
                        color = CactusColors.Surface,
                        border = BorderStroke(1.dp, CactusColors.Outline),
                    ) {
                        Text(
                            text = telemetryText,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                color = CactusColors.OnBackground,
                            ),
                            maxLines = 1,
                            softWrap = false,
                            modifier = Modifier
                                .padding(horizontal = 10.dp, vertical = 6.dp)
                                .testTag("thermal_ram_indicator"),
                        )
                    }

                    IconButton(
                        onClick = onOpenModelManager,
                        modifier = Modifier.testTag("settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Model Manager and Settings",
                            tint = CactusColors.Primary,
                        )
                    }
                }
            }

            thermalState.warningBadgeText?.let { warning ->
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(start = 16.dp, end = 16.dp, bottom = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = CactusColors.WarningContainer,
                        border = BorderStroke(1.dp, CactusColors.WarningAmber.copy(alpha = 0.45f)),
                        modifier = Modifier.testTag("thermal_warning_badge"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 5.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.WarningAmber,
                                contentDescription = null,
                                tint = CactusColors.WarningAmber,
                                modifier = Modifier.size(14.dp),
                            )
                            Text(
                                text = warning,
                                style = MaterialTheme.typography.labelMedium.copy(
                                    color = CactusColors.WarningAmber,
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }
                    }
                }
            }

            HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)
        }
    }
}

@Composable
private fun CoolingDownBanner(
    message: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("cooling_down_banner"),
        shape = RoundedCornerShape(12.dp),
        color = CactusColors.SevereContainer,
        border = BorderStroke(1.dp, CactusColors.SevereRed.copy(alpha = 0.5f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Icon(
                imageVector = Icons.Outlined.Thermostat,
                contentDescription = null,
                tint = CactusColors.SevereRed,
                modifier = Modifier.size(20.dp),
            )
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = message,
                    style = MaterialTheme.typography.titleSmall.copy(
                        color = CactusColors.SevereRed,
                    ),
                )
                Text(
                    text = "Inference paused and models unloaded until device cools down.",
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = CactusColors.OnBackground,
                    ),
                )
            }
        }
    }
}

@Composable
private fun BackgroundDownloadBanner(
    progress: ModelDownloadProgress,
    onOpenModelManager: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val isPaused = progress.status == ModelDownloadStatus.PAUSED
    val pct = progress.progressFraction?.let { "${(it * 100f).toInt().coerceIn(0, 100)}%" }
    val subtitle = when {
        isPaused -> "Paused (${pct ?: "saved"}) • Tap to resume"
        pct != null -> "Downloading in background ($pct) • Tap to view"
        else -> "Downloading in background • Tap to view"
    }

    Surface(
        onClick = onOpenModelManager,
        modifier = modifier
            .fillMaxWidth()
            .testTag("chat_background_download_banner"),
        shape = RoundedCornerShape(12.dp),
        color = CactusColors.Surface,
        border = BorderStroke(
            width = 1.dp,
            color = if (isPaused) CactusColors.WarningAmber.copy(alpha = 0.45f) else CactusColors.Primary.copy(alpha = 0.35f),
        ),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 8.dp),
            verticalArrangement = Arrangement.spacedBy(6.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = progress.fileName ?: progress.variant.displayName,
                    style = MaterialTheme.typography.labelLarge,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f),
                )
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = subtitle,
                    style = MaterialTheme.typography.labelSmall.copy(
                        color = if (isPaused) CactusColors.WarningAmber else CactusColors.Primary,
                    ),
                )
            }
            val fraction = progress.progressFraction
            if (fraction != null) {
                LinearProgressIndicator(
                    progress = { fraction },
                    color = if (isPaused) CactusColors.WarningAmber else CactusColors.Primary,
                    trackColor = CactusColors.SurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            } else {
                LinearProgressIndicator(
                    color = CactusColors.Primary,
                    trackColor = CactusColors.SurfaceVariant,
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        }
    }
}

@Composable
private fun AppUpdateAvailableBanner(
    appUpdateState: AppUpdateState,
    onInstallClick: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .testTag("app_update_banner"),
        shape = RoundedCornerShape(14.dp),
        color = CactusColors.Surface,
        border = BorderStroke(1.dp, CactusColors.Primary.copy(alpha = 0.35f)),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 14.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = "App update available: v${appUpdateState.latestVersion ?: "latest"}",
                    style = MaterialTheme.typography.titleSmall,
                )
                appUpdateState.message?.let { msg ->
                    Text(
                        text = msg,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            TextButton(onClick = onDismiss) {
                Text("Dismiss", color = CactusColors.OnSurfaceVariant)
            }
            Button(
                onClick = onInstallClick,
                colors = ButtonDefaults.buttonColors(
                    containerColor = CactusColors.PrimaryContainer,
                    contentColor = CactusColors.Primary,
                ),
                modifier = Modifier.testTag("banner_install_update_button"),
            ) {
                Text(
                    if (appUpdateState.status == AppUpdateStatus.READY_TO_INSTALL ||
                        appUpdateState.status == AppUpdateStatus.PERMISSION_REQUIRED
                    ) {
                        "Install"
                    } else {
                        "Update"
                    }
                )
            }
        }
    }
}

@Composable
private fun MissingModelBanner(
    error: MissingModelError,
    onOpenModelManager: () -> Unit,
    onDismiss: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier
            .fillMaxWidth()
            .semantics(mergeDescendants = true) {}
            .testTag("missing_model_banner"),
        shape = RoundedCornerShape(14.dp),
        color = CactusColors.Surface,
        border = BorderStroke(1.dp, CactusColors.SevereRed.copy(alpha = 0.45f)),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(
                    text = "Missing model: ${error.variant.displayName}",
                    style = MaterialTheme.typography.titleSmall.copy(
                        color = CactusColors.SevereRed,
                    ),
                )
                IconButton(
                    onClick = onDismiss,
                    modifier = Modifier.size(24.dp),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Close,
                        contentDescription = "Dismiss missing model notice",
                        tint = CactusColors.OnSurfaceVariant,
                        modifier = Modifier.size(16.dp),
                    )
                }
            }

            Text(
                text = error.message,
                style = MaterialTheme.typography.bodySmall.copy(
                    color = CactusColors.OnBackground,
                ),
            )

            Text(
                text = error.expectedDir,
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    color = CactusColors.OnSurfaceVariant,
                ),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.End,
            ) {
                TextButton(onClick = onDismiss) {
                    Text(
                        text = "Dismiss",
                        color = CactusColors.OnSurfaceVariant,
                    )
                }
                Spacer(modifier = Modifier.width(8.dp))
                Button(
                    onClick = onOpenModelManager,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CactusColors.PrimaryContainer,
                        contentColor = CactusColors.Primary,
                    ),
                ) {
                    Text("Open Model Manager")
                }
            }
        }
    }
}

@Composable
private fun EmptyChatPlaceholder(
    activeModelName: String,
    modifier: Modifier = Modifier,
) {
    Surface(
        modifier = modifier.fillMaxWidth(),
        shape = RoundedCornerShape(16.dp),
        color = CactusColors.Surface,
        border = BorderStroke(1.dp, CactusColors.Outline),
    ) {
        Column(
            modifier = Modifier.padding(20.dp),
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            Text(
                text = "Cactus Local Chat",
                style = MaterialTheme.typography.titleLarge,
            )
            Text(
                text = "Offline On-Device Inference • Zero Network",
                style = MaterialTheme.typography.labelMedium,
            )
            Spacer(modifier = Modifier.height(4.dp))
            Text(
                text = "Active model: $activeModelName",
                style = MaterialTheme.typography.bodyMedium.copy(
                    color = CactusColors.Primary,
                    fontWeight = FontWeight.Medium,
                ),
            )
            Text(
                text = "Attach a photo or capture a document to run fast local Cactus Mirage OCR, or enable Deep Document OCR for direct Gemma 4 E4B vision.",
                style = MaterialTheme.typography.bodySmall,
            )
        }
    }
}

@Composable
private fun ChatMessageCard(
    message: ChatMessage,
) {
    val isUser = message.role == MessageRole.USER

    Row(
        modifier = Modifier.fillMaxWidth(),
        horizontalArrangement = if (isUser) Arrangement.End else Arrangement.Start,
    ) {
        Surface(
            modifier = Modifier
                .then(
                    if (isUser) {
                        Modifier.widthIn(max = 320.dp)
                    } else {
                        Modifier.fillMaxWidth()
                    }
                ),
            shape = RoundedCornerShape(14.dp),
            color = if (isUser) CactusColors.SurfaceVariant else CactusColors.Surface,
            border = BorderStroke(1.dp, CactusColors.Outline),
        ) {
            Column(
                modifier = Modifier.padding(12.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                if (!isUser && (!message.modelLabel.isNullOrBlank() || message.isStreaming || message.pausedReason != null)) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.SpaceBetween,
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Text(
                            text = message.modelLabel ?: "Assistant",
                            style = MaterialTheme.typography.labelMedium.copy(
                                color = CactusColors.OnSurfaceVariant,
                            ),
                        )
                        val statusTag = when {
                            message.pausedReason != null -> message.pausedReason
                            message.isStreaming -> "Generating..."
                            else -> null
                        }
                        if (statusTag != null) {
                            Text(
                                text = statusTag,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = if (message.pausedReason != null) {
                                        CactusColors.WarningAmber
                                    } else {
                                        CactusColors.OnSurfaceVariant
                                    },
                                ),
                            )
                        }
                    }
                }

                message.imagePath?.let { path ->
                    AsyncImage(
                        model = File(path),
                        contentDescription = "Attached message image",
                        contentScale = ContentScale.Crop,
                        modifier = Modifier
                            .fillMaxWidth()
                            .height(170.dp)
                            .clip(RoundedCornerShape(10.dp)),
                    )
                }

                if (message.usedDeepDocumentOcr) {
                    Surface(
                        shape = RoundedCornerShape(8.dp),
                        color = CactusColors.PrimaryContainer,
                        border = BorderStroke(1.dp, CactusColors.Outline),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(5.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.DocumentScanner,
                                contentDescription = null,
                                tint = CactusColors.Primary,
                                modifier = Modifier.size(13.dp),
                            )
                            Text(
                                text = "Deep Document OCR",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = CactusColors.Primary,
                                ),
                            )
                        }
                    }
                }

                message.mirageOcrResult?.let { ocr ->
                    MirageOcrDetailsChip(
                        messageId = message.id,
                        ocrResult = ocr,
                    )
                }

                if (isUser) {
                    if (message.content.isNotBlank()) {
                        Text(
                            text = message.content,
                            style = MaterialTheme.typography.bodyMedium,
                        )
                    }
                } else {
                    CactusMarkdownText(
                        markdown = message.content.ifBlank {
                            if (message.isStreaming) "..." else ""
                        },
                        modifier = Modifier.fillMaxWidth(),
                    )
                }
            }
        }
    }
}

@Composable
private fun MirageOcrDetailsChip(
    messageId: String,
    ocrResult: MirageOcrResult,
) {
    var expanded by rememberSaveable(messageId) { mutableStateOf(false) }

    Column(
        modifier = Modifier.fillMaxWidth(),
        verticalArrangement = Arrangement.spacedBy(6.dp),
    ) {
        Surface(
            shape = RoundedCornerShape(8.dp),
            color = CactusColors.Surface,
            border = BorderStroke(1.dp, CactusColors.Outline),
            modifier = Modifier
                .clip(RoundedCornerShape(8.dp))
                .clickable { expanded = !expanded }
                .testTag("ocr_details_chip"),
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = "OCR <details> (${ocrResult.textBlocks.size} blocks)",
                    style = MaterialTheme.typography.labelMedium.copy(
                        color = CactusColors.Primary,
                    ),
                )
                Icon(
                    imageVector = if (expanded) Icons.Outlined.ExpandLess else Icons.Outlined.ExpandMore,
                    contentDescription = if (expanded) "Collapse OCR details" else "Expand OCR details",
                    tint = CactusColors.OnSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }

        AnimatedVisibility(visible = expanded) {
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = CactusColors.CodeBackground,
                border = BorderStroke(1.dp, CactusColors.Outline),
                modifier = Modifier
                    .fillMaxWidth()
                    .testTag("ocr_details_expanded"),
            ) {
                Column(
                    modifier = Modifier.padding(10.dp),
                    verticalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    if (ocrResult.sceneDescription.isNotBlank()) {
                        Text(
                            text = "Scene: ${ocrResult.sceneDescription}",
                            style = MaterialTheme.typography.bodySmall.copy(
                                color = CactusColors.OnBackground,
                            ),
                        )
                    }
                    if (ocrResult.objects.isNotEmpty()) {
                        Text(
                            text = "Objects: ${ocrResult.objects.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (ocrResult.textBlocks.isNotEmpty()) {
                        val extractedLines = ocrResult.textBlocks.joinToString("\n") { block ->
                            "- [${(block.confidence * 100).toInt()}%] ${block.text}"
                        }
                        Text(
                            text = extractedLines,
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                                color = CactusColors.Primary,
                            ),
                        )
                    }
                    if (ocrResult.rawJson.isNotBlank()) {
                        HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)
                        Text(
                            text = ocrResult.rawJson,
                            style = MaterialTheme.typography.labelSmall.copy(
                                fontFamily = FontFamily.Monospace,
                                color = CactusColors.OnSurfaceVariant,
                            ),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun ChatComposerBar(
    draftText: String,
    onDraftChange: (String) -> Unit,
    isGenerating: Boolean,
    hasPendingAttachment: Boolean,
    activeModelName: String,
    onCameraClick: () -> Unit,
    onGalleryClick: () -> Unit,
    onSendClick: () -> Unit,
    onStopClick: () -> Unit,
) {
    Surface(
        shape = RoundedCornerShape(16.dp),
        color = CactusColors.Surface,
        border = BorderStroke(1.dp, CactusColors.Outline),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 6.dp, vertical = 6.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            IconButton(
                onClick = onCameraClick,
                modifier = Modifier.testTag("camera_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.PhotoCamera,
                    contentDescription = "Capture photo",
                    tint = CactusColors.OnSurfaceVariant,
                )
            }

            IconButton(
                onClick = onGalleryClick,
                modifier = Modifier.testTag("gallery_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.Image,
                    contentDescription = "Select image from gallery",
                    tint = CactusColors.OnSurfaceVariant,
                )
            }

            OutlinedTextField(
                value = draftText,
                onValueChange = onDraftChange,
                modifier = Modifier
                    .weight(1f)
                    .testTag("chat_input"),
                placeholder = {
                    Text(
                        text = "Message $activeModelName...",
                        style = MaterialTheme.typography.bodyMedium.copy(
                            color = CactusColors.OnSurfaceVariant,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                },
                textStyle = MaterialTheme.typography.bodyMedium,
                maxLines = 4,
                keyboardOptions = KeyboardOptions(imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(
                    onSend = {
                        if (!isGenerating && (draftText.isNotBlank() || hasPendingAttachment)) {
                            onSendClick()
                        }
                    },
                ),
                colors = OutlinedTextFieldDefaults.colors(
                    focusedContainerColor = CactusColors.SurfaceVariant,
                    unfocusedContainerColor = CactusColors.SurfaceVariant,
                    focusedBorderColor = CactusColors.Outline,
                    unfocusedBorderColor = CactusColors.Outline,
                    focusedTextColor = CactusColors.OnBackground,
                    unfocusedTextColor = CactusColors.OnBackground,
                    cursorColor = CactusColors.Primary,
                ),
                shape = RoundedCornerShape(12.dp),
            )

            if (isGenerating) {
                FilledIconButton(
                    onClick = onStopClick,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = CactusColors.SevereContainer,
                        contentColor = CactusColors.SevereRed,
                    ),
                    modifier = Modifier.testTag("stop_generation_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Stop,
                        contentDescription = "Stop Generation",
                    )
                }
            } else {
                val canSend = draftText.isNotBlank() || hasPendingAttachment
                FilledIconButton(
                    onClick = onSendClick,
                    enabled = canSend,
                    colors = IconButtonDefaults.filledIconButtonColors(
                        containerColor = CactusColors.PrimaryContainer,
                        contentColor = CactusColors.Primary,
                        disabledContainerColor = CactusColors.SurfaceVariant,
                        disabledContentColor = CactusColors.OnSurfaceVariant,
                    ),
                    modifier = Modifier.testTag("send_button"),
                ) {
                    Icon(
                        imageVector = Icons.AutoMirrored.Outlined.Send,
                        contentDescription = "Send message",
                    )
                }
            }
        }
    }
}
