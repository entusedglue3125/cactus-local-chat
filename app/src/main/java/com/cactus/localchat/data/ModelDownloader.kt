package com.cactus.localchat.data

import com.cactus.localchat.model.ModelDownloadPreset
import com.cactus.localchat.model.ModelDownloadProgress
import com.cactus.localchat.model.ModelDownloadStatus
import com.cactus.localchat.model.ModelImportResult
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.thermal.ThermalBatteryGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Collections
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class OpenedHttpDownload(
    val contentLength: Long,
    val suggestedFileName: String?,
    val stream: InputStream,
    val closeAction: () -> Unit,
    val isPartialContent: Boolean = false,
    val totalContentLength: Long = contentLength
)

class RangeNotSatisfiableException(message: String) : IOException(message)

interface ModelHttpTransport {
    fun openDownload(
        url: String,
        acceptHeader: String = "application/octet-stream, */*"
    ): OpenedHttpDownload

    fun openResumableDownload(
        url: String,
        startByte: Long,
        acceptHeader: String = "application/octet-stream, */*"
    ): OpenedHttpDownload = openDownload(url, acceptHeader)
}

/**
 * Minimal HTTPS streaming transport using standard Android [HttpURLConnection].
 * Enforces HTTPS on initial URLs and all redirect hops (required for Hugging Face CDN redirects)
 * and supports HTTP Byte Range (`206 Partial Content`) resume for background model downloads
 * without introducing third-party networking libraries.
 */
class HttpsUrlConnectionTransport : ModelHttpTransport {
    override fun openDownload(
        url: String,
        acceptHeader: String
    ): OpenedHttpDownload = openInternal(url, startByte = 0L, acceptHeader = acceptHeader)

    override fun openResumableDownload(
        url: String,
        startByte: Long,
        acceptHeader: String
    ): OpenedHttpDownload = openInternal(url, startByte = startByte.coerceAtLeast(0L), acceptHeader = acceptHeader)

    private fun openInternal(
        url: String,
        startByte: Long,
        acceptHeader: String
    ): OpenedHttpDownload {
        var currentUrl = parseHttpsUrl(url)
        var redirectsRemaining = MAX_REDIRECTS

        while (true) {
            val connection = (currentUrl.openConnection() as? HttpURLConnection)
                ?: throw IOException("Unsupported URL connection for $currentUrl")
            connection.instanceFollowRedirects = false
            connection.requestMethod = "GET"
            connection.connectTimeout = CONNECT_TIMEOUT_MS
            connection.readTimeout = READ_TIMEOUT_MS
            connection.setRequestProperty("User-Agent", USER_AGENT)
            connection.setRequestProperty("Accept", acceptHeader)
            if (startByte > 0L) {
                connection.setRequestProperty("Range", "bytes=$startByte-")
            }

            val statusCode: Int
            try {
                connection.connect()
                statusCode = connection.responseCode
            } catch (t: Throwable) {
                connection.disconnect()
                throw t
            }

            if (statusCode in REDIRECT_CODES) {
                val location = connection.getHeaderField("Location")
                connection.disconnect()
                if (location.isNullOrBlank()) {
                    throw IOException("Redirect ($statusCode) missing Location header")
                }
                if (redirectsRemaining <= 0) {
                    throw IOException("Too many redirects while downloading model")
                }
                redirectsRemaining--
                val resolved = URL(currentUrl, location)
                if (!resolved.protocol.equals("https", ignoreCase = true)) {
                    throw IOException("Refusing non-HTTPS redirect to ${resolved.protocol}://")
                }
                currentUrl = resolved
                continue
            }

            if (statusCode == 416) {
                connection.disconnect()
                throw RangeNotSatisfiableException("Remote server returned HTTP 416 for offset $startByte")
            }

            if (statusCode !in 200..299) {
                val errDetail = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText().take(200) }
                }.getOrNull()
                connection.disconnect()
                val suffix = errDetail?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
                throw IOException("HTTP $statusCode while downloading model$suffix")
            }

