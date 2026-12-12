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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.FilterInputStream
import java.io.IOException
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.ConcurrentHashMap

data class OpenedHttpDownload(
    val contentLength: Long,
    val suggestedFileName: String?,
    val stream: InputStream,
    val closeAction: () -> Unit
)

interface ModelHttpTransport {
    fun openDownload(
        url: String,
        acceptHeader: String = "application/octet-stream, */*"
    ): OpenedHttpDownload
}

/**
 * Minimal HTTPS streaming transport using standard Android [HttpURLConnection].
 * Enforces HTTPS on initial URLs and all redirect hops (required for Hugging Face CDN redirects)
 * without introducing third-party networking libraries.
 */
class HttpsUrlConnectionTransport : ModelHttpTransport {
    override fun openDownload(
        url: String,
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

            if (statusCode !in 200..299) {
                val errDetail = runCatching {
                    connection.errorStream?.bufferedReader()?.use { it.readText().take(200) }
                }.getOrNull()
                connection.disconnect()
                val suffix = errDetail?.takeIf { it.isNotBlank() }?.let { ": $it" } ?: ""
                throw IOException("HTTP $statusCode while downloading model$suffix")
            }

            val contentLength = connection.contentLengthLong
            val dispositionName = parseContentDispositionFilename(connection.getHeaderField("Content-Disposition"))
            val pathName = currentUrl.path.substringAfterLast('/').takeIf { it.isNotBlank() }
            val inputStream = connection.inputStream

            return OpenedHttpDownload(
                contentLength = contentLength,
                suggestedFileName = dispositionName ?: pathName,
                stream = inputStream,
                closeAction = { connection.disconnect() }
            )
        }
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
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) {
    private val _progress = MutableStateFlow<Map<ModelVariant, ModelDownloadProgress>>(emptyMap())
    val progress: StateFlow<Map<ModelVariant, ModelDownloadProgress>> = _progress.asStateFlow()

    private val activeJobs = ConcurrentHashMap<ModelVariant, Job>()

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
                    errorMessage = "Device is cooling down; wait until thermal status drops before downloading."
                )
            )
            return
        }

        activeJobs[variant]?.cancel()

        val job = scope.launch {
            val result = performDownload(variant, trimmedUrl, preferredFileName)
            onCompleted(result)
        }
        activeJobs[variant] = job
        job.invokeOnCompletion {
            activeJobs.remove(variant, job)
        }
    }

    fun cancelDownload(variant: ModelVariant) {
        activeJobs.remove(variant)?.cancel()
        updateProgress(
            variant,
            ModelDownloadProgress(
                variant = variant,
                status = ModelDownloadStatus.CANCELLED,
                errorMessage = "Download cancelled"
            )
        )
    }

    suspend fun performDownload(
        variant: ModelVariant,
        url: String,
        preferredFileName: String? = null
    ): ModelImportResult = withContext(ioDispatcher) {
        var opened: OpenedHttpDownload? = null
        try {
            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.DOWNLOADING,
                    fileName = preferredFileName,
                    bytesDownloaded = 0L,
                    totalBytes = -1L
                )
            )

            val httpDownload = transport.openDownload(url)
            opened = httpDownload

            val resolvedName = preferredFileName?.takeIf { it.isNotBlank() }
                ?: httpDownload.suggestedFileName?.takeIf {
                    it.substringAfterLast('.', "").lowercase(Locale.US) in CactusInferenceRepository.RECOGNIZED_MODEL_EXTENSIONS
                }
                ?: url.substringBefore('?').substringAfterLast('/').takeIf {
                    it.substringAfterLast('.', "").lowercase(Locale.US) in CactusInferenceRepository.RECOGNIZED_MODEL_EXTENSIONS
                }
                ?: variant.expectedFilenames.first()

            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.DOWNLOADING,
                    fileName = resolvedName,
                    bytesDownloaded = 0L,
                    totalBytes = httpDownload.contentLength
                )
            )

            val trackedStream = ProgressTrackingInputStream(
                delegate = httpDownload.stream,
                isCancelled = { !coroutineContext[Job]!!.isActive },
                onBytesRead = { totalRead ->
                    updateProgress(
                        variant,
                        ModelDownloadProgress(
                            variant = variant,
                            status = ModelDownloadStatus.DOWNLOADING,
                            fileName = resolvedName,
                            bytesDownloaded = totalRead,
                            totalBytes = httpDownload.contentLength
                        )
                    )
                },
                clockMs = clockMs
            )

            val importResult = repository.installModelFromStream(
                targetVariant = variant,
                rawFileName = resolvedName,
                expectedSha256 = null,
                openInputStream = { trackedStream }
            )

            when (importResult) {
                is ModelImportResult.Success -> {
                    updateProgress(
                        variant,
                        ModelDownloadProgress(
                            variant = variant,
                            status = ModelDownloadStatus.COMPLETED,
                            fileName = importResult.info.fileName,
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
                            errorMessage = importResult.reason
                        )
                    )
                }
            }
            importResult
        } catch (ce: CancellationException) {
            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.CANCELLED,
                    errorMessage = "Download cancelled"
                )
            )
            throw ce
        } catch (t: Throwable) {
            val reason = t.message ?: "Download failed"
            updateProgress(
                variant,
                ModelDownloadProgress(
                    variant = variant,
                    status = ModelDownloadStatus.ERROR,
                    errorMessage = reason
                )
            )
            ModelImportResult.Failure(reason)
        } finally {
            runCatching { opened?.stream?.close() }
            runCatching { opened?.closeAction?.invoke() }
        }
    }

    private fun updateProgress(variant: ModelVariant, state: ModelDownloadProgress) {
        _progress.update { current ->
            current + (variant to state)
        }
    }

    private class ProgressTrackingInputStream(
        delegate: InputStream,
        private val isCancelled: () -> Boolean,
        private val onBytesRead: (Long) -> Unit,
        private val clockMs: () -> Long
    ) : FilterInputStream(delegate) {
        private var totalRead = 0L
        private var lastEmitMs = 0L
        private var lastEmitBytes = 0L

        override fun read(): Int {
            if (isCancelled()) throw CancellationException("Download cancelled")
            val byte = super.read()
            if (byte >= 0) {
                totalRead++
                maybeEmit()
            }
            return byte
        }

        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (isCancelled()) throw CancellationException("Download cancelled")
            val count = super.read(b, off, len)
            if (count > 0) {
                totalRead += count
                maybeEmit()
            }
            return count
        }

        private fun maybeEmit() {
            val now = clockMs()
            if ((now - lastEmitMs) >= PROGRESS_INTERVAL_MS || (totalRead - lastEmitBytes) >= PROGRESS_BYTES_STEP) {
                lastEmitMs = now
                lastEmitBytes = totalRead
                onBytesRead(totalRead)
            }
        }

        companion object {
            private const val PROGRESS_INTERVAL_MS = 150L
            private const val PROGRESS_BYTES_STEP = 256L * 1024L
        }
    }

    companion object {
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
