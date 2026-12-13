package com.cactus.localchat.data

import android.content.Context
import android.net.Uri
import android.provider.OpenableColumns
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.cactus.localchat.jni.CactusEngineBridge
import com.cactus.localchat.jni.CactusJNI
import com.cactus.localchat.jni.CactusTokenCallback
import com.cactus.localchat.model.MirageOcrResult
import com.cactus.localchat.model.ModelImportResult
import com.cactus.localchat.model.ModelLoadResult
import com.cactus.localchat.model.ModelStorageInfo
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.model.OcrBoundingBox
import com.cactus.localchat.model.OcrTextBlock
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.channels.trySendBlocking
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class MissingModelException(
    val variant: ModelVariant,
    val expectedDir: String,
    override val message: String
) : IllegalStateException(message)

class NativeUnavailableException(
    override val message: String
) : IllegalStateException(message)

class CactusInferenceRepository(
    private val context: Context,
    private val engine: CactusEngineBridge = CactusJNI,
    private val processLifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val autoUnloadDelayMs: Long = 60_000L
) {
    val modelsRoot: File = File(context.filesDir, "models")

    private val handleMutex = Mutex()
    private val generationMutex = Mutex()
    private val lifecycleLock = Any()

    private val autoUnloadEnabled = AtomicBoolean(true)
    private var autoUnloadJob: Job? = null

    @Volatile
    private var activeLlmHandle: Long = 0L
    private var activeLlmVariant: ModelVariant? = null
    private var activeLlmNCtx: Int = 0
    private var activeLlmPath: String? = null

    @Volatile
    private var activeMirageHandle: Long = 0L

    @Volatile
    private var activeCancelFlag: AtomicBoolean? = null

    @Volatile
    private var activeTokenChannel: Channel<String>? = null

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_STOP -> scheduleAutoUnload()
            Lifecycle.Event.ON_START -> cancelPendingAutoUnload()
            else -> Unit
        }
    }

    init {
        processLifecycle.addObserver(lifecycleObserver)
    }

    fun modelDirectoryFor(variant: ModelVariant): File {
        return File(modelsRoot, variant.dirName)
    }

    fun setAutoUnloadEnabled(enabled: Boolean) {
        autoUnloadEnabled.set(enabled)
        if (!enabled) {
            cancelPendingAutoUnload()
        }
    }

    private fun scheduleAutoUnload() {
        synchronized(lifecycleLock) {
            autoUnloadJob?.cancel()
            autoUnloadJob = null
            if (!autoUnloadEnabled.get()) return
            autoUnloadJob = scope.launch {
                delay(autoUnloadDelayMs)
                unloadAll()
            }
        }
    }

    private fun cancelPendingAutoUnload() {
        synchronized(lifecycleLock) {
            autoUnloadJob?.cancel()
            autoUnloadJob = null
        }
    }

    suspend fun ensureLlmLoaded(
        variant: ModelVariant,
        nCtx: Int,
        threads: Int
    ): ModelLoadResult = withContext(ioDispatcher) {
        handleMutex.withLock {
            ensureLlmLoadedLocked(variant, nCtx, threads)
        }
    }

    private fun ensureLlmLoadedLocked(
        variant: ModelVariant,
        nCtx: Int,
        threads: Int
    ): ModelLoadResult {
        val expectedDir = modelDirectoryFor(variant)
        val modelFile = findMainModelFile(variant)
            ?: return ModelLoadResult.MissingModel(
                variant = variant,
                expectedDir = expectedDir.absolutePath
            )

        if (!engine.isNativeAvailable) {
            return ModelLoadResult.NativeUnavailable(
                reason = engine.unavailableReason ?: "Cactus native engine is unavailable"
            )
        }

        val boundedThreads = threads.coerceIn(1, 8)
        if (activeLlmHandle > 0L && activeLlmVariant == variant && activeLlmNCtx == nCtx) {
            return ModelLoadResult.Success(
                variant = variant,
                modelPath = activeLlmPath ?: modelFile.absolutePath,
                nCtx = nCtx,
                threadsUsed = boundedThreads,
                mmapEnabled = true
            )
        }

        if (activeLlmHandle > 0L) {
            destroyLlmLocked()
        }

        val mmprojFile = findMmprojFile(variant)
        val handle = engine.initModel(
            modelPath = modelFile.absolutePath,
            nCtx = nCtx,
            threads = boundedThreads,
            mmap = true,
            mmprojPath = mmprojFile?.absolutePath
        )
        if (handle <= 0L) {
            val detail = engine.getLastError().trim()
            val sizeLabel = formatReadableSize(modelFile.length())
            val msg = if (detail.isNotEmpty()) {
                "Failed to initialize ${variant.displayName} (${modelFile.name}, $sizeLabel): $detail"
            } else {
                "Failed to initialize ${variant.displayName} (${modelFile.name}, $sizeLabel)"
            }
            return ModelLoadResult.Error(msg)
        }

        activeLlmHandle = handle
        activeLlmVariant = variant
        activeLlmNCtx = nCtx
        activeLlmPath = modelFile.absolutePath

        return ModelLoadResult.Success(
            variant = variant,
            modelPath = modelFile.absolutePath,
            nCtx = nCtx,
            threadsUsed = boundedThreads,
            mmapEnabled = true
        )
    }

    fun cancelActiveGeneration() {
        activeCancelFlag?.set(true)
        activeTokenChannel?.close()
        val handle = activeLlmHandle
        if (handle > 0L) {
            engine.cancelGeneration(handle)
        }
    }

    suspend fun unloadLlm() {
        cancelActiveGeneration()
        withContext(ioDispatcher) {
            generationMutex.withLock {
                handleMutex.withLock {
                    destroyLlmLocked()
                }
            }
        }
    }

    suspend fun unloadMirage() {
        withContext(ioDispatcher) {
            handleMutex.withLock {
                destroyMirageLocked()
            }
        }
    }

    suspend fun unloadVariantIfActive(variant: ModelVariant) {
        if (variant == ModelVariant.MIRAGE) {
            unloadMirage()
            return
        }
        val activeMatch = withContext(ioDispatcher) {
            handleMutex.withLock {
                activeLlmHandle > 0L && activeLlmVariant == variant
            }
        }
        if (activeMatch) {
            unloadLlm()
        }
    }

    suspend fun unloadAll() {
        cancelActiveGeneration()
        withContext(ioDispatcher) {
            generationMutex.withLock {
                handleMutex.withLock {
                    destroyLlmLocked()
                    destroyMirageLocked()
                }
            }
        }
    }

    private fun destroyLlmLocked() {
        val handle = activeLlmHandle
        if (handle > 0L) {
            engine.destroy(handle)
        }
        activeLlmHandle = 0L
        activeLlmVariant = null
        activeLlmNCtx = 0
        activeLlmPath = null
    }

    private fun destroyMirageLocked() {
        val handle = activeMirageHandle
        if (handle > 0L) {
            engine.destroy(handle)
        }
        activeMirageHandle = 0L
    }

    suspend fun runMirageOcr(
        imagePath: String,
        threads: Int
    ): Result<MirageOcrResult> = withContext(ioDispatcher) {
        val expectedDir = modelDirectoryFor(ModelVariant.MIRAGE)
        val mirageFile = findMainModelFile(ModelVariant.MIRAGE)
            ?: return@withContext Result.failure(
                MissingModelException(
                    variant = ModelVariant.MIRAGE,
                    expectedDir = expectedDir.absolutePath,
                    message = "Missing ${ModelVariant.MIRAGE.displayName} in ${expectedDir.absolutePath}"
                )
            )

        if (!engine.isNativeAvailable) {
            return@withContext Result.failure(
                NativeUnavailableException(
                    engine.unavailableReason ?: "Cactus native engine is unavailable"
                )
            )
        }

        val boundedThreads = threads.coerceIn(1, 8)
        handleMutex.withLock {
            if (activeMirageHandle <= 0L) {
                val handle = engine.initMirage(
                    modelPath = mirageFile.absolutePath,
                    threads = boundedThreads,
                    mmap = true
                )
                if (handle <= 0L) {
                    val detail = engine.getLastError().trim()
                    val msg = if (detail.isNotEmpty()) {
                        "Failed to initialize Cactus Mirage: $detail"
                    } else {
                        "Failed to initialize Cactus Mirage"
                    }
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                activeMirageHandle = handle
            }

            val rawJson = engine.runMirageOcr(
                mirageHandle = activeMirageHandle,
                imagePath = imagePath,
                threads = boundedThreads
            )
            if (rawJson.isBlank()) {
                return@withContext Result.failure(
                    IllegalStateException("Cactus Mirage returned empty OCR output")
                )
            }
            Result.success(parseMirageJson(rawJson))
        }
    }

    fun parseMirageJson(rawJson: String): MirageOcrResult {
        if (rawJson.isBlank()) {
            return MirageOcrResult(
                sceneDescription = "",
                objects = emptyList(),
                textBlocks = emptyList(),
                rawJson = rawJson
            )
        }

        return try {
            val root = JSONObject(rawJson)
            val sceneParts = linkedSetOf<String>()
            listOf("scene_description", "sceneDescription", "description", "scene", "caption", "summary")
                .forEach { key ->
                    val candidate = root.optNonNullString(key).trim()
                    if (candidate.isNotBlank()) {
                        sceneParts.add(candidate)
                    }
                }
            val sceneDescription = sceneParts.joinToString(" — ")

            val objects = mutableListOf<String>()
            val objectsArray = root.optJSONArray("objects")
            if (objectsArray != null) {
                for (i in 0 until objectsArray.length()) {
                    when (val item = objectsArray.opt(i)) {
                        is JSONObject -> {
                            val label = listOf("label", "name", "class", "category")
                                .firstNotNullOfOrNull { key ->
                                    item.optNonNullString(key).takeIf { it.isNotBlank() }
                                }
                            if (!label.isNullOrBlank()) {
                                objects.add(label.trim())
                            }
                        }
                        else -> {
                            val value = objectsArray.optNonNullString(i).trim()
                            if (value.isNotEmpty()) {
                                objects.add(value)
                            }
                        }
                    }
                }
            }

            val blocksArray = listOf("text_blocks", "blocks", "ocr_blocks", "text", "lines")
                .firstNotNullOfOrNull { key -> root.optJSONArray(key) }
            val textBlocks = mutableListOf<OcrTextBlock>()
            if (blocksArray != null) {
                for (i in 0 until blocksArray.length()) {
                    val item = blocksArray.opt(i)
                    when (item) {
                        is JSONObject -> {
                            val text = item.optNonNullString("text")
                            val confidence = when {
                                !item.isNull("confidence") -> item.optDouble("confidence", 0.0).toFloat()
                                !item.isNull("score") -> item.optDouble("score", 0.0).toFloat()
                                else -> 0.0f
                            }
                            val bbox = parseBoundingBox(item)
                            textBlocks.add(
                                OcrTextBlock(
                                    text = text,
                                    confidence = confidence,
                                    boundingBox = bbox
                                )
                            )
                        }
                        is String -> {
                            if (item.isNotBlank()) {
                                textBlocks.add(
                                    OcrTextBlock(
                                        text = item,
                                        confidence = 1.0f,
                                        boundingBox = null
                                    )
                                )
                            }
                        }
                    }
                }
            }

            MirageOcrResult(
                sceneDescription = sceneDescription,
                objects = objects,
                textBlocks = textBlocks,
                rawJson = rawJson
            )
        } catch (_: JSONException) {
            MirageOcrResult(
                sceneDescription = rawJson.trim(),
                objects = emptyList(),
                textBlocks = emptyList(),
                rawJson = rawJson
            )
        }
    }

    private fun JSONObject.optNonNullString(key: String): String {
        if (isNull(key)) return ""
        val value = opt(key) ?: return ""
        return if (value === JSONObject.NULL) "" else value.toString()
    }

    private fun JSONArray.optNonNullString(index: Int): String {
        if (isNull(index)) return ""
        val value = opt(index) ?: return ""
        return if (value === JSONObject.NULL) "" else value.toString()
    }

    private fun parseBoundingBox(blockObj: JSONObject): OcrBoundingBox? {
        val rawBox = (blockObj.opt("bbox") ?: blockObj.opt("bounding_box"))
            ?.takeIf { it !== JSONObject.NULL }
            ?: return null
        return when (rawBox) {
            is JSONObject -> {
                val left = when {
                    !rawBox.isNull("left") -> rawBox.optDouble("left", 0.0)
                    !rawBox.isNull("x1") -> rawBox.optDouble("x1", 0.0)
                    else -> rawBox.optDouble("x", 0.0)
                }.toFloat()
                val top = when {
                    !rawBox.isNull("top") -> rawBox.optDouble("top", 0.0)
                    !rawBox.isNull("y1") -> rawBox.optDouble("y1", 0.0)
                    else -> rawBox.optDouble("y", 0.0)
                }.toFloat()
                val right = when {
                    !rawBox.isNull("right") -> rawBox.optDouble("right", 0.0).toFloat()
                    !rawBox.isNull("x2") -> rawBox.optDouble("x2", 0.0).toFloat()
                    !rawBox.isNull("width") -> left + rawBox.optDouble("width", 0.0).toFloat()
                    else -> left
                }
                val bottom = when {
                    !rawBox.isNull("bottom") -> rawBox.optDouble("bottom", 0.0).toFloat()
                    !rawBox.isNull("y2") -> rawBox.optDouble("y2", 0.0).toFloat()
                    !rawBox.isNull("height") -> top + rawBox.optDouble("height", 0.0).toFloat()
                    else -> top
                }
                OcrBoundingBox(left = left, top = top, right = right, bottom = bottom)
            }
            is JSONArray -> {
                if (rawBox.length() > 0 && rawBox.opt(0) is JSONArray) {
                    var minX = Float.POSITIVE_INFINITY
                    var minY = Float.POSITIVE_INFINITY
                    var maxX = Float.NEGATIVE_INFINITY
                    var maxY = Float.NEGATIVE_INFINITY
                    for (i in 0 until rawBox.length()) {
                        val pt = rawBox.optJSONArray(i) ?: continue
                        if (pt.length() >= 2) {
                            val x = pt.optDouble(0, Double.NaN).toFloat()
                            val y = pt.optDouble(1, Double.NaN).toFloat()
                            if (!x.isNaN() && !y.isNaN()) {
                                if (x < minX) minX = x
                                if (y < minY) minY = y
                                if (x > maxX) maxX = x
                                if (y > maxY) maxY = y
                            }
                        }
                    }
                    if (minX.isFinite() && minY.isFinite() && maxX.isFinite() && maxY.isFinite()) {
                        OcrBoundingBox(left = minX, top = minY, right = maxX, bottom = maxY)
                    } else {
                        null
                    }
                } else if (rawBox.length() >= 4) {
                    val v0 = rawBox.optDouble(0, Double.NaN).toFloat()
                    val v1 = rawBox.optDouble(1, Double.NaN).toFloat()
                    val v2 = rawBox.optDouble(2, Double.NaN).toFloat()
                    val v3 = rawBox.optDouble(3, Double.NaN).toFloat()
                    if (v0.isNaN() || v1.isNaN() || v2.isNaN() || v3.isNaN()) {
                        null
                    } else {
                        OcrBoundingBox(left = v0, top = v1, right = v2, bottom = v3)
                    }
                } else {
                    null
                }
            }
            else -> null
        }
    }

    fun formatOcrContext(
        result: MirageOcrResult,
        compact: Boolean = false
    ): String {
        return buildString {
            appendLine("<ocr_context>")
            appendLine("scene: ${result.sceneDescription}")
            appendLine("objects: ${result.objects.joinToString(", ")}")
            appendLine("text_blocks:")
            result.textBlocks.forEach { block ->
                val conf = String.format(Locale.US, "%.2f", block.confidence)
                appendLine("- [conf=$conf] ${block.text}")
            }
            if (!compact) {
                val trimmedJson = if (result.rawJson.length > MAX_PROMPT_RAW_JSON_CHARS) {
                    result.rawJson.take(MAX_PROMPT_RAW_JSON_CHARS) + "...(truncated)"
                } else {
                    result.rawJson
                }
                appendLine("raw_json:")
                appendLine(trimmedJson)
            }
            append("</ocr_context>")
        }
    }

    fun generateStream(
        variant: ModelVariant,
        prompt: String,
        imagePath: String?,
        nCtx: Int,
        temperature: Float,
        threads: Int,
        maxTokens: Int = 1024,
        interTokenDelayMsProvider: () -> Long = { 0L }
    ): Flow<String> = channelFlow {
        val tokenChannel = Channel<String>(Channel.RENDEZVOUS)
        val cancelFlag = AtomicBoolean(false)
        val boundedThreads = threads.coerceIn(1, 8)
        var failureToThrow: Throwable? = null

        val producerJob = launch(ioDispatcher) {
            generationMutex.withLock {
                try {
                    val loadResult = handleMutex.withLock {
                        ensureLlmLoadedLocked(variant, nCtx, boundedThreads)
                    }
                    when (loadResult) {
                        is ModelLoadResult.MissingModel -> {
                            failureToThrow = MissingModelException(
                                variant = loadResult.variant,
                                expectedDir = loadResult.expectedDir,
                                message = "Missing ${loadResult.variant.displayName} in ${loadResult.expectedDir}"
                            )
                            return@withLock
                        }
                        is ModelLoadResult.NativeUnavailable -> {
                            failureToThrow = NativeUnavailableException(loadResult.reason)
                            return@withLock
                        }
                        is ModelLoadResult.Error -> {
                            failureToThrow = IllegalStateException(loadResult.message)
                            return@withLock
                        }
                        is ModelLoadResult.Success -> Unit
                    }

                    if (cancelFlag.get() || !isActive) return@withLock

                    activeCancelFlag = cancelFlag
                    activeTokenChannel = tokenChannel

                    val handleSnapshot = activeLlmHandle
                    val callback = CactusTokenCallback { token ->
                        if (cancelFlag.get()) {
                            false
                        } else {
                            val sendResult = tokenChannel.trySendBlocking(token)
                            sendResult.isSuccess && !cancelFlag.get()
                        }
                    }

                    val status = engine.generate(
                        handle = handleSnapshot,
                        prompt = prompt,
                        imagePath = imagePath,
                        temperature = temperature,
                        maxTokens = maxTokens,
                        threads = boundedThreads,
                        callback = callback
                    )
                    if (status < 0 && !cancelFlag.get()) {
                        failureToThrow = IllegalStateException("Generation failed with code $status")
                    }
                } finally {
                    if (activeCancelFlag === cancelFlag) {
                        activeCancelFlag = null
                    }
                    if (activeTokenChannel === tokenChannel) {
                        activeTokenChannel = null
                    }
                    tokenChannel.close()
                }
            }
        }

        try {
            for (token in tokenChannel) {
                if (cancelFlag.get()) break
                val delayMs = interTokenDelayMsProvider()
                if (delayMs > 0L) {
                    delay(delayMs)
                }
                if (cancelFlag.get()) break
                send(token)
            }
            producerJob.join()
            failureToThrow?.let { throw it }
        } catch (ce: CancellationException) {
            cancelFlag.set(true)
            tokenChannel.close()
            val handle = activeLlmHandle
            if (handle > 0L) {
                engine.cancelGeneration(handle)
            }
            producerJob.cancel(ce)
            throw ce
        }
    }

    suspend fun importModelFromUri(
        uri: Uri,
        targetVariant: ModelVariant,
        displayName: String? = null,
        expectedSha256: String? = null
    ): ModelImportResult = withContext(ioDispatcher) {
        val rawName = displayName?.takeIf { it.isNotBlank() }
            ?: queryDisplayName(uri)
            ?: uri.lastPathSegment?.substringAfterLast('/')?.takeIf { it.isNotBlank() }
            ?: targetVariant.expectedFilenames.first()

        installModelFromStream(
            targetVariant = targetVariant,
            rawFileName = rawName,
            expectedSha256 = expectedSha256,
            openInputStream = { context.contentResolver.openInputStream(uri) }
        )
    }

    /**
     * Atomically installs a model file from a local stream into internal `filesDir/models/<variant>/`,
     * verifying SHA-256 before swapping and safely unloading any active `mmap` handle for that variant.
     */
    suspend fun installModelFromStream(
        targetVariant: ModelVariant,
        rawFileName: String,
        expectedSha256: String? = null,
        openInputStream: () -> java.io.InputStream?
    ): ModelImportResult = withContext(ioDispatcher) {
        val targetDir = modelDirectoryFor(targetVariant)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return@withContext ModelImportResult.Failure(
                "Unable to create model directory ${targetDir.absolutePath}"
            )
        }

        val resolvedName = sanitizeFilename(rawFileName)
        val ext = resolvedName.substringAfterLast('.', "").lowercase(Locale.US)
        if (
            resolvedName.isBlank() ||
            resolvedName.startsWith(".") ||
            resolvedName.all { it == '.' } ||
            resolvedName.endsWith(".sha256", ignoreCase = true) ||
            resolvedName.endsWith(".tmp", ignoreCase = true) ||
            ext !in RECOGNIZED_MODEL_EXTENSIONS
        ) {
            return@withContext ModelImportResult.Failure("Invalid model filename: $resolvedName")
        }

        val normalizedExpectedSha = expectedSha256?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
        val tempFile = File(targetDir, ".$resolvedName.${System.currentTimeMillis()}.tmp")
        try {
            val inputStream = openInputStream()
                ?: return@withContext ModelImportResult.Failure("Unable to open input stream for selected file")

            val digest = MessageDigest.getInstance("SHA-256")
            var totalBytes = 0L
            inputStream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(DEFAULT_COPY_BUFFER_SIZE)
                    while (true) {
                        val read = input.read(buffer)
                        if (read <= 0) break
                        digest.update(buffer, 0, read)
                        output.write(buffer, 0, read)
                        totalBytes += read
                    }
                    output.flush()
                }
            }

            if (totalBytes <= 0L) {
                tempFile.delete()
                return@withContext ModelImportResult.Failure("Imported file is empty (0 bytes)")
            }

            val sha256Hex = digest.digest().joinToString("") { byte ->
                "%02x".format(Locale.US, byte)
            }
            finalizePreparedModelFileLocked(
                targetVariant = targetVariant,
                resolvedName = resolvedName,
                tempFile = tempFile,
                sha256Hex = sha256Hex,
                normalizedExpectedSha = normalizedExpectedSha
            )
        } catch (ce: CancellationException) {
            tempFile.delete()
            throw ce
        } catch (t: Throwable) {
            tempFile.delete()
            ModelImportResult.Failure(t.message ?: "Model import failed")
        }
    }

    /**
     * Installs an already-downloaded file (such as a resumed `.part` file) into `filesDir/models/<variant>/`,
     * computing SHA-256 and atomically replacing any previous weights for that variant.
     */
    suspend fun installPreparedModelFile(
        targetVariant: ModelVariant,
        rawFileName: String,
        preparedFile: File,
        expectedSha256: String? = null
    ): ModelImportResult = withContext(ioDispatcher) {
        val targetDir = modelDirectoryFor(targetVariant)
        if (!targetDir.exists() && !targetDir.mkdirs()) {
            return@withContext ModelImportResult.Failure(
                "Unable to create model directory ${targetDir.absolutePath}"
            )
        }

        val resolvedName = sanitizeFilename(rawFileName)
        val ext = resolvedName.substringAfterLast('.', "").lowercase(Locale.US)
        if (
            resolvedName.isBlank() ||
            resolvedName.startsWith(".") ||
            resolvedName.all { it == '.' } ||
            resolvedName.endsWith(".sha256", ignoreCase = true) ||
            resolvedName.endsWith(".tmp", ignoreCase = true) ||
            ext !in RECOGNIZED_MODEL_EXTENSIONS
        ) {
            return@withContext ModelImportResult.Failure("Invalid model filename: $resolvedName")
        }

        if (!preparedFile.isFile || preparedFile.length() <= 0L) {
            return@withContext ModelImportResult.Failure("Downloaded file is missing or empty (0 bytes)")
        }

        val stagedTemp = File(targetDir, ".$resolvedName.${System.currentTimeMillis()}.tmp")
        try {
            if (!preparedFile.renameTo(stagedTemp)) {
                preparedFile.copyTo(stagedTemp, overwrite = true)
                preparedFile.delete()
            }
            val normalizedExpectedSha = expectedSha256?.trim()?.lowercase(Locale.US)?.takeIf { it.isNotEmpty() }
            val sha256Hex = computeSha256(stagedTemp) ?: run {
                stagedTemp.delete()
                return@withContext ModelImportResult.Failure("Unable to compute SHA-256 for $resolvedName")
            }
            finalizePreparedModelFileLocked(
                targetVariant = targetVariant,
                resolvedName = resolvedName,
                tempFile = stagedTemp,
                sha256Hex = sha256Hex,
                normalizedExpectedSha = normalizedExpectedSha
            )
        } catch (ce: CancellationException) {
            stagedTemp.delete()
            throw ce
        } catch (t: Throwable) {
            stagedTemp.delete()
            ModelImportResult.Failure(t.message ?: "Model installation failed")
        }
    }

    fun partialDownloadDirFor(variant: ModelVariant): File {
        return File(modelDirectoryFor(variant), ".download")
    }

    private suspend fun finalizePreparedModelFileLocked(
        targetVariant: ModelVariant,
        resolvedName: String,
        tempFile: File,
        sha256Hex: String,
        normalizedExpectedSha: String?
    ): ModelImportResult {
        val targetDir = modelDirectoryFor(targetVariant)
        if (normalizedExpectedSha != null && sha256Hex != normalizedExpectedSha) {
            tempFile.delete()
            return ModelImportResult.Failure(
                "SHA-256 mismatch for $resolvedName (expected $normalizedExpectedSha, got $sha256Hex)"
            )
        }

        // Ensure any active mmap handle for this variant is closed before replacing weights on disk.
        unloadVariantIfActive(targetVariant)

        val destFile = File(targetDir, resolvedName)
        if (destFile.exists()) {
            destFile.delete()
        }
        if (!tempFile.renameTo(destFile)) {
            tempFile.copyTo(destFile, overwrite = true)
            tempFile.delete()
        }

        if (!destFile.name.lowercase(Locale.US).startsWith("mmproj")) {
            targetDir.listFiles()?.forEach { existing ->
                if (
                    existing.isFile &&
                    existing.name != destFile.name &&
                    !existing.name.startsWith(".") &&
                    !existing.name.lowercase(Locale.US).startsWith("mmproj")
                ) {
                    existing.delete()
                }
            }
        }

        File(targetDir, "${destFile.name}.sha256").writeText(sha256Hex)

        return ModelImportResult.Success(
            ModelStorageInfo(
                variant = targetVariant,
                isInstalled = true,
                fileName = destFile.name,
                filePath = destFile.absolutePath,
                sizeBytes = destFile.length(),
                sha256 = sha256Hex
            )
        )
    }

    suspend fun getAllModelStorageInfo(): List<ModelStorageInfo> = withContext(ioDispatcher) {
        ModelVariant.entries.map { variant -> readModelStorageInfo(variant) }
    }

    suspend fun deleteModel(variant: ModelVariant): List<ModelStorageInfo> = withContext(ioDispatcher) {
        unloadVariantIfActive(variant)
        val dir = modelDirectoryFor(variant)
        if (dir.exists()) {
            dir.listFiles()?.forEach { child ->
                if (child.isDirectory) {
                    child.deleteRecursively()
                } else {
                    child.delete()
                }
            }
        }
        ModelVariant.entries.map { entry -> readModelStorageInfo(entry) }
    }

    private fun formatReadableSize(bytes: Long): String {
        val gb = bytes / (1024.0 * 1024.0 * 1024.0)
        if (gb >= 1.0) return String.format(Locale.US, "%.2f GB", gb)
        val mb = bytes / (1024.0 * 1024.0)
        if (mb >= 1.0) return String.format(Locale.US, "%.1f MB", mb)
        return "$bytes B"
    }

    suspend fun getModelStorageInfo(variant: ModelVariant): ModelStorageInfo = withContext(ioDispatcher) {
        readModelStorageInfo(variant)
    }

    private fun readModelStorageInfo(variant: ModelVariant): ModelStorageInfo {
        val modelFile = findMainModelFile(variant)
            ?: return ModelStorageInfo(
                variant = variant,
                isInstalled = false,
                fileName = null,
                filePath = null,
                sizeBytes = 0L,
                sha256 = null
            )

        val sidecar = File(modelFile.parentFile, "${modelFile.name}.sha256")
        val sha256 = if (sidecar.isFile) {
            sidecar.readText().trim().takeIf { it.isNotEmpty() }
        } else if (modelFile.length() > 0L) {
            computeSha256(modelFile)
        } else {
            null
        }

        return ModelStorageInfo(
            variant = variant,
            isInstalled = true,
            fileName = modelFile.name,
            filePath = modelFile.absolutePath,
            sizeBytes = modelFile.length(),
            sha256 = sha256
        )
    }

    private fun findMainModelFile(variant: ModelVariant): File? {
        val dir = modelDirectoryFor(variant)
        if (!dir.exists() || !dir.isDirectory) return null
        val candidates = dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    !file.name.startsWith(".") &&
                    !file.name.endsWith(".sha256", ignoreCase = true) &&
                    !file.name.endsWith(".tmp", ignoreCase = true) &&
                    !file.name.lowercase(Locale.US).startsWith("mmproj") &&
                    isRecognizedModelFile(file)
            }
            ?.sortedBy { it.name.lowercase(Locale.US) }
            .orEmpty()

        if (candidates.isEmpty()) return null
        for (expected in variant.expectedFilenames) {
            val match = candidates.firstOrNull { it.name.equals(expected, ignoreCase = true) }
            if (match != null) return match
        }
        return candidates.first()
    }

    private fun findMmprojFile(variant: ModelVariant): File? {
        val dir = modelDirectoryFor(variant)
        if (!dir.exists() || !dir.isDirectory) return null
        return dir.listFiles()
            ?.filter { file ->
                file.isFile &&
                    !file.name.startsWith(".") &&
                    !file.name.endsWith(".sha256", ignoreCase = true) &&
                    !file.name.endsWith(".tmp", ignoreCase = true) &&
                    file.name.lowercase(Locale.US).startsWith("mmproj") &&
                    isRecognizedModelFile(file)
            }
            ?.minByOrNull { it.name.lowercase(Locale.US) }
    }

    private fun isRecognizedModelFile(file: File): Boolean {
        val ext = file.extension.lowercase(Locale.US)
        return ext in RECOGNIZED_MODEL_EXTENSIONS
    }

    private fun queryDisplayName(uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(OpenableColumns.DISPLAY_NAME),
                null,
                null,
                null
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val idx = cursor.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) cursor.getString(idx) else null
                } else {
                    null
                }
            }
        } catch (_: Throwable) {
            null
        }
    }

    private fun sanitizeFilename(rawName: String): String {
        return rawName
            .substringAfterLast('/')
            .substringAfterLast('\\')
            .replace("..", "")
            .trim()
    }

    private fun computeSha256(file: File): String? {
        return try {
            val digest = MessageDigest.getInstance("SHA-256")
            file.inputStream().use { input ->
                val buffer = ByteArray(DEFAULT_COPY_BUFFER_SIZE)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { byte -> "%02x".format(Locale.US, byte) }
        } catch (_: Throwable) {
            null
        }
    }

    companion object {
        private const val DEFAULT_COPY_BUFFER_SIZE = 64 * 1024
        private const val MAX_PROMPT_RAW_JSON_CHARS = 1200
        val RECOGNIZED_MODEL_EXTENSIONS = setOf(
            "cact",
            "gguf",
            "litertlm",
            "tflite",
            "bin",
            "safetensors"
        )
    }
}
