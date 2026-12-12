package com.cactus.localchat.data

import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.net.Uri
import android.provider.DocumentsContract
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.ProcessLifecycleOwner
import com.cactus.localchat.model.AutoUpdateConfig
import com.cactus.localchat.model.AutoUpdateState
import com.cactus.localchat.model.AutoUpdateStatus
import com.cactus.localchat.model.ModelImportResult
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.thermal.ThermalBatteryGuard
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale

data class LocalDocumentEntry(
    val id: String,
    val name: String,
    val isDirectory: Boolean,
    val sizeBytes: Long = 0L,
    val lastModifiedMs: Long = 0L,
    val parentVariantHint: ModelVariant? = null
)

interface OfflineUpdateSource {
    fun listEntries(treeUri: String): List<LocalDocumentEntry>
    fun openInputStream(treeUri: String, entry: LocalDocumentEntry): InputStream?
    fun resolveFolderLabel(treeUri: String): String
}

/**
 * Reads user-granted SAF folders via [DocumentsContract] using strictly local Android storage APIs.
 * Zero network permissions or network clients are used.
 */
class SafTreeUpdateSource(
    context: Context
) : OfflineUpdateSource {
    private val appContext: Context = context.applicationContext

    override fun listEntries(treeUri: String): List<LocalDocumentEntry> {
        val rootUri = Uri.parse(treeUri)
        val rootDocId = DocumentsContract.getTreeDocumentId(rootUri)
        val results = mutableListOf<LocalDocumentEntry>()
        val topLevel = queryChildren(rootUri, rootDocId, variantHint = null)

        for (entry in topLevel) {
            if (entry.isDirectory) {
                val hint = matchVariantFromName(entry.name)
                if (hint != null) {
                    results.addAll(queryChildren(rootUri, entry.id, variantHint = hint))
                }
            } else {
                results.add(entry)
            }
        }
        return results
    }

    override fun openInputStream(treeUri: String, entry: LocalDocumentEntry): InputStream? {
        val rootUri = Uri.parse(treeUri)
        val docUri = DocumentsContract.buildDocumentUriUsingTree(rootUri, entry.id)
        return appContext.contentResolver.openInputStream(docUri)
    }

    override fun resolveFolderLabel(treeUri: String): String {
        val parsed = runCatching { Uri.parse(treeUri) }.getOrNull() ?: return treeUri
        val docId = runCatching { DocumentsContract.getTreeDocumentId(parsed) }.getOrNull()
        return docId?.substringAfter(':')?.takeIf { it.isNotBlank() }
            ?: parsed.lastPathSegment
            ?: treeUri
    }

    private fun queryChildren(
        treeUri: Uri,
        parentDocId: String,
        variantHint: ModelVariant?
    ): List<LocalDocumentEntry> {
        val childrenUri = DocumentsContract.buildChildDocumentsUriUsingTree(treeUri, parentDocId)
        val projection = arrayOf(
            DocumentsContract.Document.COLUMN_DOCUMENT_ID,
            DocumentsContract.Document.COLUMN_DISPLAY_NAME,
            DocumentsContract.Document.COLUMN_MIME_TYPE,
            DocumentsContract.Document.COLUMN_SIZE,
            DocumentsContract.Document.COLUMN_LAST_MODIFIED
        )
        val entries = mutableListOf<LocalDocumentEntry>()
        try {
            appContext.contentResolver.query(childrenUri, projection, null, null, null)?.use { cursor ->
                val idIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DOCUMENT_ID)
                val nameIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_DISPLAY_NAME)
                val mimeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_MIME_TYPE)
                val sizeIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_SIZE)
                val modIdx = cursor.getColumnIndex(DocumentsContract.Document.COLUMN_LAST_MODIFIED)

                while (cursor.moveToNext()) {
                    val docId = if (idIdx >= 0) cursor.getString(idIdx) else null
                    val name = if (nameIdx >= 0) cursor.getString(nameIdx) else null
                    if (docId.isNullOrBlank() || name.isNullOrBlank()) continue
                    val mime = if (mimeIdx >= 0) cursor.getString(mimeIdx) else ""
                    val isDir = mime == DocumentsContract.Document.MIME_TYPE_DIR
                    val size = if (sizeIdx >= 0 && !cursor.isNull(sizeIdx)) cursor.getLong(sizeIdx) else 0L
                    val modified = if (modIdx >= 0 && !cursor.isNull(modIdx)) cursor.getLong(modIdx) else 0L
                    entries.add(
                        LocalDocumentEntry(
                            id = docId,
                            name = name,
                            isDirectory = isDir,
                            sizeBytes = size,
                            lastModifiedMs = modified,
                            parentVariantHint = variantHint
                        )
                    )
                }
            }
        } catch (_: SecurityException) {
            return emptyList()
        } catch (_: Throwable) {
            return emptyList()
        }
        return entries
    }

    companion object {
        fun matchVariantFromName(rawName: String): ModelVariant? {
            val lower = rawName.lowercase(Locale.US)
            return when {
                lower == "gemma-4-e4b" || lower.contains("e4b") -> ModelVariant.GEMMA_4_E4B
                lower == "gemma-4-e2b" || lower.contains("e2b") -> ModelVariant.GEMMA_4_E2B
                lower == "mirage" || lower.contains("mirage") -> ModelVariant.MIRAGE
                else -> null
            }
        }
    }
}