            val isPartial = statusCode == HttpURLConnection.HTTP_PARTIAL && startByte > 0L
            val contentLength = connection.contentLengthLong
            val totalLength = if (isPartial) {
                parseTotalFromContentRange(connection.getHeaderField("Content-Range"))
                    ?: if (contentLength > 0L) startByte + contentLength else -1L
            } else {
                contentLength
            }
            val dispositionName = parseContentDispositionFilename(connection.getHeaderField("Content-Disposition"))
            val pathName = currentUrl.path.substringAfterLast('/').takeIf { it.isNotBlank() }
            val inputStream = connection.inputStream

            return OpenedHttpDownload(
                contentLength = contentLength,
                suggestedFileName = dispositionName ?: pathName,
                stream = inputStream,
                closeAction = { connection.disconnect() },
                isPartialContent = isPartial,
                totalContentLength = totalLength
            )
        }
    }

    private fun parseTotalFromContentRange(header: String?): Long? {
        if (header.isNullOrBlank()) return null
        val totalPart = header.substringAfter('/', "").trim()
        return totalPart.takeIf { it != "*" }?.toLongOrNull()?.takeIf { it > 0L }
    }

    private fun parseHttpsUrl(rawUrl: String): URL {
        val trimmed = rawUrl.trim()
        val parsed = runCatching { URL(trimmed) }.getOrElse {
            throw IllegalArgumentException("Invalid download URL")
        }
        if (!parsed.protocol.equals("https", ignoreCase = true)) {
            throw IllegalArgumentException("Only HTTPS download URLs are permitted")
        }
        if (parsed.host.isNullOrBlank()) {
            throw IllegalArgumentException("Download URL is missing a host")
        }
        return parsed
    }

    private fun parseContentDispositionFilename(header: String?): String? {
        if (header.isNullOrBlank()) return null
        val match = Regex("""filename\*?=(?:UTF-8'')?"?([^";\r\n]+)"?""", RegexOption.IGNORE_CASE)
            .find(header)
        return match?.groupValues?.getOrNull(1)?.trim()?.takeIf { it.isNotBlank() }
    }

    companion object {
        private const val MAX_REDIRECTS = 8
        private const val CONNECT_TIMEOUT_MS = 15_000
        private const val READ_TIMEOUT_MS = 30_000
        private const val USER_AGENT = "CactusLocalChat/1.0 (Android)"
        private val REDIRECT_CODES = setOf(301, 302, 303, 307, 308)
    }
}

/**
 * Handles explicit user-initiated HTTPS model downloads into private internal storage (`filesDir/models/`).
 * Keeps chat/OCR inference strictly offline and reuses [CactusInferenceRepository.installModelFromStream]
 * for atomic temp-file writes, SHA-256 computation, and `mmap` handle safety.
 */
