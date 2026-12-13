package com.cactus.localchat.ui

import android.net.Uri
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.cactus.localchat.data.AppSelfUpdater
import com.cactus.localchat.data.CactusInferenceRepository
import com.cactus.localchat.data.LocalModelAutoUpdater
import com.cactus.localchat.data.MissingModelException
import com.cactus.localchat.data.ModelDownloader
import com.cactus.localchat.data.NativeUnavailableException
import com.cactus.localchat.model.AppUpdateState
import com.cactus.localchat.model.ChatMessage
import com.cactus.localchat.model.MessageRole
import com.cactus.localchat.model.MissingModelError
import com.cactus.localchat.model.ModelDownloadPreset
import com.cactus.localchat.model.ModelImportResult
import com.cactus.localchat.model.ModelLoadResult
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.thermal.ThermalBatteryGuard
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.state.PendingAttachment
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class ChatViewModel(
    private val repository: CactusInferenceRepository,
    private val thermalGuard: ThermalBatteryGuard,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val autoUpdater: LocalModelAutoUpdater? = null,
    private val modelDownloader: ModelDownloader? = null,
    private val appSelfUpdater: AppSelfUpdater? = null
) : ViewModel() {

    private val _uiState = MutableStateFlow(
        ChatUiState(
            thermalState = thermalGuard.state.value,
            autoUpdateConfig = autoUpdater?.config?.value ?: com.cactus.localchat.model.AutoUpdateConfig(),
            autoUpdateState = autoUpdater?.state?.value ?: com.cactus.localchat.model.AutoUpdateState(),
            downloadProgress = modelDownloader?.progress?.value ?: emptyMap(),
            appUpdateState = appSelfUpdater?.state?.value ?: AppUpdateState()
        )
    )
    val uiState: StateFlow<ChatUiState> = _uiState.asStateFlow()

    private var generationJob: Job? = null
    private var activeGenerationId: Long = 0L
    private var wasShouldUnloadModels: Boolean = false

    init {
        observeThermalState()
        observeAutoUpdater()
        observeModelDownloader()
        observeAppSelfUpdater()
        refreshModelStorageInfo()
    }

    private fun observeAppSelfUpdater() {
        val updater = appSelfUpdater ?: return
        viewModelScope.launch {
            updater.state.collect { appUpd ->
                _uiState.update { it.copy(appUpdateState = appUpd) }
            }
        }
    }

    private fun observeModelDownloader() {
        val downloader = modelDownloader ?: return
        viewModelScope.launch {
            downloader.progress.collect { progressMap ->
                _uiState.update { it.copy(downloadProgress = progressMap) }
            }
        }
    }

    private fun observeAutoUpdater() {
        val updater = autoUpdater ?: return
        updater.bindCallbacks(
            isGenerating = { _uiState.value.isGenerating },
            onModelsUpdated = { updatedVariants ->
                val refreshed = withContext(ioDispatcher) {
                    repository.getAllModelStorageInfo()
                }
                _uiState.update { state ->
                    val currentMissing = state.missingModelError
                    state.copy(
                        modelStorageInfo = refreshed,
                        missingModelError = if (currentMissing != null && currentMissing.variant in updatedVariants) {
                            null
                        } else {
                            currentMissing
                        }
                    )
                }
            }
        )
        viewModelScope.launch {
            updater.config.collect { cfg ->
                _uiState.update { it.copy(autoUpdateConfig = cfg) }
            }
        }
        viewModelScope.launch {
            updater.state.collect { updState ->
                _uiState.update { it.copy(autoUpdateState = updState) }
            }
        }
    }

    private fun observeThermalState() {
        viewModelScope.launch {
            thermalGuard.state.collect { thermal ->
                val enteringCooldown = thermal.shouldUnloadModels && !wasShouldUnloadModels
                wasShouldUnloadModels = thermal.shouldUnloadModels

                if (thermal.shouldUnloadModels) {
                    val activeJob = generationJob
                    if (activeJob != null && activeJob.isActive) {
                        generationJob = null
                        activeJob.cancel()
                        repository.cancelActiveGeneration()
                    }
                    _uiState.update { state ->
                        state.copy(
                            thermalState = thermal,
                            isGenerating = false,
                            statusMessage = thermal.statusBannerMessage
                                ?: ThermalBatteryGuard.COOLING_DOWN_BANNER,
                            messages = state.messages.map { msg ->
                                if (msg.isStreaming) {
                                    msg.copy(
                                        isStreaming = false,
                                        pausedReason = ThermalBatteryGuard.COOLING_DOWN_BANNER
                                    )
                                } else {
                                    msg
                                }
                            }
                        )
                    }
                    if (enteringCooldown) {
                        repository.unloadAll()
                    }
                } else {
                    _uiState.update { state ->
                        val nextStatus = if (state.statusMessage == ThermalBatteryGuard.COOLING_DOWN_BANNER) {
                            null
                        } else {
                            state.statusMessage
                        }
                        state.copy(
                            thermalState = thermal,
                            statusMessage = nextStatus
                        )
                    }
                }
            }
        }
    }

    fun onChatSessionOpened() {
        thermalGuard.refreshMemorySnapshot()
        viewModelScope.launch {
            autoUpdater?.checkOnLaunchOrSettings()
        }
        viewModelScope.launch {
            appSelfUpdater?.checkForUpdate(force = false)
        }
        val thermal = thermalGuard.state.value
        if (thermal.shouldPauseGeneration || thermal.shouldUnloadModels) {
            _uiState.update { state ->
                state.copy(
                    thermalState = thermal,
                    statusMessage = thermal.statusBannerMessage ?: ThermalBatteryGuard.COOLING_DOWN_BANNER
                )
            }
            return
        }

        viewModelScope.launch {
            val stateSnapshot = _uiState.value
            val isOcrMode = stateSnapshot.pendingAttachment != null
            val nCtx = effectiveContextLimit(isOcrMode)
            val effectiveThreads = thermal.effectiveThreads(stateSnapshot.config.cpuThreads)

            _uiState.update { state ->
                state.copy(
                    isLoadingModel = true,
                    modelLoadLabel = "Warming ${stateSnapshot.activeModel.displayName} into RAM..."
                )
            }

            val loadResult = withContext(ioDispatcher) {
                repository.ensureLlmLoaded(
                    variant = stateSnapshot.activeModel,
                    nCtx = nCtx,
                    threads = effectiveThreads
                )
            }

            when (loadResult) {
                is ModelLoadResult.MissingModel -> {
                    _uiState.update { state ->
                        state.copy(
                            isLoadingModel = false,
                            modelLoadLabel = null,
                            missingModelError = MissingModelError(
                                variant = loadResult.variant,
                                expectedDir = loadResult.expectedDir,
                                message = "${loadResult.variant.displayName} weights not found in ${loadResult.expectedDir}"
                            )
                        )
                    }
                }
                is ModelLoadResult.NativeUnavailable -> {
                    _uiState.update { state ->
                        state.copy(
                            isLoadingModel = false,
                            modelLoadLabel = null,
                            statusMessage = loadResult.reason
                        )
                    }
                }
                is ModelLoadResult.Error -> {
                    _uiState.update { state ->
                        state.copy(
                            isLoadingModel = false,
                            modelLoadLabel = null,
                            statusMessage = loadResult.message
                        )
                    }
                }
                is ModelLoadResult.Success -> {
                    _uiState.update { state ->
                        state.copy(
                            isLoadingModel = false,
                            modelLoadLabel = null,
                            modelReadyPulseCount = state.modelReadyPulseCount + 1,
                            missingModelError = null,
                            statusMessage = if (state.statusMessage == ThermalBatteryGuard.COOLING_DOWN_BANNER) {
                                state.statusMessage
                            } else {
                                null
                            }
                        )
                    }
                }
            }
        }
    }

    fun toggleModelMode() {
        val nextVariant = if (_uiState.value.activeModel == ModelVariant.GEMMA_4_E4B) {
            ModelVariant.GEMMA_4_E2B
        } else {
            ModelVariant.GEMMA_4_E4B
        }
        selectModelVariant(nextVariant)
    }

    fun selectModelVariant(variant: ModelVariant) {
        if (variant == ModelVariant.MIRAGE) return
        _uiState.update { state ->
            state.copy(
                activeModel = variant,
                missingModelError = state.missingModelError?.takeIf { it.variant == variant }
            )
        }
    }

    fun attachImage(imagePath: String) {
        _uiState.update { state ->
            state.copy(
                pendingAttachment = PendingAttachment(
                    imagePath = imagePath,
                    deepDocumentOcr = state.defaultDeepDocumentOcr,
                    mirageConfig = state.defaultMirageConfig,
                )
            )
        }
    }

    fun clearAttachment() {
        _uiState.update { state ->
            state.copy(pendingAttachment = null)
        }
    }

    fun setDeepDocumentOcr(enabled: Boolean) {
        _uiState.update { state ->
            state.copy(
                defaultDeepDocumentOcr = enabled,
                pendingAttachment = state.pendingAttachment?.copy(deepDocumentOcr = enabled)
            )
        }
    }

    fun updateMirageTaskConfig(config: com.cactus.localchat.model.MirageTaskConfig) {
        _uiState.update { state ->
            state.copy(
                defaultMirageConfig = config,
                pendingAttachment = state.pendingAttachment?.copy(
                    deepDocumentOcr = false,
                    mirageConfig = config,
                )
            )
        }
    }

    suspend fun analyzeLiveCameraFrame(
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        config: com.cactus.localchat.model.MirageTaskConfig
    ): com.cactus.localchat.model.MirageOcrResult? {
        val thermal = thermalGuard.state.value
        if (thermal.shouldPauseGeneration || thermal.shouldUnloadModels) {
            return null
        }
        val stateSnapshot = _uiState.value
        val effectiveThreads = thermal.effectiveThreads(stateSnapshot.config.cpuThreads).coerceAtMost(4)
        val liveTasks = config.selectedTasks.ifEmpty {
            setOf(
                com.cactus.localchat.model.MirageTaskMode.SCENE_DESCRIPTION,
                com.cactus.localchat.model.MirageTaskMode.OBJECT_DETECTION,
                com.cactus.localchat.model.MirageTaskMode.IMAGE_SEGMENTATION,
                com.cactus.localchat.model.MirageTaskMode.OCR_TEXT,
            )
        } + setOf(
            com.cactus.localchat.model.MirageTaskMode.OBJECT_DETECTION,
            com.cactus.localchat.model.MirageTaskMode.IMAGE_SEGMENTATION,
        )
        val liveConfig = config.copy(
            selectedTasks = liveTasks,
            maskFormat = com.cactus.localchat.model.MirageMaskFormat.POLYGONS,
        )
        return repository.analyzeLiveMirageRgb(
            rgbBytes = rgbBytes,
            width = width,
            height = height,
            threads = effectiveThreads,
            taskConfig = liveConfig,
        ).getOrNull()
    }

    fun sendMessage(userText: String) {
        val trimmedText = userText.trim()
        val stateSnapshot = _uiState.value
        val attachment = stateSnapshot.pendingAttachment
        if (trimmedText.isEmpty() && attachment == null) return
        if (stateSnapshot.isGenerating) return

        val thermal = thermalGuard.state.value
        if (thermal.shouldPauseGeneration || thermal.shouldUnloadModels) {
            _uiState.update { state ->
                state.copy(
                    thermalState = thermal,
                    statusMessage = thermal.statusBannerMessage ?: ThermalBatteryGuard.COOLING_DOWN_BANNER
                )
            }
            return
        }

        val useDeepDoc = attachment?.deepDocumentOcr == true
        val userMessageId = UUID.randomUUID().toString()
        val userContent = trimmedText.ifEmpty { "Analyze attached image." }
        val userMessage = ChatMessage(
            id = userMessageId,
            role = MessageRole.USER,
            content = userContent,
            imagePath = attachment?.imagePath,
            usedDeepDocumentOcr = useDeepDoc
        )

        _uiState.update { state ->
            state.copy(
                messages = state.messages + userMessage,
                pendingAttachment = null,
                missingModelError = null,
                statusMessage = null,
                isGenerating = true,
                ttftMs = null,
                tokensPerSec = 0f,
                emittedTokenCount = 0
            )
        }

        launchGenerationTurn(
            userMessageId = userMessageId,
            imagePath = attachment?.imagePath,
            useDeepDoc = useDeepDoc,
            mirageConfig = attachment?.mirageConfig ?: stateSnapshot.defaultMirageConfig,
            existingMirageOcr = null,
            activeModel = stateSnapshot.activeModel,
            temperature = stateSnapshot.config.temperature,
            configuredThreads = stateSnapshot.config.cpuThreads,
            systemPrompt = stateSnapshot.systemPrompt
        )
    }

    fun regenerateLastResponse() {
        val stateSnapshot = _uiState.value
        if (stateSnapshot.isGenerating) return
        val lastUserIndex = stateSnapshot.messages.indexOfLast { it.role == MessageRole.USER }
        if (lastUserIndex < 0) return

        val thermal = thermalGuard.state.value
        if (thermal.shouldPauseGeneration || thermal.shouldUnloadModels) {
            _uiState.update { state ->
                state.copy(
                    thermalState = thermal,
                    statusMessage = thermal.statusBannerMessage ?: ThermalBatteryGuard.COOLING_DOWN_BANNER
                )
            }
            return
        }

        val lastUserMsg = stateSnapshot.messages[lastUserIndex]
        val retainedMessages = stateSnapshot.messages.take(lastUserIndex + 1)
        _uiState.update { state ->
            state.copy(
                messages = retainedMessages,
                missingModelError = null,
                statusMessage = null,
                isGenerating = true,
                ttftMs = null,
                tokensPerSec = 0f,
                emittedTokenCount = 0
            )
        }

        launchGenerationTurn(
            userMessageId = lastUserMsg.id,
            imagePath = lastUserMsg.imagePath,
            useDeepDoc = lastUserMsg.usedDeepDocumentOcr,
            mirageConfig = stateSnapshot.defaultMirageConfig,
            existingMirageOcr = lastUserMsg.mirageOcrResult,
            activeModel = stateSnapshot.activeModel,
            temperature = stateSnapshot.config.temperature,
            configuredThreads = stateSnapshot.config.cpuThreads,
            systemPrompt = stateSnapshot.systemPrompt
        )
    }

    private fun launchGenerationTurn(
        userMessageId: String,
        imagePath: String?,
        useDeepDoc: Boolean,
        mirageConfig: com.cactus.localchat.model.MirageTaskConfig,
        existingMirageOcr: com.cactus.localchat.model.MirageOcrResult?,
        activeModel: ModelVariant,
        temperature: Float,
        configuredThreads: Int,
        systemPrompt: String
    ) {
        val thermal = thermalGuard.state.value
        val isOcrMode = imagePath != null
        val nCtx = effectiveContextLimit(isOcrMode)
        val effectiveThreads = thermal.effectiveThreads(configuredThreads)
        val targetModel = if (useDeepDoc) ModelVariant.GEMMA_4_E4B else activeModel
        val assistantMessageId = UUID.randomUUID().toString()

        val myGenerationId = ++activeGenerationId
        generationJob = viewModelScope.launch {
            val assistantPlaceholder = ChatMessage(
                id = assistantMessageId,
                role = MessageRole.ASSISTANT,
                content = "",
                usedDeepDocumentOcr = useDeepDoc,
                modelLabel = targetModel.displayName,
                isStreaming = true,
                pausedReason = if (imagePath != null && !useDeepDoc && existingMirageOcr == null) {
                    "Mirage analyzing image..."
                } else {
                    null
                }
            )
            var assistantAdded = true
            _uiState.update { state ->
                state.copy(messages = state.messages + assistantPlaceholder)
            }
            var extractedMirageOcr: com.cactus.localchat.model.MirageOcrResult? = existingMirageOcr
            try {
                val ocrContext: String?
                val streamImagePath: String?

                if (imagePath != null && !useDeepDoc) {
                    val parsedOcr = existingMirageOcr ?: withContext(ioDispatcher) {
                        repository.runMirageOcr(imagePath, effectiveThreads, mirageConfig)
                    }.getOrElse { error -> throw error }
                    extractedMirageOcr = parsedOcr
                    _uiState.update { state ->
                        state.copy(
                            messages = state.messages.map { msg ->
                                when (msg.id) {
                                    userMessageId -> msg.copy(mirageOcrResult = parsedOcr)
                                    assistantMessageId -> msg.copy(
                                        pausedReason = "${targetModel.displayName} reading Mirage output..."
                                    )
                                    else -> msg
                                }
                            }
                        )
                    }
                    // Pass compact Mirage summary (scene + objects + text blocks) to Gemma 4 without bbox JSON noise.
                    ocrContext = repository.formatOcrContext(parsedOcr, compact = true)
                    streamImagePath = null
                } else if (imagePath != null) {
                    ocrContext = null
                    streamImagePath = imagePath
                } else {
                    ocrContext = null
                    streamImagePath = null
                }

                val systemTokens = if (systemPrompt.isNotBlank()) estimateMessageTokens(systemPrompt) else 0
                val historyBudget = (nCtx - (ocrContext?.let(::estimateMessageTokens) ?: 0) - systemTokens)
                    .coerceAtLeast(MIN_HISTORY_TOKEN_BUDGET + DEFAULT_RESERVED_RESPONSE_TOKENS)
                val historyForPrompt = trimConversationHistory(
                    messages = _uiState.value.messages.filterNot { it.id == assistantMessageId },
                    maxContextTokens = historyBudget
                )
                val prompt = buildPrompt(
                    trimmedMessages = historyForPrompt,
                    activeTurnId = userMessageId,
                    ocrContext = ocrContext,
                    systemPrompt = systemPrompt
                )

                val contentBuilder = StringBuilder()
                val prefillStartNs = System.nanoTime()
                var firstTokenNs = 0L
                var tokenCount = 0
                repository.generateStream(
                    variant = targetModel,
                    prompt = prompt,
                    imagePath = streamImagePath,
                    nCtx = nCtx,
                    temperature = temperature,
                    threads = effectiveThreads,
                    interTokenDelayMsProvider = { thermalGuard.state.value.interTokenDelayMs }
                ).collect { token ->
                    val nowNs = System.nanoTime()
                    if (tokenCount == 0) {
                        firstTokenNs = nowNs
                    }
                    tokenCount += 1
                    val ttftMs = ((firstTokenNs - prefillStartNs) / 1_000_000L).coerceAtLeast(1L)
                    val elapsedSec = ((nowNs - firstTokenNs) / 1_000_000_000f).coerceAtLeast(0.05f)
                    val liveTokPerSec = if (tokenCount <= 1) {
                        (1000f / ttftMs.coerceAtLeast(20L)).coerceIn(0.5f, 120f)
                    } else {
                        (tokenCount / elapsedSec).coerceIn(0.5f, 120f)
                    }

                    contentBuilder.append(token)
                    val accumulated = contentBuilder.toString()
                    _uiState.update { state ->
                        state.copy(
                            ttftMs = ttftMs,
                            tokensPerSec = liveTokPerSec,
                            emittedTokenCount = tokenCount,
                            messages = state.messages.map { msg ->
                                if (msg.id == assistantMessageId) {
                                    msg.copy(content = accumulated, pausedReason = null)
                                } else {
                                    msg
                                }
                            }
                        )
                    }
                }

                if (activeGenerationId != myGenerationId) return@launch
                val finalGenerated = contentBuilder.toString().trim()
                val emptyFallback = if (finalGenerated.isEmpty() && extractedMirageOcr != null) {
                    formatMirageOnlySummary(
                        ocr = extractedMirageOcr,
                        missingLlm = targetModel,
                        noteOverride = "${targetModel.displayName} returned an empty response; showing Cactus Mirage output above."
                    )
                } else {
                    null
                }
                _uiState.update { state ->
                    state.copy(
                        isGenerating = false,
                        messages = state.messages.map { msg ->
                            if (msg.id == assistantMessageId) {
                                msg.copy(
                                    content = emptyFallback ?: msg.content,
                                    modelLabel = if (emptyFallback != null) ModelVariant.MIRAGE.displayName else msg.modelLabel,
                                    isStreaming = false,
                                    pausedReason = null
                                )
                            } else {
                                msg
                            }
                        }
                    )
                }
                thermalGuard.refreshMemorySnapshot()
            } catch (_: CancellationException) {
                val cooldownActive = thermalGuard.state.value.let {
                    it.shouldPauseGeneration || it.shouldUnloadModels
                }
                val pauseReason = if (cooldownActive) {
                    ThermalBatteryGuard.COOLING_DOWN_BANNER
                } else {
                    null
                }
                _uiState.update { state ->
                    val isCurrent = activeGenerationId == myGenerationId
                    state.copy(
                        isGenerating = if (isCurrent) false else state.isGenerating,
                        messages = state.messages.map { msg ->
                            if (msg.id == assistantMessageId && msg.isStreaming) {
                                msg.copy(
                                    isStreaming = false,
                                    pausedReason = pauseReason ?: msg.pausedReason
                                )
                            } else {
                                msg
                            }
                        }
                    )
                }
            } catch (mme: MissingModelException) {
                val mirageFallback = extractedMirageOcr?.let { ocr ->
                    formatMirageOnlySummary(ocr, mme.variant)
                }
                _uiState.update { state ->
                    val isCurrent = activeGenerationId == myGenerationId
                    val cleanedMessages = if (assistantAdded && mirageFallback == null) {
                        state.messages.filterNot { it.id == assistantMessageId && it.content.isEmpty() }
                    } else {
                        state.messages
                    }
                    val finalMessages = cleanedMessages.map { msg ->
                        if (msg.id == assistantMessageId) {
                            if (mirageFallback != null && msg.content.isEmpty()) {
                                msg.copy(
                                    content = mirageFallback,
                                    modelLabel = ModelVariant.MIRAGE.displayName,
                                    isStreaming = false
                                )
                            } else {
                                msg.copy(isStreaming = false)
                            }
                        } else {
                            msg
                        }
                    }
                    state.copy(
                        isGenerating = if (isCurrent) false else state.isGenerating,
                        messages = finalMessages,
                        missingModelError = MissingModelError(
                            variant = mme.variant,
                            expectedDir = mme.expectedDir,
                            message = mme.message
                        )
                    )
                }
            } catch (nue: NativeUnavailableException) {
                _uiState.update { state ->
                    val isCurrent = activeGenerationId == myGenerationId
                    val cleanedMessages = if (assistantAdded) {
                        state.messages.filterNot { it.id == assistantMessageId && it.content.isEmpty() }
                    } else {
                        state.messages
                    }
                    state.copy(
                        isGenerating = if (isCurrent) false else state.isGenerating,
                        messages = cleanedMessages.map { msg ->
                            if (msg.id == assistantMessageId) msg.copy(isStreaming = false) else msg
                        },
                        statusMessage = nue.message
                    )
                }
            } catch (t: Throwable) {
                val mirageFallback = extractedMirageOcr?.let { ocr ->
                    formatMirageOnlySummary(ocr, targetModel)
                }
                _uiState.update { state ->
                    val isCurrent = activeGenerationId == myGenerationId
                    val cleanedMessages = if (assistantAdded && mirageFallback == null) {
                        state.messages.filterNot { it.id == assistantMessageId && it.content.isEmpty() }
                    } else {
                        state.messages
                    }
                    val finalMessages = cleanedMessages.map { msg ->
                        if (msg.id == assistantMessageId) {
                            if (mirageFallback != null && msg.content.isEmpty()) {
                                msg.copy(
                                    content = mirageFallback,
                                    modelLabel = ModelVariant.MIRAGE.displayName,
                                    isStreaming = false
                                )
                            } else {
                                msg.copy(isStreaming = false)
                            }
                        } else {
                            msg
                        }
                    }
                    state.copy(
                        isGenerating = if (isCurrent) false else state.isGenerating,
                        messages = finalMessages,
                        statusMessage = t.message ?: "Inference failed"
                    )
                }
            } finally {
                if (activeGenerationId == myGenerationId) {
                    generationJob = null
                }
            }
        }
    }

    fun stopGeneration() {
        val activeJob = generationJob
        generationJob = null
        activeJob?.cancel()
        repository.cancelActiveGeneration()
        _uiState.update { state ->
            state.copy(
                isGenerating = false,
                messages = state.messages.map { msg ->
                    if (msg.isStreaming) {
                        msg.copy(isStreaming = false)
                    } else {
                        msg
                    }
                }
            )
        }
    }

    fun dismissMissingModelError() {
        _uiState.update { state ->
            state.copy(missingModelError = null)
        }
    }

    fun updateSystemPrompt(prompt: String) {
        _uiState.update { state ->
            state.copy(systemPrompt = prompt)
        }
    }

    fun updateTemperature(value: Float) {
        val clamped = value.coerceIn(MIN_TEMPERATURE, MAX_TEMPERATURE)
        _uiState.update { state ->
            state.copy(config = state.config.copy(temperature = clamped))
        }
    }

    fun updateContextWindow(tokens: Int) {
        val clamped = tokens.coerceIn(MIN_CONTEXT_WINDOW, MAX_OCR_CONTEXT_WINDOW)
        _uiState.update { state ->
            state.copy(config = state.config.copy(contextWindow = clamped))
        }
    }

    fun updateCpuThreads(threads: Int) {
        val clamped = threads.coerceIn(MIN_CPU_THREADS, MAX_CPU_THREADS)
        _uiState.update { state ->
            state.copy(config = state.config.copy(cpuThreads = clamped))
        }
    }

    fun setAutoUnloadOnBackground(enabled: Boolean) {
        repository.setAutoUnloadEnabled(enabled)
        _uiState.update { state ->
            state.copy(config = state.config.copy(autoUnloadOnBackground = enabled))
        }
    }

    fun setThermalAutoThrottling(enabled: Boolean) {
        thermalGuard.setAutoThrottlingEnabled(enabled)
        _uiState.update { state ->
            state.copy(
                config = state.config.copy(thermalAutoThrottling = enabled),
                thermalState = thermalGuard.state.value
            )
        }
    }

    fun importModel(uri: Uri, targetVariant: ModelVariant, displayName: String? = null) {
        viewModelScope.launch {
            val result = withContext(ioDispatcher) {
                repository.importModelFromUri(uri, targetVariant, displayName)
            }
            when (result) {
                is ModelImportResult.Success -> {
                    val refreshed = withContext(ioDispatcher) {
                        repository.getAllModelStorageInfo()
                    }
                    _uiState.update { state ->
                        val importedName = result.info.fileName ?: targetVariant.displayName
                        state.copy(
                            modelStorageInfo = refreshed,
                            missingModelError = state.missingModelError?.takeIf { it.variant != targetVariant },
                            lastImportMessage = "Imported $importedName (${targetVariant.displayName})"
                        )
                    }
                }
                is ModelImportResult.Failure -> {
                    _uiState.update { state ->
                        state.copy(lastImportMessage = "Import failed: ${result.reason}")
                    }
                }
            }
        }
    }

    fun refreshModelStorageInfo() {
        viewModelScope.launch {
            val info = withContext(ioDispatcher) {
                repository.getAllModelStorageInfo()
            }
            _uiState.update { state ->
                state.copy(modelStorageInfo = info)
            }
        }
    }

    fun onModelManagerOpened() {
        refreshModelStorageInfo()
        viewModelScope.launch {
            autoUpdater?.checkOnLaunchOrSettings()
        }
        viewModelScope.launch {
            appSelfUpdater?.checkForUpdate(force = false)
        }
    }

    fun setWatchFolder(treeUri: Uri) {
        val updater = autoUpdater ?: return
        updater.setWatchFolderUri(treeUri)
        viewModelScope.launch {
            updater.checkForUpdatesIfDue(force = true)
        }
    }

    fun clearWatchFolder() {
        autoUpdater?.clearWatchFolder()
    }

    fun setAutoUpdateEnabled(enabled: Boolean) {
        autoUpdater?.setAutoUpdateEnabled(enabled)
    }

    fun setPeriodicAutoUpdateEnabled(enabled: Boolean) {
        autoUpdater?.setPeriodicCheckEnabled(enabled)
    }

    fun checkForModelUpdatesNow() {
        val updater = autoUpdater ?: return
        viewModelScope.launch {
            updater.checkForUpdatesIfDue(force = true)
        }
    }

    fun downloadPresetsFor(variant: ModelVariant): List<ModelDownloadPreset> {
        return modelDownloader?.presetsFor(variant)
            ?: ModelDownloader.DEFAULT_PRESETS.filter { it.variant == variant }
    }

    fun startModelDownload(
        variant: ModelVariant,
        url: String,
        preferredFileName: String? = null
    ) {
        val downloader = modelDownloader ?: return
        downloader.startDownload(
            variant = variant,
            url = url,
            preferredFileName = preferredFileName,
            onCompleted = { result ->
                onModelDownloadCompleted(variant, result)
            }
        )
    }

    fun pauseModelDownload(variant: ModelVariant) {
        modelDownloader?.pauseDownload(variant)
    }

    fun resumeModelDownload(variant: ModelVariant) {
        val downloader = modelDownloader ?: return
        downloader.resumeDownload(
            variant = variant,
            onCompleted = { result ->
                onModelDownloadCompleted(variant, result)
            }
        )
    }

    private suspend fun onModelDownloadCompleted(
        variant: ModelVariant,
        result: ModelImportResult
    ) {
        when (result) {
            is ModelImportResult.Success -> {
                val refreshed = withContext(ioDispatcher) {
                    repository.getAllModelStorageInfo()
                }
                _uiState.update { state ->
                    val downloadedName = result.info.fileName ?: variant.displayName
                    state.copy(
                        modelStorageInfo = refreshed,
                        missingModelError = state.missingModelError?.takeIf { it.variant != variant },
                        lastImportMessage = "Downloaded $downloadedName (${variant.displayName})"
                    )
                }
            }
            is ModelImportResult.Failure -> {
                _uiState.update { state ->
                    state.copy(lastImportMessage = "Download failed: ${result.reason}")
                }
            }
        }
    }

    fun cancelModelDownload(variant: ModelVariant) {
        modelDownloader?.cancelDownload(variant)
    }

    fun deleteModel(variant: ModelVariant) {
        modelDownloader?.cancelDownload(variant)
        viewModelScope.launch {
            val refreshed = repository.deleteModel(variant)
            _uiState.update { state ->
                state.copy(
                    modelStorageInfo = refreshed,
                    lastImportMessage = "Removed ${variant.displayName} weights from device storage."
                )
            }
        }
    }

    fun checkForAppUpdate(force: Boolean = true) {
        val updater = appSelfUpdater ?: return
        viewModelScope.launch {
            updater.checkForUpdate(force = force)
        }
    }

    fun installAppUpdate() {
        appSelfUpdater?.startDownloadAndInstall()
    }

    fun cancelAppUpdateDownload() {
        appSelfUpdater?.cancelDownload()
    }

    fun dismissAppUpdateBanner() {
        _uiState.update { it.copy(appUpdateBannerDismissed = true) }
    }

    fun clearImportMessage() {
        _uiState.update { state ->
            state.copy(lastImportMessage = null)
        }
    }

    fun effectiveContextLimit(isOcrMode: Boolean): Int {
        val configured = _uiState.value.config.contextWindow
        return if (isOcrMode) {
            configured.coerceIn(MIN_CONTEXT_WINDOW, MAX_OCR_CONTEXT_WINDOW)
        } else {
            configured.coerceIn(MIN_CONTEXT_WINDOW, MAX_CHAT_CONTEXT_WINDOW)
        }
    }

    fun trimConversationHistory(
        messages: List<ChatMessage>,
        maxContextTokens: Int,
        reservedResponseTokens: Int = DEFAULT_RESERVED_RESPONSE_TOKENS
    ): List<ChatMessage> {
        if (messages.isEmpty()) return emptyList()

        val budget = (maxContextTokens - reservedResponseTokens).coerceAtLeast(MIN_HISTORY_TOKEN_BUDGET)
        val retained = ArrayList<ChatMessage>(messages.size)
        val latest = messages.last()
        retained.add(latest)
        var usedTokens = estimateMessageTokens(latest.content)

        for (i in messages.lastIndex - 1 downTo 0) {
            val candidate = messages[i]
            val cost = estimateMessageTokens(candidate.content)
            if (usedTokens + cost <= budget) {
                retained.add(candidate)
                usedTokens += cost
            } else {
                break
            }
        }

        retained.reverse()
        return retained
    }

    private fun formatMirageOnlySummary(
        ocr: com.cactus.localchat.model.MirageOcrResult,
        missingLlm: ModelVariant,
        noteOverride: String? = null
    ): String {
        return buildString {
            appendLine("**Cactus Mirage OCR Extracted:**")
            if (ocr.sceneDescription.isNotBlank()) {
                appendLine("- **Scene:** ${ocr.sceneDescription}")
            }
            if (ocr.objects.isNotEmpty()) {
                appendLine("- **Objects:** ${ocr.objects.joinToString(", ")}")
            }
            ocr.maskSummary?.let { masks ->
                appendLine("- **Segmentation:** $masks")
            }
            if (ocr.relations.isNotEmpty()) {
                appendLine("- **Relations:** ${ocr.relations.joinToString("; ") { "${it.subject} ${it.predicate} ${it.objectName}".trim() }}")
            }
            if (ocr.events.isNotEmpty()) {
                appendLine("- **Events:** ${ocr.events.joinToString("; ") { "${it.actor} ${it.action} ${it.target}".trim() }}")
            }
            if (!ocr.reasoning.isNullOrBlank()) {
                appendLine("- **Reasoning:** ${ocr.reasoning}")
            }
            if (ocr.formDecisions.isNotEmpty()) {
                appendLine("- **Form Decisions:** ${ocr.formDecisions.joinToString("; ") { "${it.field}=${it.value}" }}")
            }
            if (ocr.textBlocks.isNotEmpty()) {
                appendLine()
                appendLine("**Text Blocks:**")
                ocr.textBlocks.forEach { block ->
                    appendLine("- ${block.text}")
                }
            } else {
                appendLine()
                appendLine("_No text blocks detected._")
            }
            appendLine()
            append("_Note: ${noteOverride ?: "${missingLlm.displayName} is not installed yet. Download it in Model Manager for full conversational reasoning over OCR."}_")
        }
    }

    private fun buildPrompt(
        trimmedMessages: List<ChatMessage>,
        activeTurnId: String,
        ocrContext: String?,
        systemPrompt: String = ""
    ): String {
        return buildString {
            if (systemPrompt.isNotBlank()) {
                appendLine("System: ${systemPrompt.trim()}")
            }
            trimmedMessages.forEachIndexed { index, message ->
                if (index > 0) appendLine()
                val roleLabel = when (message.role) {
                    MessageRole.USER -> "User"
                    MessageRole.ASSISTANT -> "Assistant"
                    MessageRole.SYSTEM -> "System"
                }
                if (message.id == activeTurnId && !ocrContext.isNullOrBlank()) {
                    appendLine("$roleLabel:")
                    appendLine(ocrContext)
                    append(
                        "Based on the Cactus Mirage visual description, objects, masks, relations, events, form decisions, and OCR text above, explain clearly what is shown in the image and respond to: ${message.content}"
                    )
                } else if (message.role == MessageRole.USER && message.mirageOcrResult != null) {
                    appendLine("$roleLabel:")
                    appendLine(repository.formatOcrContext(message.mirageOcrResult, compact = true))
                    append(message.content)
                } else {
                    append("$roleLabel: ${message.content}")
                }
            }
            appendLine()
            append("Assistant:")
        }
    }

    companion object {
        const val MIN_CONTEXT_WINDOW = 1024
        const val MAX_CHAT_CONTEXT_WINDOW = 2048
        const val MAX_OCR_CONTEXT_WINDOW = 4096
        const val DEFAULT_RESERVED_RESPONSE_TOKENS = 512
        const val MIN_HISTORY_TOKEN_BUDGET = 256
        const val MIN_TEMPERATURE = 0.0f
        const val MAX_TEMPERATURE = 1.0f
        const val MIN_CPU_THREADS = 1
        const val MAX_CPU_THREADS = 8

        fun estimateMessageTokens(text: String): Int = (text.length + 3) / 4 + 8

        fun factory(
            repository: CactusInferenceRepository,
            thermalGuard: ThermalBatteryGuard,
            ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
            autoUpdater: LocalModelAutoUpdater? = null,
            modelDownloader: ModelDownloader? = null,
            appSelfUpdater: AppSelfUpdater? = null
        ): ViewModelProvider.Factory = object : ViewModelProvider.Factory {
            @Suppress("UNCHECKED_CAST")
            override fun <T : ViewModel> create(modelClass: Class<T>): T {
                if (modelClass.isAssignableFrom(ChatViewModel::class.java)) {
                    return ChatViewModel(
                        repository = repository,
                        thermalGuard = thermalGuard,
                        ioDispatcher = ioDispatcher,
                        autoUpdater = autoUpdater,
                        modelDownloader = modelDownloader,
                        appSelfUpdater = appSelfUpdater
                    ) as T
                }
                throw IllegalArgumentException("Unknown ViewModel class: ${modelClass.name}")
            }
        }
    }
}
