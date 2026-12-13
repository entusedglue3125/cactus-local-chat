package com.cactus.localchat.ui

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.outlined.ArrowBack
import androidx.compose.material.icons.outlined.CheckCircle
import androidx.compose.material.icons.outlined.Close
import androidx.compose.material.icons.outlined.CloudDownload
import androidx.compose.material.icons.outlined.DeleteOutline
import androidx.compose.material.icons.outlined.FileOpen
import androidx.compose.material.icons.outlined.FolderOpen
import androidx.compose.material.icons.outlined.Refresh
import androidx.compose.material.icons.outlined.SystemUpdate
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.cactus.localchat.data.ModelDownloader
import com.cactus.localchat.model.AppUpdateState
import com.cactus.localchat.model.AppUpdateStatus
import com.cactus.localchat.model.AutoUpdateConfig
import com.cactus.localchat.model.AutoUpdateState
import com.cactus.localchat.model.AutoUpdateStatus
import com.cactus.localchat.model.ModelDownloadProgress
import com.cactus.localchat.model.ModelDownloadStatus
import com.cactus.localchat.model.ModelStorageInfo
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.ui.components.specularCardBorder
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.theme.CactusColors
import com.cactus.localchat.ui.theme.CactusMotion
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ModelManagerScreen(
    uiState: ChatUiState,
    onNavigateBack: () -> Unit,
    onImportModel: (ModelVariant) -> Unit,
    onSelectModel: (ModelVariant) -> Unit,
    onUpdateTemperature: (Float) -> Unit,
    onUpdateContextWindow: (Int) -> Unit,
    onUpdateCpuThreads: (Int) -> Unit,
    onSetAutoUnloadOnBackground: (Boolean) -> Unit,
    onSetThermalAutoThrottling: (Boolean) -> Unit,
    onSelectWatchFolder: () -> Unit = {},
    onClearWatchFolder: () -> Unit = {},
    onSetAutoUpdateEnabled: (Boolean) -> Unit = {},
    onSetPeriodicAutoUpdateEnabled: (Boolean) -> Unit = {},
    onCheckForUpdatesNow: () -> Unit = {},
    onStartModelDownload: (ModelVariant, String, String?) -> Unit = { _, _, _ -> },
    onPauseModelDownload: (ModelVariant) -> Unit = {},
    onResumeModelDownload: (ModelVariant) -> Unit = {},
    onCancelModelDownload: (ModelVariant) -> Unit = {},
    onDeleteModel: (ModelVariant) -> Unit = {},
    onCheckForAppUpdate: () -> Unit = {},
    onInstallAppUpdate: () -> Unit = {},
    onCancelAppUpdate: () -> Unit = {},
    onClearImportMessage: () -> Unit = {},
    modifier: Modifier = Modifier,
) {
    Scaffold(
        modifier = modifier.fillMaxSize(),
        containerColor = CactusColors.Background,
        contentWindowInsets = WindowInsets.safeDrawing,
        topBar = {
            Column {
                TopAppBar(
                    title = {
                        Text(
                            text = "Model Manager & Settings",
                            style = MaterialTheme.typography.titleLarge,
                        )
                    },
                    navigationIcon = {
                        IconButton(
                            onClick = onNavigateBack,
                            modifier = Modifier.testTag("back_to_chat_button"),
                        ) {
                            Icon(
                                imageVector = Icons.AutoMirrored.Outlined.ArrowBack,
                                contentDescription = "Back to Chat",
                                tint = CactusColors.Primary,
                            )
                        }
                    },
                    colors = TopAppBarDefaults.topAppBarColors(
                        containerColor = CactusColors.Background,
                        titleContentColor = CactusColors.OnBackground,
                    ),
                )
                HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)
            }
        },
    ) { innerPadding ->
        LazyColumn(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding),
            contentPadding = PaddingValues(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            uiState.lastImportMessage?.let { importMessage ->
                item(key = "import_message") {
                    Surface(
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("import_status_banner"),
                        shape = RoundedCornerShape(12.dp),
                        color = CactusColors.SurfaceVariant,
                        border = BorderStroke(1.dp, CactusColors.Outline),
                    ) {
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(horizontal = 12.dp, vertical = 10.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.SpaceBetween,
                        ) {
                            Text(
                                text = importMessage,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    color = CactusColors.OnBackground,
                                ),
                                modifier = Modifier.weight(1f),
                            )
                            IconButton(
                                onClick = onClearImportMessage,
                                modifier = Modifier.size(24.dp),
                            ) {
                                Icon(
                                    imageVector = Icons.Outlined.Close,
                                    contentDescription = "Dismiss import status",
                                    tint = CactusColors.OnSurfaceVariant,
                                    modifier = Modifier.size(16.dp),
                                )
                            }
                        }
                    }
                }
            }

            item(key = "models_header") {
                SectionHeader(
                    title = "Local On-Device Models",
                    subtitle = "Weights are stored inside private internal storage (filesDir/models/) with mmap enabled.",
                )
            }

            items(
                items = ModelVariant.entries,
                key = { it.id },
            ) { variant ->
                val storageInfo = uiState.modelStorageInfo.firstOrNull { it.variant == variant }
                val downloadProgress = uiState.downloadProgress[variant]
                ModelCard(
                    variant = variant,
                    storageInfo = storageInfo,
                    downloadProgress = downloadProgress,
                    isActiveModel = uiState.activeModel == variant,
                    onImportClick = { onImportModel(variant) },
                    onSelectClick = { onSelectModel(variant) },
                    onStartDownload = { url, fileName ->
                        onStartModelDownload(variant, url, fileName)
                    },
                    onPauseDownload = { onPauseModelDownload(variant) },
                    onResumeDownload = { onResumeModelDownload(variant) },
                    onCancelDownload = { onCancelModelDownload(variant) },
                    onDeleteClick = { onDeleteModel(variant) },
                )
            }

            item(key = "inference_header") {
                Spacer(modifier = Modifier.height(4.dp))
                SectionHeader(
                    title = "Inference Parameters",
                    subtitle = "Standard chat caps n_ctx at 2048 tokens; OCR mode allows up to 4096 tokens.",
                )
            }

            item(key = "inference_sliders") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = CactusColors.Surface,
                    border = BorderStroke(1.dp, CactusColors.Outline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(14.dp),
                    ) {
                        SliderParameterRow(
                            label = "Temperature",
                            valueText = String.format(Locale.US, "%.2f", uiState.config.temperature),
                            value = uiState.config.temperature,
                            valueRange = 0.0f..1.0f,
                            steps = 0,
                            onValueChange = onUpdateTemperature,
                            testTag = "slider_temperature",
                        )

                        HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)

                        SliderParameterRow(
                            label = "Context Window",
                            valueText = "${uiState.config.contextWindow} tokens",
                            value = uiState.config.contextWindow.toFloat(),
                            valueRange = 1024f..4096f,
                            steps = 5,
                            onValueChange = { onUpdateContextWindow(it.roundToInt()) },
                            testTag = "slider_context_window",
                        )

                        HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)

                        SliderParameterRow(
                            label = "CPU Threads",
                            valueText = "${uiState.config.cpuThreads} threads",
                            value = uiState.config.cpuThreads.toFloat(),
                            valueRange = 1f..8f,
                            steps = 6,
                            onValueChange = { onUpdateCpuThreads(it.roundToInt().coerceIn(1, 8)) },
                            testTag = "slider_cpu_threads",
                        )
                    }
                }
            }

            item(key = "guardrails_header") {
                Spacer(modifier = Modifier.height(4.dp))
                SectionHeader(
                    title = "Lifecycle & Thermal Guardrails",
                    subtitle = "Protects RAM and battery thermals during extended offline sessions.",
                )
            }

            item(key = "guardrail_toggles") {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = CactusColors.Surface,
                    border = BorderStroke(1.dp, CactusColors.Outline),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(12.dp),
                    ) {
                        ToggleRow(
                            title = "Auto-Unload on Background (60s)",
                            subtitle = "Destroy native LLM and Mirage instances 60 seconds after leaving the app.",
                            checked = uiState.config.autoUnloadOnBackground,
                            onCheckedChange = onSetAutoUnloadOnBackground,
                            testTag = "toggle_auto_unload",
                        )

                        HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)

                        ToggleRow(
                            title = "Thermal Auto-Throttling",
                            subtitle = "Scale threads and pause generation automatically on moderate/severe heat.",
                            checked = uiState.config.thermalAutoThrottling,
                            onCheckedChange = onSetThermalAutoThrottling,
                            testTag = "toggle_thermal_throttling",
                        )
                    }
                }
            }

            item(key = "auto_update_header") {
                Spacer(modifier = Modifier.height(4.dp))
                SectionHeader(
                    title = "Offline Auto-Update",
                    subtitle = "Watch a local SAF folder for newer model weights and SHA-256 manifests. Zero network permissions.",
                )
            }

            item(key = "auto_update_card") {
                OfflineAutoUpdateCard(
                    config = uiState.autoUpdateConfig,
                    state = uiState.autoUpdateState,
                    onSelectWatchFolder = onSelectWatchFolder,
                    onClearWatchFolder = onClearWatchFolder,
                    onSetAutoUpdateEnabled = onSetAutoUpdateEnabled,
                    onSetPeriodicAutoUpdateEnabled = onSetPeriodicAutoUpdateEnabled,
                    onCheckForUpdatesNow = onCheckForUpdatesNow,
                )
            }

            item(key = "app_update_header") {
                Spacer(modifier = Modifier.height(4.dp))
                SectionHeader(
                    title = "App Updates",
                    subtitle = "Check GitHub Releases and install newer APK builds directly inside the app.",
                )
            }

            item(key = "app_update_card") {
                AppSelfUpdateCard(
                    appUpdateState = uiState.appUpdateState,
                    onCheckForAppUpdate = onCheckForAppUpdate,
                    onInstallAppUpdate = onInstallAppUpdate,
                    onCancelAppUpdate = onCancelAppUpdate,
                )
            }
        }
    }
}