private data class ManifestEntry(
    val filename: String,
    val expectedSha256: String?
)

/**
 * Offline, zero-network model updater that watches a user-granted local SAF directory
 * for newer `.cact` / `.gguf` / `.safetensors` / `.litertlm` files and optional
 * `manifest.json` or `.sha256` sidecar files.
 */
class LocalModelAutoUpdater(
    private val context: Context,
    private val repository: CactusInferenceRepository,
    private val thermalGuard: ThermalBatteryGuard,
    private val updateSource: OfflineUpdateSource = SafTreeUpdateSource(context),
    private val scope: CoroutineScope,
    private val processLifecycle: Lifecycle = ProcessLifecycleOwner.get().lifecycle,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val prefs: SharedPreferences = context.applicationContext.getSharedPreferences(
        PREFS_NAME,
        Context.MODE_PRIVATE
    )
) {
    private val checkMutex = Mutex()
    private val schedulerLock = Any()
    private var periodicJob: Job? = null

    private val _config = MutableStateFlow(loadPersistedConfig())
    val config: StateFlow<AutoUpdateConfig> = _config.asStateFlow()

    private val _state = MutableStateFlow(
        AutoUpdateState(
            lastCheckedAtMs = prefs.getLong(KEY_LAST_CHECKED_MS, -1L).takeIf { it > 0L }
        )
    )
    val state: StateFlow<AutoUpdateState> = _state.asStateFlow()

    private var isGeneratingCheck: () -> Boolean = { false }
    private var onModelsUpdatedCallback: suspend (List<ModelVariant>) -> Unit = {}

    private val lifecycleObserver = LifecycleEventObserver { _, event ->
        when (event) {
            Lifecycle.Event.ON_START -> onForegroundStarted()
            Lifecycle.Event.ON_STOP -> stopPeriodicLoop()
            else -> Unit
        }
    }

    init {
        processLifecycle.addObserver(lifecycleObserver)
        startPeriodicLoopIfNeeded()
    }

    fun bindCallbacks(
        isGenerating: () -> Boolean,
        onModelsUpdated: suspend (List<ModelVariant>) -> Unit
    ) {
        isGeneratingCheck = isGenerating
        onModelsUpdatedCallback = onModelsUpdated
    }

    fun setWatchFolderUri(treeUri: Uri): AutoUpdateConfig {
        try {
            context.contentResolver.takePersistableUriPermission(
                treeUri,
                Intent.FLAG_GRANT_READ_URI_PERMISSION
            )
        } catch (_: SecurityException) {
            // Non-persistable URI (e.g. test content/file provider); continue with URI string.
        }
        val uriString = treeUri.toString()
        val label = updateSource.resolveFolderLabel(uriString)
        val updated = _config.value.copy(
            watchFolderUri = uriString,
            watchFolderLabel = label
        )
        saveConfig(updated)
        _config.value = updated
        startPeriodicLoopIfNeeded()
        return updated
    }

    fun clearWatchFolder() {
        val updated = _config.value.copy(
            watchFolderUri = null,
            watchFolderLabel = null
        )
        saveConfig(updated)
        _config.value = updated
        stopPeriodicLoop()
        _state.value = AutoUpdateState(status = AutoUpdateStatus.IDLE)
    }

    fun setAutoUpdateEnabled(enabled: Boolean) {
        val updated = _config.value.copy(enabled = enabled)
        saveConfig(updated)
        _config.value = updated
        if (enabled) {
            startPeriodicLoopIfNeeded()
        } else {
            stopPeriodicLoop()
        }
    }

    fun setPeriodicCheckEnabled(enabled: Boolean) {
        val updated = _config.value.copy(periodicCheckEnabled = enabled)
        saveConfig(updated)
        _config.value = updated
        if (enabled) {
            startPeriodicLoopIfNeeded()
        } else {
            stopPeriodicLoop()
        }
    }

    suspend fun checkForUpdatesIfDue(force: Boolean = false): AutoUpdateState {
        val cfg = _config.value
        if (cfg.watchFolderUri.isNullOrBlank()) {
            val idle = AutoUpdateState(
                status = AutoUpdateStatus.IDLE,
                lastCheckedAtMs = _state.value.lastCheckedAtMs,
                message = if (force) "Select a local watch folder to check for offline model updates." else null
            )
            _state.value = idle
            return idle
        }
        if (!force && !cfg.enabled) {
            return _state.value
        }

        val intervalMs = if (force) 0L else cfg.checkIntervalHours.coerceAtLeast(1) * 3_600_000L
        return runUpdateScan(cfg.watchFolderUri, minIntervalMs = intervalMs)
    }

    suspend fun checkOnLaunchOrSettings(): AutoUpdateState {
        val cfg = _config.value
        if (!cfg.enabled || cfg.watchFolderUri.isNullOrBlank()) {
            return _state.value
        }
        return runUpdateScan(cfg.watchFolderUri, minIntervalMs = LAUNCH_DEBOUNCE_MS)
    }

    private suspend fun runUpdateScan(
        treeUri: String,
        minIntervalMs: Long = 0L
    ): AutoUpdateState = withContext(ioDispatcher) {
        checkMutex.withLock {
            if (minIntervalMs > 0L) {
                val lastChecked = _state.value.lastCheckedAtMs ?: 0L
                if (lastChecked > 0L && (clockMs() - lastChecked) < minIntervalMs) {
                    return@withLock _state.value
                }
            }
            val thermal = thermalGuard.state.value
            if (thermal.shouldPauseGeneration || thermal.shouldUnloadModels) {
                val skipped = _state.value.copy(
                    status = AutoUpdateStatus.SKIPPED_THERMAL,
                    message = "Offline auto-update deferred while device is cooling down."
                )
                _state.value = skipped
                return@withLock skipped
            }

            if (isGeneratingCheck()) {
                val skipped = _state.value.copy(
                    status = AutoUpdateStatus.IDLE,
                    message = "Offline auto-update deferred while generation is active."
                )
                _state.value = skipped
                return@withLock skipped
            }

            _state.value = _state.value.copy(
                status = AutoUpdateStatus.CHECKING,
                message = "Scanning local folder for model updates..."
            )

            val entries = updateSource.listEntries(treeUri)
            if (entries.isEmpty()) {
                val checkedAt = clockMs()
                persistLastChecked(checkedAt)
                val upToDate = AutoUpdateState(
                    status = AutoUpdateStatus.UP_TO_DATE,
                    lastCheckedAtMs = checkedAt,
                    message = "No model files found in local watch folder."
                )
                _state.value = upToDate
                return@withLock upToDate
            }

            val manifestMap = readManifest(treeUri, entries)
            val sidecarShas = readSidecarSha256Map(treeUri, entries)
            val installedMap = repository.getAllModelStorageInfo().associateBy { it.variant }

            val updatedVariants = mutableListOf<ModelVariant>()
            val failures = mutableListOf<String>()

            for (variant in ModelVariant.entries) {
                val manifestSpec = manifestMap[variant]
                val candidate = findCandidateEntry(variant, entries, manifestSpec) ?: continue

                val candidateSha = computeStreamSha256 {
                    updateSource.openInputStream(treeUri, candidate)
                }
                if (candidateSha == null) {
                    failures.add("${variant.displayName}: unreadable file ${candidate.name}")
                    continue
                }

                val expectedSha = manifestSpec?.expectedSha256
                    ?: sidecarShas[candidate.name.lowercase(Locale.US)]
                if (expectedSha != null && !expectedSha.equals(candidateSha, ignoreCase = true)) {
                    failures.add("${variant.displayName}: SHA-256 mismatch for ${candidate.name}")
                    continue
                }

                val current = installedMap[variant]
                val alreadyCurrent = current?.isInstalled == true &&
                    current.sha256?.equals(candidateSha, ignoreCase = true) == true &&
                    current.fileName == candidate.name
                if (alreadyCurrent) {
                    continue
                }

                val importResult = repository.installModelFromStream(
                    targetVariant = variant,
                    rawFileName = candidate.name,
                    expectedSha256 = expectedSha ?: candidateSha,
                    openInputStream = { updateSource.openInputStream(treeUri, candidate) }
                )
                when (importResult) {
                    is ModelImportResult.Success -> updatedVariants.add(variant)
                    is ModelImportResult.Failure -> failures.add("${variant.displayName}: ${importResult.reason}")
                }
            }

            val checkedAt = clockMs()
            persistLastChecked(checkedAt)

            if (updatedVariants.isNotEmpty()) {
                onModelsUpdatedCallback(updatedVariants)
            }

            val finalState = when {
                failures.isNotEmpty() && updatedVariants.isEmpty() -> AutoUpdateState(
                    status = AutoUpdateStatus.ERROR,
                    lastCheckedAtMs = checkedAt,
                    updatedVariants = emptyList(),
                    message = failures.joinToString("; ")
                )
                updatedVariants.isNotEmpty() -> {
                    val names = updatedVariants.joinToString(", ") { it.displayName }
                    val suffix = if (failures.isNotEmpty()) " (${failures.joinToString("; ")})" else ""
                    AutoUpdateState(
                        status = AutoUpdateStatus.UPDATED,
                        lastCheckedAtMs = checkedAt,
                        updatedVariants = updatedVariants,
                        message = "Updated $names offline$suffix"
                    )
                }
                else -> AutoUpdateState(
                    status = AutoUpdateStatus.UP_TO_DATE,
                    lastCheckedAtMs = checkedAt,
                    updatedVariants = emptyList(),
                    message = "All local models are up to date."
                )
            }
            _state.value = finalState
            finalState
        }
    }

    private fun readManifest(
        treeUri: String,
        entries: List<LocalDocumentEntry>
    ): Map<ModelVariant, ManifestEntry> {
        val manifestEntry = entries.firstOrNull {
            it.name.equals("manifest.json", ignoreCase = true) ||
                it.name.equals("cactus-models.json", ignoreCase = true)
        } ?: return emptyMap()

        val rawText = try {
            updateSource.openInputStream(treeUri, manifestEntry)
                ?.bufferedReader()
                ?.use { it.readText() }
                ?: return emptyMap()
        } catch (_: Throwable) {
            return emptyMap()
        }

        val parsed = mutableMapOf<ModelVariant, ManifestEntry>()
        try {
            val root = JSONObject(rawText)
            val modelsNode = root.opt("models") ?: root
            when (modelsNode) {
                is JSONObject -> {
                    for (variant in ModelVariant.entries) {
                        val obj = modelsNode.optJSONObject(variant.id)
                            ?: modelsNode.optJSONObject(variant.dirName)
                            ?: continue
                        val filename = obj.optString("filename", "").takeIf {
                            it.isNotBlank() && !obj.isNull("filename")
                        } ?: continue
                        val sha = obj.optString("sha256", "").takeIf {
                            it.isNotBlank() && !obj.isNull("sha256")
                        }?.lowercase(Locale.US)
                        parsed[variant] = ManifestEntry(filename = filename, expectedSha256 = sha)
                    }
                }
                is JSONArray -> {
                    for (i in 0 until modelsNode.length()) {
                        val obj = modelsNode.optJSONObject(i) ?: continue
                        val variantKey = obj.optString("variant", "")
                        val variant = ModelVariant.entries.firstOrNull {
                            it.id.equals(variantKey, ignoreCase = true) ||
                                it.dirName.equals(variantKey, ignoreCase = true)
                        } ?: continue
                        val filename = obj.optString("filename", "").takeIf {
                            it.isNotBlank() && !obj.isNull("filename")
                        } ?: continue
                        val sha = obj.optString("sha256", "").takeIf {
                            it.isNotBlank() && !obj.isNull("sha256")
                        }?.lowercase(Locale.US)
                        parsed[variant] = ManifestEntry(filename = filename, expectedSha256 = sha)
                    }
                }
            }
        } catch (_: Throwable) {
            return emptyMap()
        }
        return parsed
    }

    private fun readSidecarSha256Map(
        treeUri: String,
        entries: List<LocalDocumentEntry>
    ): Map<String, String> {
        val result = mutableMapOf<String, String>()
        for (entry in entries) {
            if (!entry.name.endsWith(".sha256", ignoreCase = true)) continue
            val targetName = entry.name.removeSuffix(".sha256").lowercase(Locale.US)
            val raw = try {
                updateSource.openInputStream(treeUri, entry)
                    ?.bufferedReader()
                    ?.use { it.readText() }
                    ?.trim()
            } catch (_: Throwable) {
                null
            } ?: continue
            val hex = raw.split(Regex("\\s+")).firstOrNull()
                ?.lowercase(Locale.US)
                ?.takeIf { it.length == 64 && it.all { c -> c in '0'..'9' || c in 'a'..'f' } }
                ?: continue
            result[targetName] = hex
        }
        return result
    }

    private fun findCandidateEntry(
        variant: ModelVariant,
        entries: List<LocalDocumentEntry>,
        manifestSpec: ManifestEntry?
    ): LocalDocumentEntry? {
        val modelEntries = entries.filter { entry ->
            if (entry.isDirectory || entry.name.startsWith(".")) return@filter false
            val ext = entry.name.substringAfterLast('.', "").lowercase(Locale.US)
            ext in CactusInferenceRepository.RECOGNIZED_MODEL_EXTENSIONS &&
                !entry.name.lowercase(Locale.US).startsWith("mmproj")
        }
        if (manifestSpec != null) {
            return modelEntries.firstOrNull { entry ->
                entry.name.equals(manifestSpec.filename, ignoreCase = true) &&
                    (entry.parentVariantHint == null || entry.parentVariantHint == variant)
            }
        }

        val folderMatches = modelEntries.filter { it.parentVariantHint == variant }
        if (folderMatches.isNotEmpty()) {
            return folderMatches.maxByOrNull { it.lastModifiedMs }
        }

        return modelEntries
            .filter { entry ->
                entry.parentVariantHint == null &&
                    SafTreeUpdateSource.matchVariantFromName(entry.name) == variant
            }
            .maxByOrNull { it.lastModifiedMs }
    }

    private fun computeStreamSha256(openStream: () -> InputStream?): String? {
        return try {
            val stream = openStream() ?: return null
            val digest = MessageDigest.getInstance("SHA-256")
            stream.use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    val read = input.read(buffer)
                    if (read <= 0) break
                    digest.update(buffer, 0, read)
                }
            }
            digest.digest().joinToString("") { "%02x".format(Locale.US, it) }
        } catch (ce: CancellationException) {
            throw ce
        } catch (_: Throwable) {
            null
        }
    }

    private fun onForegroundStarted() {
        startPeriodicLoopIfNeeded()
        scope.launch {
            checkForUpdatesIfDue(force = false)
        }
    }

    private fun startPeriodicLoopIfNeeded() {
        synchronized(schedulerLock) {
            periodicJob?.cancel()
            periodicJob = null
            val cfg = _config.value
            if (!cfg.enabled || !cfg.periodicCheckEnabled || cfg.watchFolderUri.isNullOrBlank()) {
                return
            }
            val intervalMs = cfg.checkIntervalHours.coerceAtLeast(1) * 3_600_000L
            periodicJob = scope.launch {
                while (isActive) {
                    delay(intervalMs)
                    checkForUpdatesIfDue(force = false)
                }
            }
        }
    }

    private fun stopPeriodicLoop() {
        synchronized(schedulerLock) {
            periodicJob?.cancel()
            periodicJob = null
        }
    }

    private fun loadPersistedConfig(): AutoUpdateConfig {
        return AutoUpdateConfig(
            enabled = prefs.getBoolean(KEY_ENABLED, true),
            periodicCheckEnabled = prefs.getBoolean(KEY_PERIODIC_ENABLED, true),
            watchFolderUri = prefs.getString(KEY_WATCH_URI, null),
            watchFolderLabel = prefs.getString(KEY_WATCH_LABEL, null)
        )
    }

    private fun saveConfig(config: AutoUpdateConfig) {
        prefs.edit()
            .putBoolean(KEY_ENABLED, config.enabled)
            .putBoolean(KEY_PERIODIC_ENABLED, config.periodicCheckEnabled)
            .putString(KEY_WATCH_URI, config.watchFolderUri)
            .putString(KEY_WATCH_LABEL, config.watchFolderLabel)
            .apply()
    }

    private fun persistLastChecked(timestampMs: Long) {
        prefs.edit().putLong(KEY_LAST_CHECKED_MS, timestampMs).apply()
    }

    companion object {
        private const val PREFS_NAME = "cactus_local_updater_prefs"
        private const val KEY_ENABLED = "auto_update_enabled"
        private const val KEY_PERIODIC_ENABLED = "periodic_check_enabled"
        private const val KEY_WATCH_URI = "watch_folder_uri"
        private const val KEY_WATCH_LABEL = "watch_folder_label"
        private const val KEY_LAST_CHECKED_MS = "last_checked_at_ms"
        private const val LAUNCH_DEBOUNCE_MS = 5_000L
    }
}
