package com.cactus.localchat

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.Color as AndroidColor
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.provider.OpenableColumns
import androidx.core.content.ContextCompat
import androidx.activity.ComponentActivity
import androidx.activity.SystemBarStyle
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.ui.ChatScreen
import com.cactus.localchat.ui.ChatViewModel
import com.cactus.localchat.ui.ModelManagerScreen
import com.cactus.localchat.ui.components.CameraCaptureDialog
import com.cactus.localchat.ui.theme.CactusTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File

private enum class AppDestination {
    CHAT,
    MODEL_MANAGER,
}

class MainActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        enableEdgeToEdge(
            statusBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
            navigationBarStyle = SystemBarStyle.dark(AndroidColor.TRANSPARENT),
        )
        super.onCreate(savedInstanceState)

        val container = (application as CactusApplication).container

        setContent {
            CactusTheme {
                val viewModel: ChatViewModel = viewModel(
                    factory = ChatViewModel.factory(
                        repository = container.inferenceRepository,
                        thermalGuard = container.thermalBatteryGuard,
                        autoUpdater = container.localModelAutoUpdater,
                        modelDownloader = container.modelDownloader,
                        appSelfUpdater = container.appSelfUpdater,
                    ),
                )
                CactusLocalChatHost(viewModel = viewModel)
            }
        }
    }
}