@Composable
private fun AppSelfUpdateCard(
    appUpdateState: AppUpdateState,
    onCheckForAppUpdate: () -> Unit,
    onInstallAppUpdate: () -> Unit,
    onCancelAppUpdate: () -> Unit,
) {
    val statusLabel = when (appUpdateState.status) {
        AppUpdateStatus.IDLE -> "Idle"
        AppUpdateStatus.CHECKING -> "Checking"
        AppUpdateStatus.UP_TO_DATE -> "Up to Date"
        AppUpdateStatus.UPDATE_AVAILABLE -> "Update Available"
        AppUpdateStatus.DOWNLOADING -> "Downloading"
        AppUpdateStatus.READY_TO_INSTALL -> "Ready"
        AppUpdateStatus.PERMISSION_REQUIRED -> "Permission Needed"
        AppUpdateStatus.ERROR -> "Error"
    }
    val statusColor = when (appUpdateState.status) {
        AppUpdateStatus.UP_TO_DATE, AppUpdateStatus.READY_TO_INSTALL -> CactusColors.StatusInstalled
        AppUpdateStatus.UPDATE_AVAILABLE, AppUpdateStatus.PERMISSION_REQUIRED -> CactusColors.WarningAmber
        AppUpdateStatus.ERROR -> CactusColors.SevereRed
        else -> CactusColors.OnSurfaceVariant
    }
    val statusContainer = when (appUpdateState.status) {
        AppUpdateStatus.UP_TO_DATE, AppUpdateStatus.READY_TO_INSTALL -> CactusColors.StatusInstalledContainer
        AppUpdateStatus.UPDATE_AVAILABLE, AppUpdateStatus.PERMISSION_REQUIRED -> CactusColors.WarningContainer
        AppUpdateStatus.ERROR -> CactusColors.SevereContainer
        else -> CactusColors.SurfaceVariant
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = CactusColors.Surface,
        border = BorderStroke(1.dp, CactusColors.Outline),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("app_self_update_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Installed: v${appUpdateState.currentVersion}",
                        style = MaterialTheme.typography.titleSmall,
                        modifier = Modifier.testTag("app_current_version"),
                    )
                    appUpdateState.latestVersion?.let { latest ->
                        Text(
                            text = "Latest release: v$latest",
                            style = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                            modifier = Modifier.testTag("app_latest_version"),
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = statusContainer,
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelMedium.copy(color = statusColor),
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag("app_update_status"),
                    )
                }
            }

            appUpdateState.message?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = CactusColors.OnBackground,
                    ),
                    modifier = Modifier.testTag("app_update_message"),
                )
            }

            appUpdateState.releaseNotes?.takeIf { it.isNotBlank() }?.let { notes ->
                Text(
                    text = notes,
                    style = MaterialTheme.typography.bodySmall,
                    maxLines = 3,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            if (appUpdateState.status == AppUpdateStatus.DOWNLOADING) {
                val fraction = appUpdateState.progressFraction
                if (fraction != null) {
                    LinearProgressIndicator(
                        progress = { fraction },
                        color = CactusColors.Primary,
                        trackColor = CactusColors.SurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("app_update_progress"),
                    )
                } else {
                    LinearProgressIndicator(
                        color = CactusColors.Primary,
                        trackColor = CactusColors.SurfaceVariant,
                        modifier = Modifier
                            .fillMaxWidth()
                            .testTag("app_update_progress"),
                    )
                }
                val bytesText = if (appUpdateState.apkSizeBytes > 0L) {
                    "${formatBytes(appUpdateState.bytesDownloaded)} / ${formatBytes(appUpdateState.apkSizeBytes)}"
                } else {
                    "${formatBytes(appUpdateState.bytesDownloaded)} downloaded"
                }
                Text(
                    text = bytesText,
                    style = MaterialTheme.typography.labelSmall.copy(fontFamily = FontFamily.Monospace),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (appUpdateState.status == AppUpdateStatus.DOWNLOADING) {
                    OutlinedButton(
                        onClick = onCancelAppUpdate,
                        modifier = Modifier.testTag("cancel_app_update_button"),
                    ) {
                        Text("Cancel")
                    }
                } else {
                    OutlinedButton(
                        onClick = onCheckForAppUpdate,
                        enabled = appUpdateState.status != AppUpdateStatus.CHECKING,
                        modifier = Modifier.testTag("check_app_update_button"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.Refresh,
                            contentDescription = null,
                            modifier = Modifier.size(16.dp),
                        )
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Check Update")
                    }

                    if (appUpdateState.status == AppUpdateStatus.UPDATE_AVAILABLE ||
                        appUpdateState.status == AppUpdateStatus.READY_TO_INSTALL ||
                        appUpdateState.status == AppUpdateStatus.PERMISSION_REQUIRED
                    ) {
                        Button(
                            onClick = onInstallAppUpdate,
                            colors = ButtonDefaults.buttonColors(
                                containerColor = CactusColors.PrimaryContainer,
                                contentColor = CactusColors.Primary,
                            ),
                            modifier = Modifier.testTag("install_app_update_button"),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.SystemUpdate,
                                contentDescription = null,
                                modifier = Modifier.size(16.dp),
                            )
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                if (appUpdateState.status == AppUpdateStatus.READY_TO_INSTALL ||
                                    appUpdateState.status == AppUpdateStatus.PERMISSION_REQUIRED
                                ) {
                                    "Install Update"
                                } else {
                                    "Download & Install"
                                }
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun OfflineAutoUpdateCard(
    config: AutoUpdateConfig,
    state: AutoUpdateState,
    onSelectWatchFolder: () -> Unit,
    onClearWatchFolder: () -> Unit,
    onSetAutoUpdateEnabled: (Boolean) -> Unit,
    onSetPeriodicAutoUpdateEnabled: (Boolean) -> Unit,
    onCheckForUpdatesNow: () -> Unit,
) {
    val statusLabel = when (state.status) {
        AutoUpdateStatus.IDLE -> "Idle"
        AutoUpdateStatus.CHECKING -> "Checking"
        AutoUpdateStatus.UP_TO_DATE -> "Up to Date"
        AutoUpdateStatus.UPDATED -> "Updated"
        AutoUpdateStatus.SKIPPED_THERMAL -> "Deferred"
        AutoUpdateStatus.ERROR -> "Error"
    }
    val statusColor = when (state.status) {
        AutoUpdateStatus.UPDATED, AutoUpdateStatus.UP_TO_DATE -> CactusColors.StatusInstalled
        AutoUpdateStatus.SKIPPED_THERMAL -> CactusColors.WarningAmber
        AutoUpdateStatus.ERROR -> CactusColors.SevereRed
        else -> CactusColors.OnSurfaceVariant
    }
    val statusContainer = when (state.status) {
        AutoUpdateStatus.UPDATED, AutoUpdateStatus.UP_TO_DATE -> CactusColors.StatusInstalledContainer
        AutoUpdateStatus.SKIPPED_THERMAL -> CactusColors.WarningContainer
        AutoUpdateStatus.ERROR -> CactusColors.SevereContainer
        else -> CactusColors.SurfaceVariant
    }

    Surface(
        shape = RoundedCornerShape(14.dp),
        color = CactusColors.Surface,
        border = BorderStroke(1.dp, CactusColors.Outline),
        modifier = Modifier
            .fillMaxWidth()
            .testTag("offline_auto_update_card"),
    ) {
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = "Watch Folder",
                        style = MaterialTheme.typography.titleSmall,
                    )
                    Text(
                        text = config.watchFolderLabel ?: "No local folder selected",
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.testTag("watch_folder_label"),
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = statusContainer,
                    border = BorderStroke(1.dp, statusColor.copy(alpha = 0.45f)),
                ) {
                    Text(
                        text = statusLabel,
                        style = MaterialTheme.typography.labelMedium.copy(color = statusColor),
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag("auto_update_status"),
                    )
                }
            }

            state.message?.let { msg ->
                Text(
                    text = msg,
                    style = MaterialTheme.typography.bodySmall.copy(
                        color = CactusColors.OnBackground,
                    ),
                    modifier = Modifier.testTag("auto_update_message"),
                )
            }

            state.lastCheckedAtMs?.let { ts ->
                val formatted = SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US).format(Date(ts))
                Text(
                    text = "Last checked: $formatted",
                    style = MaterialTheme.typography.labelSmall.copy(
                        fontFamily = FontFamily.Monospace,
                        color = CactusColors.OnSurfaceVariant,
                    ),
                )
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (!config.watchFolderUri.isNullOrBlank()) {
                    OutlinedButton(
                        onClick = onClearWatchFolder,
                        modifier = Modifier.testTag("clear_watch_folder_button"),
                    ) {
                        Text("Clear")
                    }
                }
                OutlinedButton(
                    onClick = onSelectWatchFolder,
                    modifier = Modifier.testTag("select_watch_folder_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.FolderOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Select Folder")
                }
                Button(
                    onClick = onCheckForUpdatesNow,
                    enabled = state.status != AutoUpdateStatus.CHECKING,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CactusColors.PrimaryContainer,
                        contentColor = CactusColors.Primary,
                    ),
                    modifier = Modifier.testTag("check_updates_now_button"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.Refresh,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Check Now")
                }
            }

            HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)

            ToggleRow(
                title = "Auto-Update on Launch & Settings",
                subtitle = "Scan the selected local folder automatically when opening the app or Model Manager.",
                checked = config.enabled,
                onCheckedChange = onSetAutoUpdateEnabled,
                testTag = "toggle_auto_update",
            )

            HorizontalDivider(color = CactusColors.Outline, thickness = 1.dp)

            ToggleRow(
                title = "Periodic Check (Every ${config.checkIntervalHours}h)",
                subtitle = "Run offline checks in the background while the app is active and thermally cool.",
                checked = config.periodicCheckEnabled,
                onCheckedChange = onSetPeriodicAutoUpdateEnabled,
                testTag = "toggle_periodic_auto_update",
            )
        }
    }
}

@Composable
private fun SectionHeader(
    title: String,
    subtitle: String,
) {
    Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
        Text(
            text = title,
            style = MaterialTheme.typography.titleMedium,
        )
        Text(
            text = subtitle,
            style = MaterialTheme.typography.bodySmall,
        )
    }
}

