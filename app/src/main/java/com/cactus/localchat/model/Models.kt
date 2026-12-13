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

enum class MirageTaskMode(
    val sectionKey: String,
    val shortLabel: String,
    val title: String,
    val summary: String,
) {
    SCENE_DESCRIPTION(
        sectionKey = "scene",
        shortLabel = "Scene",
        title = "Scene Description",
        summary = "Place, lighting, surfaces & context (7 languages)",
    ),
    OBJECT_DETECTION(
        sectionKey = "objects",
        shortLabel = "Objects",
        title = "Open-Vocab Objects",
        summary = "Attributes, 0-1000 boxes, scores & entity IDs",
    ),
    IMAGE_SEGMENTATION(
        sectionKey = "mask",
        shortLabel = "Segment",
        title = "Image Segmentation",
        summary = "Outlines/polygons, largest, merged or bitmap masks",
    ),
    OCR_TEXT(
        sectionKey = "regions",
        shortLabel = "OCR Text",
        title = "OCR Text Reading",
        summary = "Detects text regions with scores & reads visible text",
    ),
    SPATIAL_RELATIONS(
        sectionKey = "relations",
        shortLabel = "Relations",
        title = "Spatial Relations & Events",
        summary = "Relations, actions & short reasoning trace",
    ),
    STRUCTURED_FORM(
        sectionKey = "form",
        shortLabel = "Form Fill",
        title = "Structured Decisions & Form",
        summary = "Label choice, range count, text field or box link",
    );
}

enum class MirageLanguage(
    val code: String,
    val badge: String,
    val displayName: String,
) {
    ENGLISH("en", "EN", "English"),
    GERMAN("de", "DE", "German"),
    FRENCH("fr", "FR", "French"),
    SPANISH("es", "ES", "Spanish"),
    ITALIAN("it", "IT", "Italian"),
    DUTCH("nl", "NL", "Dutch"),
    POLISH("pl", "PL", "Polish"),
}

enum class MirageMaskFormat(
    val wireValue: String,
    val label: String,
) {
    POLYGONS("polygons", "Polygons"),
    LARGEST("largest", "Largest"),
    MERGED("merged", "Merged"),
    BITMAP("bitmap", "Bitmap"),
}

enum class MirageFormPreset(
    val label: String,
    val schemaJson: String,
) {
    SCENE_CHECKLIST(
        label = "Scene Check",
        schemaJson = """{"setting":{"type":"string","enum":["indoor","outdoor"]},"object_count":{"type":"integer","minimum":0,"maximum":20},"note":{"type":"string","maxLength":64}}""",
    ),
    DOCUMENT_FORM(
        label = "Document",
        schemaJson = """{"doc_type":{"type":"string","enum":["receipt","invoice","id","label","note","other"]},"line_items":{"type":"integer","minimum":0,"maximum":50},"headline":{"type":"string","maxLength":48}}""",
    ),
    OBJECT_BOX_LINK(
        label = "Object Box",
        schemaJson = """{"primary_object":{"type":"string","enum":["person","device","document","cup","vehicle","other"]},"primary_box":{"type":"array","x-source":"primary_object"},"count":{"type":"integer","minimum":0,"maximum":15}}""",
    ),
}

data class MirageTaskConfig(
    val selectedTasks: Set<MirageTaskMode> = setOf(
        MirageTaskMode.SCENE_DESCRIPTION,
        MirageTaskMode.OBJECT_DETECTION,
        MirageTaskMode.OCR_TEXT,
    ),
    val language: MirageLanguage = MirageLanguage.ENGLISH,
    val maskFormat: MirageMaskFormat = MirageMaskFormat.POLYGONS,
    val detectionKeywords: String = "",
    val formSchemaJson: String = MirageFormPreset.SCENE_CHECKLIST.schemaJson,
) {
    fun buildCactusOptionsJson(): String {
        val activeTasks = selectedTasks.ifEmpty { setOf(MirageTaskMode.SCENE_DESCRIPTION) }
        val root = org.json.JSONObject()
        val sections = org.json.JSONArray()

        if (MirageTaskMode.SCENE_DESCRIPTION in activeTasks) {
            sections.put("scene")
        }
        if (MirageTaskMode.OBJECT_DETECTION in activeTasks || MirageTaskMode.IMAGE_SEGMENTATION in activeTasks) {
            sections.put("objects")
            root.put("conf", 0.25)
            root.put("max_objects", 32)
        }
        if (MirageTaskMode.OCR_TEXT in activeTasks) {
            sections.put("regions")
            root.put("dense_text", true)
            root.put("text_conf", 0.2)
            root.put("max_text_lines", 64)
        }
        if (MirageTaskMode.SPATIAL_RELATIONS in activeTasks) {
            sections.put("relations")
            sections.put("events")
            sections.put("reasoning")
        }
        if (sections.length() > 0) {
            root.put("sections", sections)
        }

        val fields = org.json.JSONArray().apply {
            put("bbox")
            put("score")
            put("position")
            if (MirageTaskMode.IMAGE_SEGMENTATION in activeTasks) {
                put("mask")
            }
        }
        root.put("fields", fields)

        if (MirageTaskMode.IMAGE_SEGMENTATION in activeTasks) {
            root.put("mask_format", maskFormat.wireValue)
        }

        if (MirageTaskMode.STRUCTURED_FORM in activeTasks) {
            val formObj = runCatching { org.json.JSONObject(formSchemaJson.trim()) }.getOrNull()
                ?: org.json.JSONObject(MirageFormPreset.SCENE_CHECKLIST.schemaJson)
            if (formObj.length() > 0) {
                root.put("form", formObj)
            }
        }
        return root.toString()
    }

    fun summaryLabel(): String {
        val tasks = selectedTasks.ifEmpty { setOf(MirageTaskMode.SCENE_DESCRIPTION) }
        return MirageTaskMode.entries
            .filter { it in tasks }
            .joinToString(" + ") { it.shortLabel }
    }
}

data class MiragePoint(
    val x: Float,
    val y: Float,
)

data class MirageRleMask(
    val width: Int,
    val height: Int,
    val counts: List<Int>,
)

data class MirageDetectedObject(
    val id: Int? = null,
    val name: String,
    val description: String = "",
    val confidence: Float = 0f,
    val boundingBox: OcrBoundingBox? = null,
    val position: String? = null,
    val count: Int? = null,
    val hasMask: Boolean = false,
    val polygonCount: Int = 0,
    val maskPolygons: List<List<MiragePoint>> = emptyList(),
    val rleMask: MirageRleMask? = null,
)

data class MirageSpatialRelation(
    val subject: String,
    val predicate: String,
    val objectName: String,
)

data class MirageSceneEvent(
    val actor: String,
    val action: String,
    val target: String,
)

data class MirageFormDecision(
    val field: String,
    val value: String,
    val probability: Float? = null,
)

data class MirageOcrResult(
    val sceneDescription: String,
    val objects: List<String>,
    val textBlocks: List<OcrTextBlock>,
    val rawJson: String,
    val detectedObjects: List<MirageDetectedObject> = emptyList(),
    val relations: List<MirageSpatialRelation> = emptyList(),
    val events: List<MirageSceneEvent> = emptyList(),
    val reasoning: String? = null,
    val formDecisions: List<MirageFormDecision> = emptyList(),
    val maskSummary: String? = null,
    val languageCode: String = "en",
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
    val currentVersion: String = "2.2.0",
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
