package com.cactus.localchat.model

import android.os.PowerManager

enum class ModelVariant(
    val id: String,
    val dirName: String,
    val displayName: String,
    val pillLabel: String,
    val expectedFilenames: List<String>
) {
    GEMMA_4_E4B(
        id = "gemma-4-e4b",
        dirName = "gemma-4-e4b",
        displayName = "Gemma 4 E4B",
        pillLabel = "Quality: E4B",
        expectedFilenames = listOf("gemma-4-e4b.cact", "gemma-4-e4b.gguf")
    ),
    GEMMA_4_E2B(
        id = "gemma-4-e2b",
        dirName = "gemma-4-e2b",
        displayName = "Gemma 4 E2B",
        pillLabel = "Eco: E2B",
        expectedFilenames = listOf("gemma-4-e2b.cact", "gemma-4-e2b.gguf")
    ),
    MIRAGE(
        id = "mirage",
        dirName = "mirage",
        displayName = "Cactus Mirage",
        pillLabel = "Mirage OCR",
        expectedFilenames = listOf("mirage.cact", "mirage.safetensors")
    )
}

data class InferenceConfig(
    val temperature: Float = 0.7f,
    val contextWindow: Int = 2048,
    val cpuThreads: Int = 4,
    val autoUnloadOnBackground: Boolean = true,
    val thermalAutoThrottling: Boolean = true
)

data class ModelStorageInfo(
    val variant: ModelVariant,
    val isInstalled: Boolean,
    val fileName: String?,
    val filePath: String?,
    val sizeBytes: Long,
    val sha256: String?
)

sealed interface ModelImportResult {
    data class Success(val info: ModelStorageInfo) : ModelImportResult
    data class Failure(val reason: String) : ModelImportResult
}

sealed interface ModelLoadResult {
    data class Success(
        val variant: ModelVariant,
        val modelPath: String,
        val nCtx: Int,
        val threadsUsed: Int,
        val mmapEnabled: Boolean
    ) : ModelLoadResult

    data class MissingModel(
        val variant: ModelVariant,
        val expectedDir: String
    ) : ModelLoadResult

    data class NativeUnavailable(
        val reason: String
    ) : ModelLoadResult

    data class Error(
        val message: String
    ) : ModelLoadResult
}

data class OcrBoundingBox(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float
)

data class OcrTextBlock(
    val text: String,
    val confidence: Float,
    val boundingBox: OcrBoundingBox?
)

data class MirageOcrResult(
    val sceneDescription: String,
    val objects: List<String>,
    val textBlocks: List<OcrTextBlock>,
    val rawJson: String
)

enum class ThermalThrottleLevel {
    NONE,
    MODERATE,
    SEVERE
}

data class ThermalBatteryState(
    val thermalStatus: Int = PowerManager.THERMAL_STATUS_NONE,
    val batteryTempC: Float = 30.0f,
    val isCharging: Boolean = false,
    val ramUsedGb: Float = 0.0f,
    val autoThrottlingEnabled: Boolean = true,
    val throttleLevel: ThermalThrottleLevel = ThermalThrottleLevel.NONE,
    val isFastChargingHot: Boolean = false,
    val interTokenDelayMs: Long = 0L,
    val shouldPauseGeneration: Boolean = false,
    val shouldUnloadModels: Boolean = false,
    val statusBannerMessage: String? = null,
    val warningBadgeText: String? = null
) {
    fun effectiveThreads(requestedThreads: Int): Int {
        val bounded = requestedThreads.coerceAtLeast(1)
        if (!autoThrottlingEnabled) return bounded
        return if (throttleLevel != ThermalThrottleLevel.NONE || isFastChargingHot) {
            minOf(bounded, 2)
        } else {
            bounded
        }
    }
}

enum class MessageRole {
    USER,
    ASSISTANT,
    SYSTEM
}

data class ChatMessage(
    val id: String,
    val role: MessageRole,
    val content: String,
    val imagePath: String? = null,
    val mirageOcrResult: MirageOcrResult? = null,
    val usedDeepDocumentOcr: Boolean = false,
    val modelLabel: String? = null,
    val isStreaming: Boolean = false,
    val pausedReason: String? = null,
    val timestampMs: Long = System.currentTimeMillis()
)

data class MissingModelError(
    val variant: ModelVariant,
    val expectedDir: String,
    val message: String
)

data class AutoUpdateConfig(
    val enabled: Boolean = true,
    val periodicCheckEnabled: Boolean = true,
    val watchFolderUri: String? = null,
    val watchFolderLabel: String? = null,
    val checkIntervalHours: Int = 6
)

enum class AutoUpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATED,
    SKIPPED_THERMAL,
    ERROR
}

data class AutoUpdateState(
    val status: AutoUpdateStatus = AutoUpdateStatus.IDLE,
    val lastCheckedAtMs: Long? = null,
    val updatedVariants: List<ModelVariant> = emptyList(),
    val message: String? = null
)

data class ModelDownloadPreset(
    val variant: ModelVariant,
    val label: String,
    val fileName: String,
    val url: String,
    val approxSizeLabel: String
)

enum class ModelDownloadStatus {
    IDLE,
    DOWNLOADING,
    PAUSED,
    COMPLETED,
    CANCELLED,
    ERROR
}

data class ModelDownloadProgress(
    val variant: ModelVariant,
    val status: ModelDownloadStatus = ModelDownloadStatus.IDLE,
    val fileName: String? = null,
    val downloadUrl: String? = null,
    val bytesDownloaded: Long = 0L,
    val totalBytes: Long = -1L,
    val errorMessage: String? = null
) {
    val progressFraction: Float?
        get() = if (totalBytes > 0L) {
            (bytesDownloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}

enum class AppUpdateStatus {
    IDLE,
    CHECKING,
    UP_TO_DATE,
    UPDATE_AVAILABLE,
    DOWNLOADING,
    READY_TO_INSTALL,
    PERMISSION_REQUIRED,
    ERROR
}

data class AppUpdateState(
    val currentVersion: String = "1.0.4",
    val status: AppUpdateStatus = AppUpdateStatus.IDLE,
    val latestVersion: String? = null,
    val apkName: String? = null,
    val apkDownloadUrl: String? = null,
    val apkSizeBytes: Long = -1L,
    val bytesDownloaded: Long = 0L,
    val downloadedApkPath: String? = null,
    val releaseNotes: String? = null,
    val message: String? = null
) {
    val progressFraction: Float?
        get() = if (apkSizeBytes > 0L) {
            (bytesDownloaded.toFloat() / apkSizeBytes.toFloat()).coerceIn(0f, 1f)
        } else {
            null
        }
}