@Composable
private fun ModelCard(
    variant: ModelVariant,
    storageInfo: ModelStorageInfo?,
    downloadProgress: ModelDownloadProgress?,
    isActiveModel: Boolean,
    onImportClick: () -> Unit,
    onSelectClick: () -> Unit,
    onStartDownload: (url: String, preferredFileName: String?) -> Unit,
    onPauseDownload: () -> Unit,
    onResumeDownload: () -> Unit,
    onCancelDownload: () -> Unit,
    onDeleteClick: () -> Unit,
) {
    val isInstalled = storageInfo?.isInstalled == true
    val pathText = storageInfo?.filePath ?: "filesDir/models/${variant.dirName}"
    val sizeText = if (isInstalled && (storageInfo?.sizeBytes ?: 0L) > 0L) {
        formatBytes(storageInfo?.sizeBytes ?: 0L)
    } else {
        "0 B"
    }
    val sha256Text = storageInfo?.sha256?.takeIf { it.isNotBlank() } ?: "Not verified"
    val presets = ModelDownloader.DEFAULT_PRESETS.filter { it.variant == variant }
    val defaultPreset = presets.firstOrNull()

    var showDownloadPanel by rememberSaveable(variant.id) { mutableStateOf(false) }
    var downloadUrl by rememberSaveable(variant.id) { mutableStateOf(defaultPreset?.url ?: "") }
    var selectedFileName by rememberSaveable(variant.id) { mutableStateOf(defaultPreset?.fileName ?: "") }
    val isDownloading = downloadProgress?.status == ModelDownloadStatus.DOWNLOADING
    val isPaused = downloadProgress?.status == ModelDownloadStatus.PAUSED
    val panelVisible = showDownloadPanel || isDownloading || isPaused || downloadProgress?.status == ModelDownloadStatus.ERROR

    val cardShape = RoundedCornerShape(14.dp)
    Surface(
        shape = cardShape,
        color = CactusColors.Surface,
        modifier = Modifier
            .fillMaxWidth()
            .animateContentSize(animationSpec = CactusMotion.uiSpring())
            .specularCardBorder(
                shape = cardShape,
                topHighlightAlpha = if (isActiveModel) 0.18f else 0.08f,
            ),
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
                Column(modifier = Modifier.weight(1f)) {
                    Text(
                        text = variant.displayName,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Text(
                        text = variant.expectedFilenames.joinToString(" / "),
                        style = MaterialTheme.typography.bodySmall.copy(
                            fontFamily = FontFamily.Monospace,
                        ),
                    )
                }

                Surface(
                    shape = RoundedCornerShape(999.dp),
                    color = if (isInstalled) {
                        CactusColors.StatusInstalledContainer
                    } else {
                        CactusColors.SurfaceVariant
                    },
                    border = BorderStroke(
                        width = 1.dp,
                        color = if (isInstalled) {
                            CactusColors.StatusInstalled.copy(alpha = 0.45f)
                        } else {
                            CactusColors.Outline
                        },
                    ),
                ) {
                    Text(
                        text = if (isInstalled) "Installed" else "Missing",
                        style = MaterialTheme.typography.labelMedium.copy(
                            color = if (isInstalled) {
                                CactusColors.StatusInstalled
                            } else {
                                CactusColors.OnSurfaceVariant
                            },
                        ),
                        modifier = Modifier
                            .padding(horizontal = 10.dp, vertical = 4.dp)
                            .testTag("status_${variant.id}"),
                    )
                }
            }

            Text(
                text = "Path: $pathText",
                style = MaterialTheme.typography.bodySmall.copy(
                    fontFamily = FontFamily.Monospace,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )

            Text(
                text = "Size: $sizeText",
                style = MaterialTheme.typography.bodySmall,
            )

            Text(
                text = "SHA-256: $sha256Text",
                style = MaterialTheme.typography.labelSmall.copy(
                    fontFamily = FontFamily.Monospace,
                    color = CactusColors.OnSurfaceVariant,
                ),
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.testTag("sha256_${variant.id}"),
            )

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                if (isInstalled && !isDownloading) {
                    IconButton(
                        onClick = onDeleteClick,
                        modifier = Modifier
                            .size(36.dp)
                            .testTag("delete_${variant.id}"),
                    ) {
                        Icon(
                            imageVector = Icons.Outlined.DeleteOutline,
                            contentDescription = "Delete ${variant.displayName}",
                            tint = CactusColors.SevereRed,
                            modifier = Modifier.size(18.dp),
                        )
                    }
                }

                if (variant != ModelVariant.MIRAGE) {
                    if (isActiveModel) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(4.dp),
                            modifier = Modifier.padding(end = 4.dp),
                        ) {
                            Icon(
                                imageVector = Icons.Outlined.CheckCircle,
                                contentDescription = null,
                                tint = CactusColors.Primary,
                                modifier = Modifier.size(16.dp),
                            )
                            Text(
                                text = "Active",
                                style = MaterialTheme.typography.labelMedium.copy(
                                    color = CactusColors.Primary,
                                ),
                            )
                        }
                    } else {
                        OutlinedButton(onClick = onSelectClick) {
                            Text("Set Active")
                        }
                    }
                }

                OutlinedButton(
                    onClick = { showDownloadPanel = !showDownloadPanel },
                    modifier = Modifier.testTag("download_${variant.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.CloudDownload,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Download")
                }

                Button(
                    onClick = onImportClick,
                    colors = ButtonDefaults.buttonColors(
                        containerColor = CactusColors.PrimaryContainer,
                        contentColor = CactusColors.Primary,
                    ),
                    modifier = Modifier.testTag("import_${variant.id}"),
                ) {
                    Icon(
                        imageVector = Icons.Outlined.FileOpen,
                        contentDescription = null,
                        modifier = Modifier.size(16.dp),
                    )
                    Spacer(modifier = Modifier.width(6.dp))
                    Text("Import")
                }
            }

            AnimatedVisibility(visible = panelVisible) {
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = CactusColors.SurfaceVariant,
                    border = BorderStroke(1.dp, CactusColors.Outline),
                    modifier = Modifier
                        .fillMaxWidth()
                        .testTag("download_panel_${variant.id}"),
                ) {
                    Column(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(12.dp),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        Text(
                            text = "Direct HTTPS Download",
                            style = MaterialTheme.typography.titleSmall,
                        )

                        if (presets.isNotEmpty()) {
                            Row(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .horizontalScroll(rememberScrollState()),
                                horizontalArrangement = Arrangement.spacedBy(6.dp),
                            ) {
                                presets.forEach { preset ->
                                    val isSelected = downloadUrl == preset.url
                                    FilterChip(
                                        selected = isSelected,
                                        onClick = {
                                            downloadUrl = preset.url
                                            selectedFileName = preset.fileName
                                        },
                                        label = {
                                            Text(
                                                text = "${preset.label} • ${preset.approxSizeLabel}",
                                                style = MaterialTheme.typography.labelSmall,
                                            )
                                        },
                                        colors = FilterChipDefaults.filterChipColors(
                                            containerColor = CactusColors.Surface,
                                            labelColor = CactusColors.OnSurfaceVariant,
                                            selectedContainerColor = CactusColors.PrimaryContainer,
                                            selectedLabelColor = CactusColors.Primary,
                                        ),
                                        border = FilterChipDefaults.filterChipBorder(
                                            enabled = true,
                                            selected = isSelected,
                                            borderColor = CactusColors.Outline,
                                            selectedBorderColor = CactusColors.Primary.copy(alpha = 0.5f),
                                        ),
                                    )
                                }
                            }
                        }

                        OutlinedTextField(
                            value = downloadUrl,
                            onValueChange = { next ->
                                downloadUrl = next
                                selectedFileName = ""
                            },
                            enabled = !isDownloading && !isPaused,
                            label = { Text("HTTPS Model URL") },
                            singleLine = true,
                            textStyle = MaterialTheme.typography.bodySmall.copy(
                                fontFamily = FontFamily.Monospace,
                            ),
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedContainerColor = CactusColors.Surface,
                                unfocusedContainerColor = CactusColors.Surface,
                                focusedBorderColor = CactusColors.Primary,
                                unfocusedBorderColor = CactusColors.Outline,
                                focusedTextColor = CactusColors.OnBackground,
                                unfocusedTextColor = CactusColors.OnBackground,
                            ),
                            modifier = Modifier
                                .fillMaxWidth()
                                .testTag("download_url_input_${variant.id}"),
                        )

                        if (isDownloading || isPaused) {
                            val fraction = downloadProgress?.progressFraction
                            if (fraction != null) {
                                LinearProgressIndicator(
                                    progress = { fraction },
                                    color = if (isPaused) CactusColors.WarningAmber else CactusColors.Primary,
                                    trackColor = CactusColors.Surface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("download_progress_${variant.id}"),
                                )
                            } else {
                                LinearProgressIndicator(
                                    color = if (isPaused) CactusColors.WarningAmber else CactusColors.Primary,
                                    trackColor = CactusColors.Surface,
                                    modifier = Modifier
                                        .fillMaxWidth()
                                        .testTag("download_progress_${variant.id}"),
                                )
                            }

                            val progressLabel = if ((downloadProgress?.totalBytes ?: -1L) > 0L) {
                                val pct = ((downloadProgress!!.progressFraction ?: 0f) * 100f).roundToInt()
                                "${formatBytes(downloadProgress.bytesDownloaded)} / ${formatBytes(downloadProgress.totalBytes)} ($pct%)"
                            } else {
                                "${formatBytes(downloadProgress?.bytesDownloaded ?: 0L)} downloaded"
                            }
                            Text(
                                text = progressLabel,
                                style = MaterialTheme.typography.labelSmall.copy(
                                    fontFamily = FontFamily.Monospace,
                                ),
                                modifier = Modifier.testTag("download_bytes_${variant.id}"),
                            )
                            Text(
                                text = if (isPaused) {
                                    "Paused — partial file saved for resume"
                                } else {
                                    "Background download active — safe to switch apps or lock screen"
                                },
                                style = MaterialTheme.typography.labelSmall.copy(
                                    color = if (isPaused) CactusColors.WarningAmber else CactusColors.OnSurfaceVariant,
                                ),
                                modifier = Modifier.testTag("download_bg_hint_${variant.id}"),
                            )
                        }

                        if (downloadProgress?.status == ModelDownloadStatus.ERROR && !downloadProgress.errorMessage.isNullOrBlank()) {
                            Text(
                                text = downloadProgress.errorMessage,
                                style = MaterialTheme.typography.bodySmall.copy(
                                    color = CactusColors.SevereRed,
                                ),
                                modifier = Modifier.testTag("download_error_${variant.id}"),
                            )
                        }

                        Row(
                            modifier = Modifier.fillMaxWidth(),
                            horizontalArrangement = Arrangement.spacedBy(8.dp, Alignment.End),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            when {
                                isDownloading -> {
                                    OutlinedButton(
                                        onClick = onPauseDownload,
                                        modifier = Modifier.testTag("pause_download_${variant.id}"),
                                    ) {
                                        Text("Pause")
                                    }
                                    OutlinedButton(
                                        onClick = onCancelDownload,
                                        modifier = Modifier.testTag("cancel_download_${variant.id}"),
                                    ) {
                                        Text("Cancel")
                                    }
                                }
                                isPaused -> {
                                    OutlinedButton(
                                        onClick = onCancelDownload,
                                        modifier = Modifier.testTag("cancel_download_${variant.id}"),
                                    ) {
                                        Text("Cancel")
                                    }
                                    Button(
                                        onClick = onResumeDownload,
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = CactusColors.PrimaryContainer,
                                            contentColor = CactusColors.Primary,
                                        ),
                                        modifier = Modifier.testTag("resume_download_${variant.id}"),
                                    ) {
                                        Text("Resume")
                                    }
                                }
                                else -> {
                                    val canResumePartial = (downloadProgress?.bytesDownloaded ?: 0L) > 0L &&
                                        !downloadProgress?.downloadUrl.isNullOrBlank()
                                    Button(
                                        onClick = {
                                            onStartDownload(
                                                downloadUrl.trim(),
                                                selectedFileName.takeIf { it.isNotBlank() }
                                            )
                                        },
                                        enabled = downloadUrl.isNotBlank(),
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = CactusColors.PrimaryContainer,
                                            contentColor = CactusColors.Primary,
                                        ),
                                        modifier = Modifier.testTag("start_download_${variant.id}"),
                                    ) {
                                        Text(if (canResumePartial && downloadProgress?.status == ModelDownloadStatus.ERROR) "Resume Download" else "Start Download")
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun SliderParameterRow(
    label: String,
    valueText: String,
    value: Float,
    valueRange: ClosedFloatingPointRange<Float>,
    steps: Int,
    onValueChange: (Float) -> Unit,
    testTag: String,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(
                text = label,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = valueText,
                style = MaterialTheme.typography.labelLarge.copy(
                    fontFamily = FontFamily.Monospace,
                ),
            )
        }
        Slider(
            value = value.coerceIn(valueRange.start, valueRange.endInclusive),
            onValueChange = onValueChange,
            valueRange = valueRange,
            steps = steps,
            colors = SliderDefaults.colors(
                thumbColor = CactusColors.Primary,
                activeTrackColor = CactusColors.Primary,
                inactiveTrackColor = CactusColors.SurfaceVariant,
            ),
            modifier = Modifier
                .fillMaxWidth()
                .testTag(testTag),
        )
    }
}

@Composable
private fun ToggleRow(
    title: String,
    subtitle: String,
    checked: Boolean,
    onCheckedChange: (Boolean) -> Unit,
    testTag: String,
) {
    Row(
        modifier = Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Column(
            modifier = Modifier.weight(1f),
            verticalArrangement = Arrangement.spacedBy(2.dp),
        ) {
            Text(
                text = title,
                style = MaterialTheme.typography.titleSmall,
            )
            Text(
                text = subtitle,
                style = MaterialTheme.typography.bodySmall,
            )
        }
        Switch(
            checked = checked,
            onCheckedChange = onCheckedChange,
            colors = SwitchDefaults.colors(
                checkedThumbColor = CactusColors.OnPrimary,
                checkedTrackColor = CactusColors.Primary,
                uncheckedThumbColor = CactusColors.OnSurfaceVariant,
                uncheckedTrackColor = CactusColors.SurfaceVariant,
                uncheckedBorderColor = CactusColors.Outline,
            ),
            modifier = Modifier.testTag(testTag),
        )
    }
}

private fun formatBytes(bytes: Long): String {
    if (bytes <= 0L) return "0 B"
    val kb = 1024.0
    val mb = kb * 1024.0
    val gb = mb * 1024.0
    return when {
        bytes >= gb -> String.format(Locale.US, "%.2f GB", bytes / gb)
        bytes >= mb -> String.format(Locale.US, "%.1f MB", bytes / mb)
        bytes >= kb -> String.format(Locale.US, "%.1f KB", bytes / kb)
        else -> "$bytes B"
    }
}
