package com.cactus.localchat.ui

import android.os.Build
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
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
import androidx.compose.material.icons.outlined.ArrowDownward
import androidx.compose.material.icons.outlined.Check
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.DocumentScanner
import androidx.compose.material.icons.outlined.ExpandLess
import androidx.compose.material.icons.outlined.ExpandMore
import androidx.compose.material.icons.outlined.Image
import androidx.compose.material.icons.outlined.Memory
import androidx.compose.material.icons.outlined.PhotoCamera
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.Settings
import androidx.compose.material.icons.outlined.Stop
import androidx.compose.material.icons.outlined.Thermostat
import androidx.compose.material.icons.outlined.Tune
import androidx.compose.material.icons.outlined.WarningAmber
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilledIconButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.blur
import androidx.compose.ui.draw.clip
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalHapticFeedback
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
import com.cactus.localchat.model.MirageTaskConfig
import com.cactus.localchat.model.MissingModelError
import com.cactus.localchat.model.ModelDownloadProgress
import com.cactus.localchat.model.ModelDownloadStatus
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.model.ThermalBatteryState
import com.cactus.localchat.ui.components.BreathingInferenceIndicator
import com.cactus.localchat.ui.components.CactusMarkdownText
import com.cactus.localchat.ui.components.ElasticModelLoadBar
import com.cactus.localchat.ui.components.MirageWhatItIsStrip
import com.cactus.localchat.ui.components.OdometerText
import com.cactus.localchat.ui.components.StreamingChunkFadeText
import com.cactus.localchat.ui.components.YoloImageInspectorDialog
import com.cactus.localchat.ui.components.YoloMaskOverlay
import com.cactus.localchat.ui.components.resolveUprightImageAspectRatio
import com.cactus.localchat.ui.components.specularCardBorder
import com.cactus.localchat.ui.components.tactileSquish
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.theme.CactusColors
import com.cactus.localchat.ui.theme.CactusMotion
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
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
    onSelectModel: (ModelVariant) -> Unit = {},
    onUpdateSystemPrompt: (String) -> Unit = {},
    onRegenerateLastResponse: () -> Unit = {},
    onUpdateCpuThreads: (Int) -> Unit = {},
    onUpdateMirageConfig: (MirageTaskConfig) -> Unit = {},
    modifier: Modifier = Modifier,
) {
    var draftText by rememberSaveable { mutableStateOf("") }
    var showModelSwitcherSheet by rememberSaveable { mutableStateOf(false) }
    var showSystemPromptSheet by rememberSaveable { mutableStateOf(false) }
    var showTelemetrySheet by rememberSaveable { mutableStateOf(false) }
    var autoFollow by remember { mutableStateOf(true) }

    val listState = rememberLazyListState()
    val coroutineScope = rememberCoroutineScope()
    val haptics = LocalHapticFeedback.current
    var lastHapticTickMs by remember { mutableLongStateOf(0L) }

    val isScrolled by remember {
        derivedStateOf {
            listState.firstVisibleItemIndex > 0 || listState.firstVisibleItemScrollOffset > 8
        }
    }
    val scrollFraction by remember {
        derivedStateOf {
            ((listState.firstVisibleItemIndex * 200 + listState.firstVisibleItemScrollOffset) / 140f)
                .coerceIn(0f, 1f)
        }
    }
    val isNearBottom by remember(uiState.messages.size) {
        derivedStateOf {
            val lastVisible = listState.layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0
            uiState.messages.isEmpty() || !listState.canScrollForward || lastVisible >= (uiState.messages.lastIndex - 1)
        }
    }

    LaunchedEffect(listState.isScrollInProgress, isNearBottom) {
        if (listState.isScrollInProgress) {
            autoFollow = isNearBottom
        }
    }

    val lastMessageLength = uiState.messages.lastOrNull()?.content?.length ?: 0
    LaunchedEffect(uiState.messages.size, lastMessageLength) {
        if (uiState.messages.isNotEmpty() && autoFollow) {
            listState.scrollToItem(uiState.messages.lastIndex)
        }
    }

    LaunchedEffect(uiState.isGenerating, lastMessageLength) {
        if (uiState.isGenerating && lastMessageLength > 0) {
            val now = System.currentTimeMillis()
            if (now - lastHapticTickMs >= CactusMotion.HapticTickThrottleMs) {
                lastHapticTickMs = now
                haptics.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }
    }

    LaunchedEffect(uiState.modelReadyPulseCount) {
        if (uiState.modelReadyPulseCount > 0) {
            haptics.performHapticFeedback(HapticFeedbackType.LongPress)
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
                scrollFraction = scrollFraction,
                isGenerating = uiState.isGenerating,
                hasCustomSystemPrompt = uiState.systemPrompt.isNotBlank(),
                onToggleModelMode = onToggleModelMode,
                onOpenModelSwitcher = { showModelSwitcherSheet = true },
                onOpenSystemPrompt = { showSystemPromptSheet = true },
                onOpenTelemetrySheet = { showTelemetrySheet = true },
                onOpenModelManager = onOpenModelManager,
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .consumeWindowInsets(innerPadding),
        ) {
            AnimatedVisibility(visible = uiState.isLoadingModel) {
                ElasticModelLoadBar(
                    label = uiState.modelLoadLabel ?: "Loading model into RAM...",
                    modifier = Modifier
                        .padding(horizontal = 16.dp, vertical = 6.dp)
                        .testTag("model_load_bar"),
                )
            }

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
                            val isLatestAssistant = message.id == uiState.messages.lastOrNull()?.id &&
                                message.role == MessageRole.ASSISTANT
                            ChatMessageCard(
                                message = message,
                                showRegenerate = isLatestAssistant && !uiState.isGenerating && !message.isStreaming && message.content.isNotBlank(),
                                tokensPerSec = if (isLatestAssistant) uiState.tokensPerSec else 0f,
                                ttftMs = if (isLatestAssistant) uiState.ttftMs else null,
                                onRegenerate = onRegenerateLastResponse,
                            )
                        }
                    }

                    androidx.compose.animation.AnimatedVisibility(
                        visible = isScrolled && !isNearBottom,
                        enter = scaleIn(animationSpec = CactusMotion.uiSpring(), initialScale = 0.85f) + fadeIn(),
                        exit = scaleOut(animationSpec = CactusMotion.uiSpring(), targetScale = 0.85f) + fadeOut(),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = 10.dp),
                    ) {
                        val jumpInteraction = remember { MutableInteractionSource() }
                        Surface(
                            onClick = {
                                autoFollow = true
                                coroutineScope.launch {
                                    listState.animateScrollToItem(uiState.messages.lastIndex)
                                }
                            },
                            interactionSource = jumpInteraction,
                            shape = RoundedCornerShape(999.dp),
                            color = CactusColors.SurfaceElevated,
                            modifier = Modifier
                                .tactileSquish(jumpInteraction)
                                .specularCardBorder(RoundedCornerShape(999.dp), topHighlightAlpha = 0.14f)
                                .testTag("jump_to_bottom_pill"),
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.ArrowDownward,
                                    contentDescription = "Jump to bottom",
                                    tint = CactusColors.Primary,
                                    modifier = Modifier.size(15.dp),
                                )
                                Text(
                                    text = "Jump to Bottom",
                                    style = MaterialTheme.typography.labelMedium.copy(
                                        color = CactusColors.Primary,
                                    ),
                                )
                            }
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
                        onUpdateMirageConfig = onUpdateMirageConfig,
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
                            autoFollow = true
                            onSendMessage(payload)
                            draftText = ""
                        }
                    },
                    onStopClick = onStopGeneration,
                )
            }
        }
    }

    if (showModelSwitcherSheet) {
        ModalBottomSheet(
            onDismissRequest = { showModelSwitcherSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = CactusColors.Surface,
            contentColor = CactusColors.OnBackground,
        ) {
            ModelSwitcherSheetContent(
                activeModel = uiState.activeModel,
                modelStorageInfo = uiState.modelStorageInfo,
                onSelectModel = { variant ->
                    onSelectModel(variant)
                    showModelSwitcherSheet = false
                },
                onOpenModelManager = {
                    showModelSwitcherSheet = false
                    onOpenModelManager()
                },
            )
        }
    }

    if (showSystemPromptSheet) {
        ModalBottomSheet(
            onDismissRequest = { showSystemPromptSheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = CactusColors.Surface,
            contentColor = CactusColors.OnBackground,
        ) {
            SystemPromptSheetContent(
                currentPrompt = uiState.systemPrompt,
                onSavePrompt = { prompt ->
                    onUpdateSystemPrompt(prompt)
                    showSystemPromptSheet = false
                },
                onDismiss = { showSystemPromptSheet = false },
            )
        }
    }

    if (showTelemetrySheet) {
        ModalBottomSheet(
            onDismissRequest = { showTelemetrySheet = false },
            sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
            containerColor = CactusColors.Surface,
            contentColor = CactusColors.OnBackground,
        ) {
            HardwareTelemetrySheetContent(
                uiState = uiState,
                onUpdateCpuThreads = onUpdateCpuThreads,
            )
        }
    }
}

@Composable
private fun ChatTopBar(
    modelPillLabel: String,
    thermalState: ThermalBatteryState,
    scrollFraction: Float,
    isGenerating: Boolean,
    hasCustomSystemPrompt: Boolean,
    onToggleModelMode: () -> Unit,
    onOpenModelSwitcher: () -> Unit,
    onOpenSystemPrompt: () -> Unit,
    onOpenTelemetrySheet: () -> Unit,
    onOpenModelManager: () -> Unit,
) {
    val headerOpacity by animateFloatAsState(
        targetValue = 0.88f + 0.10f * scrollFraction,
        animationSpec = tween(durationMillis = 140),
        label = "header_opacity",
    )
    val shouldBlurHeader = Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && scrollFraction > 0.05f && !isGenerating
    val pillInteraction = remember { MutableInteractionSource() }
    val switcherInteraction = remember { MutableInteractionSource() }
    val telemetryInteraction = remember { MutableInteractionSource() }
    val promptInteraction = remember { MutableInteractionSource() }
    val settingsInteraction = remember { MutableInteractionSource() }

    Surface(
        color = CactusColors.Background.copy(alpha = headerOpacity),
        modifier = Modifier
            .fillMaxWidth()
            .then(if (shouldBlurHeader) Modifier.blur((scrollFraction * 6f).dp) else Modifier)
            .statusBarsPadding(),
    ) {
        Column(modifier = Modifier.fillMaxWidth()) {
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(horizontal = 12.dp, vertical = 10.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    Surface(
                        onClick = onToggleModelMode,
                        interactionSource = pillInteraction,
                        shape = RoundedCornerShape(999.dp),
                        color = CactusColors.PrimaryContainer,
                        modifier = Modifier
                            .tactileSquish(pillInteraction)
                            .specularCardBorder(RoundedCornerShape(999.dp))
                            .testTag("model_mode_pill"),
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 11.dp, vertical = 7.dp),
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
                                softWrap = false,
                            )
                        }
                    }

                    IconButton(
                        onClick = onOpenModelSwitcher,
                        interactionSource = switcherInteraction,
                        modifier = Modifier
                            .size(30.dp)
                            .tactileSquish(switcherInteraction)
                            .testTag("model_switcher_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.ExpandMore,
                            contentDescription = "Open model switcher",
                            tint = CactusColors.OnSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(4.dp),
                ) {
                    val telemetryText =
                        "${thermalState.batteryTempC.toInt()}°C • ${String.format(Locale.US, "%.1f", thermalState.ramUsedGb)} GB"

                    Surface(
                        onClick = onOpenTelemetrySheet,
                        interactionSource = telemetryInteraction,
                        shape = RoundedCornerShape(999.dp),
                        color = CactusColors.Surface,
                        modifier = Modifier
                            .tactileSquish(telemetryInteraction)
                            .specularCardBorder(RoundedCornerShape(999.dp))
                            .testTag("thermal_ram_indicator"),
                    ) {
                        OdometerText(
                            text = telemetryText,
                            style = MaterialTheme.typography.labelMedium.copy(
                                fontFamily = FontFamily.Monospace,
                                color = CactusColors.OnBackground,
                            ),
                            modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp),
                        )
                    }

                    IconButton(
                        onClick = onOpenSystemPrompt,
                        interactionSource = promptInteraction,
                        modifier = Modifier
                            .size(34.dp)
                            .tactileSquish(promptInteraction)
                            .testTag("system_prompt_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Tune,
                            contentDescription = "System prompt",
                            tint = if (hasCustomSystemPrompt) CactusColors.Primary else CactusColors.OnSurfaceVariant,
                            modifier = Modifier.size(18.dp),
                        )
                    }

                    IconButton(
                        onClick = onOpenModelManager,
                        interactionSource = settingsInteraction,
                        modifier = Modifier
                            .size(36.dp)
                            .tactileSquish(settingsInteraction)
                            .testTag("settings_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Settings,
                            contentDescription = "Model Manager and Settings",
                            tint = CactusColors.Primary,
                            modifier = Modifier.size(20.dp),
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
        modifier = modifier
            .fillMaxWidth()
            .specularCardBorder(RoundedCornerShape(16.dp)),
        shape = RoundedCornerShape(16.dp),
        color = CactusColors.Surface,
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
    showRegenerate: Boolean = false,
    tokensPerSec: Float = 0f,
    ttftMs: Long? = null,
    onRegenerate: () -> Unit = {},
) {
    val isUser = message.role == MessageRole.USER
    val cardShape = RoundedCornerShape(14.dp)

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
                )
                .animateContentSize(animationSpec = CactusMotion.uiSpring())
                .specularCardBorder(shape = cardShape),
            shape = cardShape,
            color = if (isUser) CactusColors.SurfaceVariant else CactusColors.Surface,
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
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            if (tokensPerSec > 0f && message.content.isNotBlank()) {
                                val metricText = buildString {
                                    append(String.format(Locale.US, "%.1f tok/s", tokensPerSec))
                                    if (ttftMs != null) {
                                        append(" • ${ttftMs}ms")
                                    }
                                }
                                OdometerText(
                                    text = metricText,
                                    style = MaterialTheme.typography.labelSmall.copy(
                                        fontFamily = FontFamily.Monospace,
                                        color = CactusColors.OnSurfaceVariant,
                                    ),
                                )
                            }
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
                }

                message.imagePath?.let { path ->
                    var showInspector by remember(message.id) { mutableStateOf(false) }
                    var selectedObjectIdx by remember(message.id) { mutableStateOf<Int?>(null) }
                    var showOverlays by remember(message.id) { mutableStateOf(true) }
                    val aspect = remember(path) { resolveUprightImageAspectRatio(path) }
                    val ocrOverlay = message.mirageOcrResult

                    Box(
                        modifier = Modifier
                            .fillMaxWidth()
                            .aspectRatio(aspect)
                            .clip(RoundedCornerShape(10.dp))
                            .clickable(enabled = ocrOverlay != null) { showInspector = true }
                            .testTag("message_yolo_overlay"),
                    ) {
                        AsyncImage(
                            model = File(path),
                            contentDescription = "Attached message image",
                            contentScale = ContentScale.FillBounds,
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (ocrOverlay != null && showOverlays) {
                            YoloMaskOverlay(
                                result = ocrOverlay,
                                showBoxes = true,
                                showMasks = true,
                                showOcrRegions = true,
                                selectedObjectIndex = selectedObjectIdx,
                                modifier = Modifier.fillMaxSize(),
                            )
                        }
                    }

                    if (ocrOverlay != null &&
                        (ocrOverlay.detectedObjects.isNotEmpty() || ocrOverlay.textBlocks.isNotEmpty())
                    ) {
                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            TextButton(
                                onClick = { showOverlays = !showOverlays },
                                modifier = Modifier.testTag("toggle_image_overlays"),
                            ) {
                                Text(
                                    text = if (showOverlays) "Hide YOLO/Masks" else "Show YOLO/Masks",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                            TextButton(
                                onClick = { showInspector = true },
                                modifier = Modifier.testTag("open_yolo_inspector"),
                            ) {
                                Text(
                                    text = "Inspect (${ocrOverlay.detectedObjects.size} obj • ${ocrOverlay.textBlocks.size} txt)",
                                    style = MaterialTheme.typography.labelSmall,
                                )
                            }
                        }

                        if (ocrOverlay.detectedObjects.isNotEmpty()) {
                            MirageWhatItIsStrip(
                                objects = ocrOverlay.detectedObjects,
                                selectedIndex = selectedObjectIdx,
                                onSelectIndex = { selectedObjectIdx = it },
                            )
                        }
                    }

                    if (showInspector && ocrOverlay != null) {
                        YoloImageInspectorDialog(
                            imagePath = path,
                            result = ocrOverlay,
                            onDismiss = { showInspector = false },
                        )
                    }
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
                } else if (message.isStreaming && message.content.isBlank()) {
                    BreathingInferenceIndicator(
                        label = message.pausedReason ?: "Prefilling context...",
                        modifier = Modifier.testTag("breathing_inference_indicator"),
                    )
                } else if (message.isStreaming && !message.content.contains("```")) {
                    StreamingChunkFadeText(
                        content = message.content,
                        isStreaming = true,
                        style = MaterialTheme.typography.bodyMedium,
                        modifier = Modifier.fillMaxWidth(),
                    )
                } else {
                    CactusMarkdownText(
                        markdown = message.content,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                if (showRegenerate) {
                    val regenInteraction = remember { MutableInteractionSource() }
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        horizontalArrangement = Arrangement.End,
                    ) {
                        TextButton(
                            onClick = onRegenerate,
                            interactionSource = regenInteraction,
                            modifier = Modifier
                                .tactileSquish(regenInteraction)
                                .testTag("regenerate_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.Refresh,
                                contentDescription = "Regenerate response",
                                tint = CactusColors.OnSurfaceVariant,
                                modifier = Modifier.size(14.dp),
                            )
                            Spacer(modifier = Modifier.width(5.dp))
                            Text(
                                text = "Regenerate",
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = CactusColors.OnSurfaceVariant,
                                ),
                            )
                        }
                    }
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
                    if (ocrResult.detectedObjects.isNotEmpty()) {
                        val objectSummary = ocrResult.detectedObjects.joinToString("\n") { obj ->
                            buildString {
                                append("- ")
                                if (obj.id != null) append("#${obj.id} ")
                                append(obj.name)
                                if (obj.description.isNotBlank()) append(" (${obj.description})")
                                if (obj.confidence > 0f) append(" [${(obj.confidence * 100).toInt()}%]")
                                if (!obj.position.isNullOrBlank()) append(" @ ${obj.position}")
                                if (obj.boundingBox != null) {
                                    append(" box=[${obj.boundingBox.left.toInt()},${obj.boundingBox.top.toInt()},${obj.boundingBox.right.toInt()},${obj.boundingBox.bottom.toInt()}]")
                                }
                                if (obj.hasMask) {
                                    append(if (obj.polygonCount > 0) " [mask:${obj.polygonCount}p]" else " [mask]")
                                }
                            }
                        }
                        Text(
                            text = "Objects:\n$objectSummary",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    } else if (ocrResult.objects.isNotEmpty()) {
                        Text(
                            text = "Objects: ${ocrResult.objects.joinToString(", ")}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    ocrResult.maskSummary?.let { masks ->
                        Text(
                            text = "Segmentation: $masks",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (ocrResult.relations.isNotEmpty()) {
                        val relLines = ocrResult.relations.joinToString("\n") { rel ->
                            "- ${rel.subject} ${rel.predicate} ${rel.objectName}".trim()
                        }
                        Text(
                            text = "Spatial Relations:\n$relLines",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (ocrResult.events.isNotEmpty()) {
                        val eventLines = ocrResult.events.joinToString("\n") { ev ->
                            "- ${ev.actor} ${ev.action} ${ev.target}".trim()
                        }
                        Text(
                            text = "Events:\n$eventLines",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (!ocrResult.reasoning.isNullOrBlank()) {
                        Text(
                            text = "Reasoning: ${ocrResult.reasoning}",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (ocrResult.formDecisions.isNotEmpty()) {
                        val formLines = ocrResult.formDecisions.joinToString("\n") { form ->
                            val prob = form.probability?.let { " (${(it * 100).toInt()}%)" } ?: ""
                            "- ${form.field}: ${form.value}$prob"
                        }
                        Text(
                            text = "Form Decisions:\n$formLines",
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
    val composerShape = RoundedCornerShape(16.dp)
    val cameraInteraction = remember { MutableInteractionSource() }
    val galleryInteraction = remember { MutableInteractionSource() }
    val sendStopInteraction = remember { MutableInteractionSource() }

    Surface(
        shape = composerShape,
        color = CactusColors.Surface,
        modifier = Modifier
            .fillMaxWidth()
            .specularCardBorder(composerShape),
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
                interactionSource = cameraInteraction,
                modifier = Modifier
                    .tactileSquish(cameraInteraction)
                    .testTag("camera_button"),
            ) {
                Icon(
                    imageVector = Icons.Outlined.PhotoCamera,
                    contentDescription = "Capture photo",
                    tint = CactusColors.OnSurfaceVariant,
                )
            }

            IconButton(
                onClick = onGalleryClick,
                interactionSource = galleryInteraction,
                modifier = Modifier
                    .tactileSquish(galleryInteraction)
                    .testTag("gallery_button"),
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

            AnimatedContent(
                targetState = isGenerating,
                transitionSpec = {
                    val anim = tween<Float>(durationMillis = CactusMotion.MorphMs)
                    (fadeIn(anim) + scaleIn(initialScale = 0.8f, animationSpec = anim)) togetherWith
                        (fadeOut(anim) + scaleOut(targetScale = 0.8f, animationSpec = anim))
                },
                label = "send_stop_morph",
            ) { generating ->
                if (generating) {
                    FilledIconButton(
                        onClick = onStopClick,
                        interactionSource = sendStopInteraction,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = CactusColors.SevereContainer,
                            contentColor = CactusColors.SevereRed,
                        ),
                        modifier = Modifier
                            .tactileSquish(sendStopInteraction)
                            .testTag("stop_generation_button"),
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
                        interactionSource = sendStopInteraction,
                        colors = IconButtonDefaults.filledIconButtonColors(
                            containerColor = CactusColors.PrimaryContainer,
                            contentColor = CactusColors.Primary,
                            disabledContainerColor = CactusColors.SurfaceVariant,
                            disabledContentColor = CactusColors.OnSurfaceVariant,
                        ),
                        modifier = Modifier
                            .tactileSquish(sendStopInteraction, enableHaptic = canSend)
                            .testTag("send_button"),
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
}

@Composable
private fun ModelSwitcherSheetContent(
    activeModel: ModelVariant,
    modelStorageInfo: List<com.cactus.localchat.model.ModelStorageInfo>,
    onSelectModel: (ModelVariant) -> Unit,
    onOpenModelManager: () -> Unit,
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
            .testTag("model_switcher_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "Switch Local Model",
            style = MaterialTheme.typography.titleMedium,
        )
        listOf(ModelVariant.GEMMA_4_E4B, ModelVariant.GEMMA_4_E2B).forEach { variant ->
            val selected = variant == activeModel
            val installed = modelStorageInfo.firstOrNull { it.variant == variant }?.isInstalled == true
            val cardInteraction = remember { MutableInteractionSource() }
            val shape = RoundedCornerShape(14.dp)
            Surface(
                onClick = { onSelectModel(variant) },
                interactionSource = cardInteraction,
                shape = shape,
                color = if (selected) CactusColors.SurfaceElevated else CactusColors.SurfaceVariant,
                modifier = Modifier
                    .fillMaxWidth()
                    .tactileSquish(cardInteraction)
                    .specularCardBorder(shape, topHighlightAlpha = if (selected) 0.16f else 0.08f)
                    .testTag("switcher_option_${variant.name}"),
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 14.dp, vertical = 12.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Column(
                        modifier = Modifier.weight(1f),
                        verticalArrangement = Arrangement.spacedBy(3.dp),
                    ) {
                        Text(
                            text = "${variant.displayName} (${variant.pillLabel})",
                            style = MaterialTheme.typography.titleSmall,
                        )
                        Text(
                            text = if (installed) "Weights ready locally" else "Download or import in Model Manager",
                            style = MaterialTheme.typography.bodySmall,
                        )
                    }
                    if (selected) {
                        Icon(
                            imageVector = Icons.Outlined.Check,
                            contentDescription = "Active",
                            tint = CactusColors.Primary,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }
            }
        }
        OutlinedButton(
            onClick = onOpenModelManager,
            modifier = Modifier.fillMaxWidth(),
        ) {
            Text("Manage Downloads & Quantized Weights")
        }
    }
}

@Composable
private fun SystemPromptSheetContent(
    currentPrompt: String,
    onSavePrompt: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    var draftPrompt by remember(currentPrompt) { mutableStateOf(currentPrompt) }
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
            .testTag("system_prompt_sheet"),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Text(
            text = "System Prompt",
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = "Custom instructions prepended locally to every conversation turn.",
            style = MaterialTheme.typography.bodySmall,
        )
        OutlinedTextField(
            value = draftPrompt,
            onValueChange = { draftPrompt = it },
            placeholder = {
                Text("e.g., Answer concisely with bullet points and exact code.")
            },
            minLines = 3,
            maxLines = 6,
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = CactusColors.SurfaceVariant,
                unfocusedContainerColor = CactusColors.SurfaceVariant,
                focusedBorderColor = CactusColors.Outline,
                unfocusedBorderColor = CactusColors.Outline,
                focusedTextColor = CactusColors.OnBackground,
                unfocusedTextColor = CactusColors.OnBackground,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag("system_prompt_input"),
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            OutlinedButton(
                onClick = { onSavePrompt("") },
                modifier = Modifier.weight(1f),
            ) {
                Text("Clear")
            }
            Button(
                onClick = { onSavePrompt(draftPrompt.trim()) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = CactusColors.PrimaryContainer,
                    contentColor = CactusColors.Primary,
                ),
                modifier = Modifier
                    .weight(1f)
                    .testTag("save_system_prompt_button"),
            ) {
                Text("Apply Prompt")
            }
        }
    }
}

@Composable
private fun HardwareTelemetrySheetContent(
    uiState: ChatUiState,
    onUpdateCpuThreads: (Int) -> Unit,
) {
    val thermal = uiState.thermalState
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
            .testTag("hardware_telemetry_sheet"),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "Local Compute Telemetry",
            style = MaterialTheme.typography.titleMedium,
        )
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TelemetryStatTile(
                label = "Decode Speed",
                value = if (uiState.tokensPerSec > 0f) {
                    String.format(Locale.US, "%.1f tok/s", uiState.tokensPerSec)
                } else {
                    "— tok/s"
                },
                modifier = Modifier.weight(1f),
            )
            TelemetryStatTile(
                label = "TTFT",
                value = uiState.ttftMs?.let { "${it} ms" } ?: "— ms",
                modifier = Modifier.weight(1f),
            )
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            TelemetryStatTile(
                label = "Battery Temp",
                value = "${thermal.batteryTempC.toInt()}°C",
                modifier = Modifier.weight(1f),
            )
            TelemetryStatTile(
                label = "Active RAM",
                value = String.format(Locale.US, "%.1f GB", thermal.ramUsedGb),
                modifier = Modifier.weight(1f),
            )
        }
        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
            val activeThreads = thermal.effectiveThreads(uiState.config.cpuThreads)
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                Text(
                    text = "Inference CPU Threads",
                    style = MaterialTheme.typography.bodyMedium,
                )
                OdometerText(
                    text = "$activeThreads / ${uiState.config.cpuThreads}",
                    style = MaterialTheme.typography.labelLarge,
                )
            }
            Slider(
                value = uiState.config.cpuThreads.toFloat(),
                onValueChange = { onUpdateCpuThreads(it.roundToInt()) },
                valueRange = 1f..8f,
                steps = 6,
                colors = SliderDefaults.colors(
                    thumbColor = CactusColors.Primary,
                    activeTrackColor = CactusColors.Primary,
                    inactiveTrackColor = CactusColors.SurfaceElevated,
                ),
            )
        }
    }
}

@Composable
private fun TelemetryStatTile(
    label: String,
    value: String,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(12.dp)
    Surface(
        shape = shape,
        color = CactusColors.SurfaceVariant,
        modifier = modifier.specularCardBorder(shape),
    ) {
        Column(
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 10.dp),
            verticalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.labelSmall,
            )
            OdometerText(
                text = value,
                style = MaterialTheme.typography.titleSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    color = CactusColors.OnBackground,
                ),
            )
        }
    }
}
