package com.cactus.localchat.ui.state

import com.cactus.localchat.model.AppUpdateState
import com.cactus.localchat.model.AutoUpdateConfig
import com.cactus.localchat.model.AutoUpdateState
import com.cactus.localchat.model.ChatMessage
import com.cactus.localchat.model.InferenceConfig
import com.cactus.localchat.model.MirageTaskConfig
import com.cactus.localchat.model.MissingModelError
import com.cactus.localchat.model.ModelDownloadProgress
import com.cactus.localchat.model.ModelStorageInfo
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.model.ThermalBatteryState

data class PendingAttachment(
    val imagePath: String,
    val deepDocumentOcr: Boolean = false,
    val mirageConfig: MirageTaskConfig = MirageTaskConfig(),
)

data class ChatUiState(
    val activeModel: ModelVariant = ModelVariant.GEMMA_4_E4B,
    val messages: List<ChatMessage> = emptyList(),
    val isGenerating: Boolean = false,
    val pendingAttachment: PendingAttachment? = null,
    val thermalState: ThermalBatteryState = ThermalBatteryState(),
    val config: InferenceConfig = InferenceConfig(),
    val modelStorageInfo: List<ModelStorageInfo> = emptyList(),
    val missingModelError: MissingModelError? = null,
    val statusMessage: String? = null,
    val lastImportMessage: String? = null,
    val autoUpdateConfig: AutoUpdateConfig = AutoUpdateConfig(),
    val autoUpdateState: AutoUpdateState = AutoUpdateState(),
    val downloadProgress: Map<ModelVariant, ModelDownloadProgress> = emptyMap(),
    val appUpdateState: AppUpdateState = AppUpdateState(),
    val appUpdateBannerDismissed: Boolean = false,
    val isLoadingModel: Boolean = false,
    val modelLoadLabel: String? = null,
    val modelReadyPulseCount: Int = 0,
    val systemPrompt: String = "",
    val ttftMs: Long? = null,
    val tokensPerSec: Float = 0f,
    val emittedTokenCount: Int = 0,
    val defaultMirageConfig: MirageTaskConfig = MirageTaskConfig(),
    val defaultDeepDocumentOcr: Boolean = false,
)