@Composable
private fun CactusLocalChatHost(
    viewModel: ChatViewModel,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()

    var currentDestination by rememberSaveable { mutableStateOf(AppDestination.CHAT) }
    var showCameraDialog by remember { mutableStateOf(false) }
    var pendingImportVariant by remember { mutableStateOf<ModelVariant?>(null) }

    LaunchedEffect(Unit) {
        viewModel.onChatSessionOpened()
    }

    BackHandler(enabled = currentDestination == AppDestination.MODEL_MANAGER) {
        currentDestination = AppDestination.CHAT
    }

    val photoPickerLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickVisualMedia(),
    ) { uri: Uri? ->
        if (uri != null) {
            scope.launch {
                val cachedPath = withContext(Dispatchers.IO) {
                    copyUriToCacheFile(context, uri)
                }
                if (cachedPath != null) {
                    viewModel.attachImage(cachedPath)
                }
            }
        }
    }

    val modelDocumentLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument(),
    ) { uri: Uri? ->
        val targetVariant = pendingImportVariant
        pendingImportVariant = null
        if (uri != null && targetVariant != null) {
            val displayName = resolveDisplayName(context, uri)
            viewModel.importModel(
                uri = uri,
                targetVariant = targetVariant,
                displayName = displayName,
            )
        }
    }

    val watchFolderLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocumentTree(),
    ) { uri: Uri? ->
        if (uri != null) {
            viewModel.setWatchFolder(uri)
        }
    }

    val notificationPermissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { _ -> }

    fun ensureNotificationPermissionForBackgroundDownloads() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val granted = ContextCompat.checkSelfPermission(
                context,
                Manifest.permission.POST_NOTIFICATIONS
            ) == PackageManager.PERMISSION_GRANTED
            if (!granted) {
                notificationPermissionLauncher.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
        }
    }

    when (currentDestination) {
        AppDestination.CHAT -> {
            ChatScreen(
                uiState = uiState,
                onToggleModelMode = viewModel::toggleModelMode,
                onOpenModelManager = {
                    viewModel.onModelManagerOpened()
                    currentDestination = AppDestination.MODEL_MANAGER
                },
                onDismissMissingModelError = viewModel::dismissMissingModelError,
                onAttachImageFromCamera = { showCameraDialog = true },
                onAttachImageFromGallery = {
                    photoPickerLauncher.launch(
                        PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly),
                    )
                },
                onToggleDeepDocumentOcr = viewModel::setDeepDocumentOcr,
                onClearAttachment = viewModel::clearAttachment,
                onSendMessage = viewModel::sendMessage,
                onStopGeneration = viewModel::stopGeneration,
                onInstallAppUpdate = {
                    ensureNotificationPermissionForBackgroundDownloads()
                    viewModel.installAppUpdate()
                },
                onDismissAppUpdateBanner = viewModel::dismissAppUpdateBanner,
                onSelectModel = viewModel::selectModelVariant,
                onUpdateSystemPrompt = viewModel::updateSystemPrompt,
                onRegenerateLastResponse = viewModel::regenerateLastResponse,
                onUpdateCpuThreads = viewModel::updateCpuThreads,
                onUpdateMirageConfig = viewModel::updateMirageTaskConfig,
            )
        }

        AppDestination.MODEL_MANAGER -> {
            ModelManagerScreen(
                uiState = uiState,
                onNavigateBack = { currentDestination = AppDestination.CHAT },
                onImportModel = { variant ->
                    pendingImportVariant = variant
                    modelDocumentLauncher.launch(arrayOf("*/*"))
                },
                onSelectModel = viewModel::selectModelVariant,
                onUpdateTemperature = viewModel::updateTemperature,
                onUpdateContextWindow = viewModel::updateContextWindow,
                onUpdateCpuThreads = viewModel::updateCpuThreads,
                onSetAutoUnloadOnBackground = viewModel::setAutoUnloadOnBackground,
                onSetThermalAutoThrottling = viewModel::setThermalAutoThrottling,
                onSelectWatchFolder = { watchFolderLauncher.launch(null) },
                onClearWatchFolder = viewModel::clearWatchFolder,
                onSetAutoUpdateEnabled = viewModel::setAutoUpdateEnabled,
                onSetPeriodicAutoUpdateEnabled = viewModel::setPeriodicAutoUpdateEnabled,
                onCheckForUpdatesNow = viewModel::checkForModelUpdatesNow,
                onStartModelDownload = { variant, url, preferredName ->
                    ensureNotificationPermissionForBackgroundDownloads()
                    viewModel.startModelDownload(variant, url, preferredName)
                },
                onPauseModelDownload = viewModel::pauseModelDownload,
                onResumeModelDownload = { variant ->
                    ensureNotificationPermissionForBackgroundDownloads()
                    viewModel.resumeModelDownload(variant)
                },
                onCancelModelDownload = viewModel::cancelModelDownload,
                onDeleteModel = viewModel::deleteModel,
                onCheckForAppUpdate = { viewModel.checkForAppUpdate(force = true) },
                onInstallAppUpdate = {
                    ensureNotificationPermissionForBackgroundDownloads()
                    viewModel.installAppUpdate()
                },
                onCancelAppUpdate = viewModel::cancelAppUpdateDownload,
                onClearImportMessage = viewModel::clearImportMessage,
            )
        }
    }

    if (showCameraDialog) {
        CameraCaptureDialog(
            mirageConfig = uiState.defaultMirageConfig,
            deepDocumentOcr = uiState.defaultDeepDocumentOcr,
            onUpdateMirageConfig = viewModel::updateMirageTaskConfig,
            onToggleDeepDocumentOcr = viewModel::setDeepDocumentOcr,
            onAnalyzeLiveFrame = viewModel::analyzeLiveCameraFrame,
            onImageCaptured = { imagePath ->
                showCameraDialog = false
                viewModel.attachImage(imagePath)
            },
            onDismiss = { showCameraDialog = false },
        )
    }
}

private fun copyUriToCacheFile(context: Context, uri: Uri): String? {
    return runCatching {
        val capturesDir = File(context.cacheDir, "captures").apply { mkdirs() }
        val extension = resolveDisplayName(context, uri)
            ?.substringAfterLast('.', "")
            ?.takeIf { it.isNotBlank() && it.length <= 5 }
            ?: "jpg"
        val destFile = File(capturesDir, "gallery_${System.currentTimeMillis()}.$extension")
        context.contentResolver.openInputStream(uri)?.use { input ->
            destFile.outputStream().use { output ->
                input.copyTo(output)
            }
        } ?: return null
        if (destFile.length() <= 0L) {
            destFile.delete()
            return null
        }
        destFile.absolutePath
    }.getOrNull()
}

private fun resolveDisplayName(context: Context, uri: Uri): String? {
    return runCatching {
        context.contentResolver.query(
            uri,
            arrayOf(OpenableColumns.DISPLAY_NAME),
            null,
            null,
            null,
        )?.use { cursor ->
            val nameIdx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
            if (nameIdx >= 0 && cursor.moveToFirst()) {
                cursor.getString(nameIdx)
            } else {
                null
            }
        }
    }.getOrNull() ?: uri.lastPathSegment
}