class ModelDownloader(
    private val repository: CactusInferenceRepository,
    private val thermalGuard: ThermalBatteryGuard,
    private val transport: ModelHttpTransport = HttpsUrlConnectionTransport(),
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val onBackgroundDownloadActive: (Boolean) -> Unit = {}
) {
    private val _progress = MutableStateFlow<Map<ModelVariant, ModelDownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<ModelVariant, ModelDownloadProgress>> = _progress.asStateFlow()

    private val activeJobs = ConcurrentHashMap<ModelVariant, Job>()
    private val pausedVariants: MutableSet<ModelVariant> = Collections.synchronizedSet(mutableSetOf())
    private val completionCallbacks = ConcurrentHashMap<ModelVariant, suspend (ModelImportResult) -> Unit>()

    fun presetsFor(variant: ModelVariant): List<ModelDownloadPreset> {
        return DEFAULT_PRESETS.filter { it.variant == variant }
    }

    fun startDownload(
        variant: ModelVariant,
        url: String,
        preferredFileName: String? = null,
        onCompleted: suspend (ModelImportResult) -> Unit = {}
    ) {
        val trimmedUrl = url.trim()
        if (trimmedUrl.isBlank()) {
            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.ERROR,
                    errorMessage = "Enter a valid HTTPS model URL"
                )
            )
            return
        }

        val thermal = thermalGuard.state.value
        if (thermal.shouldPauseGeneration || thermal.shouldUnloadModels) {
            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.ERROR,
                    downloadUrl = trimmedUrl,
                    errorMessage = "Device is cooling down; wait until thermal status drops before downloading."
                )
            )
            return
        }

        pausedVariants.remove(variant)
        activeJobs[variant]?.cancel()
        completionCallbacks[variant] = onCompleted

        val job = scope.launch(start = CoroutineStart.LAZY) {
            val result = performDownload(variant, trimmedUrl, preferredFileName)
            onCompleted(result)
        }
        activeJobs[variant] = job
        job.invokeOnCompletion {
            if (activeJobs.remove(variant, job) && activeJobs.isEmpty()) {
                onBackgroundDownloadActive(false)
            }
        }
        onBackgroundDownloadActive(true)
        job.start()
    }

    fun pauseDownload(variant: ModelVariant) {
        val current = _progress.value[variant]
        if (activeJobs[variant] == null && current?.status != ModelDownloadStatus.DOWNLOADING) {
            return
        }
        pausedVariants.add(variant)
        activeJobs.remove(variant)?.cancel()
        if (activeJobs.isEmpty()) {
            onBackgroundDownloadActive(false)
        }
        if (current != null) {
            updateProgress(
                variant,
                current.copy(
                    status = ModelDownloadStatus.PAUSED,
                    errorMessage = null
                )
            )
        }
    }

    fun pauseAllDownloads() {
        val variants = activeJobs.keys.toList()
        variants.forEach { variant -> pauseDownload(variant) }
    }

    fun resumeDownload(
        variant: ModelVariant,
        onCompleted: (suspend (ModelImportResult) -> Unit)? = null
    ): Boolean {
        val current = _progress.value[variant]
        val url = current?.downloadUrl?.takeIf { it.isNotBlank() } ?: return false
        val callback = onCompleted ?: completionCallbacks[variant] ?: {}
        startDownload(
            variant = variant,
            url = url,
            preferredFileName = current.fileName,
            onCompleted = callback
        )
        return true
    }

    fun cancelDownload(variant: ModelVariant) {
        pausedVariants.remove(variant)
        completionCallbacks.remove(variant)
        activeJobs.remove(variant)?.cancel()
        if (activeJobs.isEmpty()) {
            onBackgroundDownloadActive(false)
        }
        clearPartialDownloads(variant)
        updateProgress(
            variant,
            ModelDownloadProgress(
                variant = variant,
                status = ModelDownloadStatus.CANCELLED,
                errorMessage = "Download cancelled"
            )
        )
    }

    fun cancelAllDownloads() {
        val variants = (activeJobs.keys + _progress.value.filterValues {
            it.status == ModelDownloadStatus.DOWNLOADING || it.status == ModelDownloadStatus.PAUSED
        }.keys).toSet()
        variants.forEach { variant -> cancelDownload(variant) }
    }

    suspend fun performDownload(
        variant: ModelVariant,
        url: String,
        preferredFileName: String? = null
    ): ModelImportResult = withContext(ioDispatcher) {
        var opened: OpenedHttpDownload? = null
        var currentFileName: String? = preferredFileName
        var resumedOffset = 0L
        var totalExpected = -1L

        try {
            val partialDir = repository.partialDownloadDirFor(variant)
            val existingPartCandidate = findMatchingPartialFile(partialDir, preferredFileName, url)
            val existingBytes = existingPartCandidate?.length()?.takeIf { it > 0L } ?: 0L
            resumedOffset = existingBytes

            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.DOWNLOADING,
                    fileName = preferredFileName,
                    downloadUrl = url,
                    bytesDownloaded = existingBytes,
                    totalBytes = -1L
                )
            )

            val httpDownload = try {
                if (existingBytes > 0L) {
                    transport.openResumableDownload(url, startByte = existingBytes)
                } else {
                    transport.openDownload(url)
                }
            } catch (_: RangeNotSatisfiableException) {
                clearPartialDownloads(variant)
                resumedOffset = 0L
                transport.openDownload(url)
            }
            opened = httpDownload

            val resolvedName = preferredFileName?.takeIf { it.isNotBlank() }
                ?: httpDownload.suggestedFileName?.takeIf {
                    it.substringAfterLast('.', "").lowercase(Locale.US) in CactusInferenceRepository.RECOGNIZED_MODEL_EXTENSIONS
                }
                ?: url.substringBefore('?').substringAfterLast('/').takeIf {
                    it.substringAfterLast('.', "").lowercase(Locale.US) in CactusInferenceRepository.RECOGNIZED_MODEL_EXTENSIONS
                }
                ?: variant.expectedFilenames.first()
            currentFileName = resolvedName

            if (!partialDir.exists() && !partialDir.mkdirs()) {
                throw IOException("Unable to create partial download directory ${partialDir.absolutePath}")
            }

            val partFile = File(partialDir, "$resolvedName.part")
            val metaFile = File(partialDir, "$resolvedName.meta")

            val appendToExisting = httpDownload.isPartialContent && partFile.isFile && partFile.length() == existingBytes && existingBytes > 0L
            val initialBytes = if (appendToExisting) existingBytes else 0L
            resumedOffset = initialBytes
            totalExpected = if (httpDownload.totalContentLength > 0L) {
                httpDownload.totalContentLength
            } else {
                httpDownload.contentLength
            }

            if (!appendToExisting) {
                partFile.delete()
            }
            metaFile.writeText(url)

            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.DOWNLOADING,
                    fileName = resolvedName,
                    downloadUrl = url,
                    bytesDownloaded = initialBytes,
                    totalBytes = totalExpected
                )
            )

            var totalWritten = initialBytes
            var lastEmitMs = 0L
            var lastEmitBytes = initialBytes

            httpDownload.stream.use { input ->
                FileOutputStream(partFile, appendToExisting).use { output ->
                    val buffer = ByteArray(STREAM_BUFFER_SIZE)
                    while (true) {
                        if (!coroutineContext[Job]!!.isActive) {
                            throw CancellationException("Download cancelled")
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        totalWritten += read
                        resumedOffset = totalWritten

                        val now = clockMs()
                        if ((now - lastEmitMs) >= PROGRESS_INTERVAL_MS || (totalWritten - lastEmitBytes) >= PROGRESS_BYTES_STEP) {
                            lastEmitMs = now
                            lastEmitBytes = totalWritten
                            updateProgress(
                                variant,
                                ModelDownloadProgress(
                                    variant = variant,
                                    status = ModelDownloadStatus.DOWNLOADING,
                                    fileName = resolvedName,
                                    downloadUrl = url,
                                    bytesDownloaded = totalWritten,
                                    totalBytes = totalExpected
                                )
                            )
                        }
                    }
                    output.flush()
                }
            }

            if (!coroutineContext[Job]!!.isActive) {
                throw CancellationException("Download cancelled")
            }

            val importResult = repository.installPreparedModelFile(
                targetVariant = variant,
                rawFileName = resolvedName,
                preparedFile = partFile,
                expectedSha256 = null
            )
            metaFile.delete()

            when (importResult) {
                is ModelImportResult.Success -> {
                    clearPartialDownloads(variant)
                    updateProgress(
                        variant,
                        ModelDownloadProgress(
                            variant = variant,
                            status = ModelDownloadStatus.COMPLETED,
                            fileName = importResult.info.fileName,
                            downloadUrl = url,
                            bytesDownloaded = importResult.info.sizeBytes,
                            totalBytes = importResult.info.sizeBytes
                        )
                    )
                }
                is ModelImportResult.Failure -> {
                    updateProgress(
                        variant,
                        ModelDownloadProgress(
                            variant = variant,
                            status = ModelDownloadStatus.ERROR,
                            fileName = resolvedName,
                            downloadUrl = url,
                            errorMessage = importResult.reason
                        )
                    )
                }
            }
            importResult
        } catch (ce: CancellationException) {
            if (pausedVariants.remove(variant)) {
                updateProgress(
                    variant,
                    ModelDownloadProgress(
                        variant = variant,
                        status = ModelDownloadStatus.PAUSED,
                        fileName = currentFileName,
                        downloadUrl = url,
                        bytesDownloaded = resumedOffset,
                        totalBytes = totalExpected
                    )
                )
            } else {
                clearPartialDownloads(variant)
                updateProgress(
                    variant,
                    ModelDownloadProgress(
                        variant = variant,
                        status = ModelDownloadStatus.CANCELLED,
                        errorMessage = "Download cancelled"
                    )
                )
            }
            throw ce
        } catch (t: Throwable) {
            val reason = t.message ?: "Download failed"
            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.ERROR,
                    fileName = currentFileName,
                    downloadUrl = url,
                    bytesDownloaded = resumedOffset,
                    totalBytes = totalExpected,
                    errorMessage = reason
                )
            )
            ModelImportResult.Failure(reason)
        } finally {
            runCatching { opened?.stream?.close() }
            runCatching { opened?.closeAction?.invoke() }
        }
    }

    private fun findMatchingPartialFile(
        partialDir: File,
        preferredFileName: String?,
        url: String
    ): File? {
        if (!partialDir.isDirectory) return null
        if (!preferredFileName.isNullOrBlank()) {
            val part = File(partialDir, "$preferredFileName.part")
            val meta = File(partialDir, "$preferredFileName.meta")
            if (part.isFile && part.length() > 0L && meta.isFile && meta.readText().trim() == url) {
                return part
            }
        }
        val metas = partialDir.listFiles()?.filter { it.isFile && it.name.endsWith(".meta") }.orEmpty()
        for (meta in metas) {
            if (meta.readText().trim() == url) {
                val baseName = meta.name.removeSuffix(".meta")
                val part = File(partialDir, "$baseName.part")
                if (part.isFile && part.length() > 0L) {
                    return part
                }
            }
        }
        return null
    }

    private fun clearPartialDownloads(variant: ModelVariant) {
        val partialDir = repository.partialDownloadDirFor(variant)
        if (!partialDir.isDirectory) return
        partialDir.listFiles()?.forEach { it.delete() }
        partialDir.delete()
    }

    private fun updateProgress(variant: ModelVariant, state: ModelDownloadProgress) {
        _progress.update { current ->
            current + (variant to state)
        }
    }

    companion object {
        private const val PROGRESS_INTERVAL_MS = 150L
        private const val PROGRESS_BYTES_STEP = 256L * 1024L
        private const val STREAM_BUFFER_SIZE = 64 * 1024

        val DEFAULT_PRESETS: List<ModelDownloadPreset> = listOf(
            ModelDownloadPreset(
                variant = ModelVariant.GEMMA_4_E4B,
                label = "Gemma 4 E4B (Unsloth Q4_K_M GGUF)",
                fileName = "gemma-4-E4B-it-Q4_K_M.gguf",
                url = "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/gemma-4-E4B-it-Q4_K_M.gguf",
                approxSizeLabel = "~5.3 GB"
            ),
            ModelDownloadPreset(
                variant = ModelVariant.GEMMA_4_E4B,
                label = "E4B Vision Projector (mmproj-BF16)",
                fileName = "mmproj-BF16.gguf",
                url = "https://huggingface.co/unsloth/gemma-4-E4B-it-GGUF/resolve/main/mmproj-BF16.gguf",
                approxSizeLabel = "~0.9 GB"
            ),
            ModelDownloadPreset(
                variant = ModelVariant.GEMMA_4_E2B,
                label = "Gemma 4 E2B Hybrid (Cactus Q4_K_M)",
                fileName = "gemma-4-e2b-it-hybrid-Q4_K_M.gguf",
                url = "https://huggingface.co/Cactus-Compute/gemma-4-e2b-it-hybrid-GGUF/resolve/main/gemma-4-e2b-it-hybrid-Q4_K_M.gguf",
                approxSizeLabel = "~1.9 GB"
            ),
            ModelDownloadPreset(
                variant = ModelVariant.GEMMA_4_E2B,
                label = "Gemma 4 E2B Standard (Unsloth Q4_K_M)",
                fileName = "gemma-4-E2B-it-Q4_K_M.gguf",
                url = "https://huggingface.co/unsloth/gemma-4-E2B-it-GGUF/resolve/main/gemma-4-E2B-it-Q4_K_M.gguf",
                approxSizeLabel = "~1.9 GB"
            ),
            ModelDownloadPreset(
                variant = ModelVariant.MIRAGE,
                label = "Cactus Mirage (.cact)",
                fileName = "mirage.cact",
                url = "https://huggingface.co/Cactus-Compute/mirage/resolve/main/mirage.cact",
                approxSizeLabel = "~22 MB"
            )
        )
    }
}
