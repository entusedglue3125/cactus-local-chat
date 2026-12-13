package com.cactus.localchat.data

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.content.FileProvider
import com.cactus.localchat.model.AppUpdateState
import com.cactus.localchat.model.AppUpdateStatus
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.util.Locale

sealed interface ApkInstallLaunchResult {
    data object Launched : ApkInstallLaunchResult
    data object UnknownSourcesPermissionRequired : ApkInstallLaunchResult
    data class Failed(val reason: String) : ApkInstallLaunchResult
}

interface ApkInstaller {
    fun installApk(apkFile: File): ApkInstallLaunchResult
}

class AndroidApkInstaller(
    context: Context
) : ApkInstaller {
    private val appContext: Context = context.applicationContext

    override fun installApk(apkFile: File): ApkInstallLaunchResult {
        if (!apkFile.isFile || apkFile.length() <= 0L) {
            return ApkInstallLaunchResult.Failed("Downloaded APK file is missing or empty")
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
            !appContext.packageManager.canRequestPackageInstalls()
        ) {
            runCatching {
                val settingsIntent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${appContext.packageName}")
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                appContext.startActivity(settingsIntent)
            }
            return ApkInstallLaunchResult.UnknownSourcesPermissionRequired
        }

        return try {
            val contentUri = FileProvider.getUriForFile(
                appContext,
                "${appContext.packageName}.fileprovider",
                apkFile
            )
            val installIntent = Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(contentUri, "application/vnd.android.package-archive")
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            appContext.startActivity(installIntent)
            ApkInstallLaunchResult.Launched
        } catch (t: Throwable) {
            ApkInstallLaunchResult.Failed(t.message ?: "Unable to launch Android package installer")
        }
    }
}

/**
 * In-app APK self-updater backed by GitHub Releases (`entusedglue3125/cactus-local-chat`).
 * Strictly uses HTTPS for release metadata and APK downloads, then invokes Android's
 * package installer via [FileProvider].
 */
class AppSelfUpdater(
    private val context: Context,
    private val transport: ModelHttpTransport = HttpsUrlConnectionTransport(),
    private val apkInstaller: ApkInstaller = AndroidApkInstaller(context),
    private val scope: CoroutineScope,
    private val ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val releaseApiUrl: String = LATEST_RELEASE_API_URL,
    private val onDownloadStarted: () -> Unit = {}
) {
    private val checkMutex = Mutex()
    private val installedVersion: String = resolveInstalledVersionName(context)

    private val _state = MutableStateFlow(AppUpdateState(currentVersion = installedVersion))
    val state: StateFlow<AppUpdateState> = _state.asStateFlow()

    @Volatile
    private var lastCheckedAtMs: Long = 0L
    private var downloadJob: Job? = null

    suspend fun checkForUpdate(force: Boolean = false): AppUpdateState = withContext(ioDispatcher) {
        checkMutex.withLock {
            val current = _state.value
            if (current.status == AppUpdateStatus.DOWNLOADING) {
                return@withLock current
            }
            if (!force && lastCheckedAtMs > 0L && (clockMs() - lastCheckedAtMs) < CHECK_DEBOUNCE_MS) {
                return@withLock current
            }

            _state.value = current.copy(
                status = AppUpdateStatus.CHECKING,
                message = "Checking GitHub Releases for app updates..."
            )

            var opened: OpenedHttpDownload? = null
            try {
                val response = transport.openDownload(
                    url = releaseApiUrl,
                    acceptHeader = "application/vnd.github+json"
                )
                opened = response
                val jsonText = response.stream.bufferedReader().use { it.readText() }
                val release = parseReleaseJson(jsonText)
                lastCheckedAtMs = clockMs()

                if (release == null) {
                    val err = AppUpdateState(
                        currentVersion = installedVersion,
                        status = AppUpdateStatus.ERROR,
                        message = "No APK asset found in the latest GitHub release."
                    )
                    _state.value = err
                    return@withLock err
                }

                val isNewer = compareSemVer(release.version, installedVersion) > 0
                val nextState = if (isNewer) {
                    AppUpdateState(
                        currentVersion = installedVersion,
                        status = AppUpdateStatus.UPDATE_AVAILABLE,
                        latestVersion = release.version,
                        apkName = release.apkName,
                        apkDownloadUrl = release.apkUrl,
                        apkSizeBytes = release.apkSizeBytes,
                        releaseNotes = release.notes,
                        message = "Version ${release.version} is available (${formatMb(release.apkSizeBytes)})."
                    )
                } else {
                    AppUpdateState(
                        currentVersion = installedVersion,
                        status = AppUpdateStatus.UP_TO_DATE,
                        latestVersion = release.version,
                        message = "App is up to date (v$installedVersion)."
                    )
                }
                _state.value = nextState
                nextState
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                val err = _state.value.copy(
                    status = AppUpdateStatus.ERROR,
                    message = "Update check failed: ${t.message ?: "Network error"}"
                )
                _state.value = err
                err
            } finally {
                runCatching { opened?.stream?.close() }
                runCatching { opened?.closeAction?.invoke() }
            }
        }
    }

    fun startDownloadAndInstall() {
        val current = _state.value
        if (current.status == AppUpdateStatus.DOWNLOADING) return

        val existingPath = current.downloadedApkPath
        if (
            (current.status == AppUpdateStatus.READY_TO_INSTALL ||
                current.status == AppUpdateStatus.PERMISSION_REQUIRED) &&
            !existingPath.isNullOrBlank() &&
            File(existingPath).isFile
        ) {
            launchInstallerForFile(File(existingPath))
            return
        }

        downloadJob?.cancel()
        onDownloadStarted()
        downloadJob = scope.launch {
            val activeState = if (current.apkDownloadUrl.isNullOrBlank()) {
                checkForUpdate(force = true)
            } else {
                current
            }
            val url = activeState.apkDownloadUrl ?: return@launch
            if (activeState.status == AppUpdateStatus.UP_TO_DATE) return@launch
            val apkName = sanitizeApkName(activeState.apkName ?: "cactus-local-chat-update.apk")
            downloadApkAndInstall(url, apkName, activeState)
        }
    }

    fun cancelDownload() {
        downloadJob?.cancel()
        downloadJob = null
        val prev = _state.value
        if (prev.status == AppUpdateStatus.DOWNLOADING) {
            _state.value = prev.copy(
                status = AppUpdateStatus.UPDATE_AVAILABLE,
                bytesDownloaded = 0L,
                message = "App update download cancelled."
            )
        }
    }

    private suspend fun downloadApkAndInstall(
        apkUrl: String,
        apkName: String,
        snapshot: AppUpdateState
    ) = withContext(ioDispatcher) {
        val updatesDir = File(context.cacheDir, "updates").apply { mkdirs() }
        val tempFile = File(updatesDir, ".$apkName.${clockMs()}.tmp")
        val destFile = File(updatesDir, apkName)
        var opened: OpenedHttpDownload? = null

        try {
            _state.value = snapshot.copy(
                status = AppUpdateStatus.DOWNLOADING,
                bytesDownloaded = 0L,
                message = "Downloading v${snapshot.latestVersion ?: "update"}..."
            )

            val httpDownload = transport.openDownload(
                url = apkUrl,
                acceptHeader = "application/vnd.android.package-archive, application/octet-stream, */*"
            )
            opened = httpDownload
            val totalBytes = if (httpDownload.contentLength > 0L) httpDownload.contentLength else snapshot.apkSizeBytes

            var totalRead = 0L
            var lastEmitMs = 0L
            var lastEmitBytes = 0L

            httpDownload.stream.use { input ->
                tempFile.outputStream().use { output ->
                    val buffer = ByteArray(64 * 1024)
                    while (true) {
                        if (!coroutineContext[Job]!!.isActive) {
                            throw CancellationException("App update download cancelled")
                        }
                        val read = input.read(buffer)
                        if (read <= 0) break
                        output.write(buffer, 0, read)
                        totalRead += read

                        val now = clockMs()
                        if ((now - lastEmitMs) >= PROGRESS_INTERVAL_MS || (totalRead - lastEmitBytes) >= PROGRESS_BYTES_STEP) {
                            lastEmitMs = now
                            lastEmitBytes = totalRead
                            _state.value = _state.value.copy(
                                status = AppUpdateStatus.DOWNLOADING,
                                apkSizeBytes = totalBytes,
                                bytesDownloaded = totalRead
                            )
                        }
                    }
                    output.flush()
                }
            }

            if (totalRead <= 0L) {
                tempFile.delete()
                _state.value = snapshot.copy(
                    status = AppUpdateStatus.ERROR,
                    message = "Downloaded APK was empty."
                )
                return@withContext
            }

            if (destFile.exists()) {
                destFile.delete()
            }
            if (!tempFile.renameTo(destFile)) {
                tempFile.copyTo(destFile, overwrite = true)
                tempFile.delete()
            }

            _state.value = _state.value.copy(
                status = AppUpdateStatus.READY_TO_INSTALL,
                apkSizeBytes = destFile.length(),
                bytesDownloaded = destFile.length(),
                downloadedApkPath = destFile.absolutePath,
                message = "Update downloaded. Launching installer..."
            )

            withContext(Dispatchers.Main) {
                launchInstallerForFile(destFile)
            }
        } catch (ce: CancellationException) {
            tempFile.delete()
            throw ce
        } catch (t: Throwable) {
            tempFile.delete()
            _state.value = snapshot.copy(
                status = AppUpdateStatus.ERROR,
                message = "App update download failed: ${t.message ?: "Error"}"
            )
        } finally {
            runCatching { opened?.stream?.close() }
            runCatching { opened?.closeAction?.invoke() }
        }
    }

    private fun launchInstallerForFile(apkFile: File) {
        when (val result = apkInstaller.installApk(apkFile)) {
            ApkInstallLaunchResult.Launched -> {
                _state.value = _state.value.copy(
                    status = AppUpdateStatus.READY_TO_INSTALL,
                    downloadedApkPath = apkFile.absolutePath,
                    message = "Installer opened. Tap Update to finish installing."
                )
            }
            ApkInstallLaunchResult.UnknownSourcesPermissionRequired -> {
                _state.value = _state.value.copy(
                    status = AppUpdateStatus.PERMISSION_REQUIRED,
                    downloadedApkPath = apkFile.absolutePath,
                    message = "Allow 'Install unknown apps' in Settings, then tap Install Update."
                )
            }
            is ApkInstallLaunchResult.Failed -> {
                _state.value = _state.value.copy(
                    status = AppUpdateStatus.ERROR,
                    message = result.reason
                )
            }
        }
    }

    private data class ParsedRelease(
        val version: String,
        val apkName: String,
        val apkUrl: String,
        val apkSizeBytes: Long,
        val notes: String?
    )

    private fun parseReleaseJson(rawJson: String): ParsedRelease? {
        val root = JSONObject(rawJson)
        val tag = root.optString("tag_name", "").trim()
        if (tag.isBlank() || root.isNull("tag_name")) return null
        val version = normalizeVersion(tag)
        val notes = root.optString("body", "").takeIf { it.isNotBlank() && !root.isNull("body") }
        val assets = root.optJSONArray("assets") ?: return null

        for (i in 0 until assets.length()) {
            val asset = assets.optJSONObject(i) ?: continue
            val name = asset.optString("name", "").trim()
            val url = asset.optString("browser_download_url", "").trim()
            val size = asset.optLong("size", -1L)
            if (name.endsWith(".apk", ignoreCase = true) &&
                url.startsWith("https://", ignoreCase = true)
            ) {
                return ParsedRelease(
                    version = version,
                    apkName = name,
                    apkUrl = url,
                    apkSizeBytes = size,
                    notes = notes
                )
            }
        }
        return null
    }

    private fun sanitizeApkName(name: String): String {
        val cleaned = name.substringAfterLast('/').substringAfterLast('\\').replace("..", "").trim()
        return if (cleaned.endsWith(".apk", ignoreCase = true) && !cleaned.startsWith(".")) {
            cleaned
        } else {
            "cactus-local-chat-update.apk"
        }
    }

    private fun formatMb(bytes: Long): String {
        if (bytes <= 0L) return "APK"
        val mb = bytes / (1024.0 * 1024.0)
        return String.format(Locale.US, "%.1f MB", mb)
    }

    companion object {
        const val LATEST_RELEASE_API_URL =
            "https://api.github.com/repos/entusedglue3125/cactus-local-chat/releases/latest"
        private const val CHECK_DEBOUNCE_MS = 10 * 60_000L
        private const val PROGRESS_INTERVAL_MS = 150L
        private const val PROGRESS_BYTES_STEP = 256L * 1024L

        fun normalizeVersion(raw: String): String {
            return raw.trim().removePrefix("v").removePrefix("V")
        }

        fun compareSemVer(lhs: String, rhs: String): Int {
            val a = normalizeVersion(lhs).substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val b = normalizeVersion(rhs).substringBefore('-').split('.').map { it.toIntOrNull() ?: 0 }
            val maxLen = maxOf(a.size, b.size)
            for (i in 0 until maxLen) {
                val ai = a.getOrElse(i) { 0 }
                val bi = b.getOrElse(i) { 0 }
                if (ai != bi) return ai.compareTo(bi)
            }
            return 0
        }

        fun resolveInstalledVersionName(context: Context): String {
            return runCatching {
                @Suppress("DEPRECATION")
                context.packageManager.getPackageInfo(context.packageName, 0).versionName
            }.getOrNull()?.takeIf { it.isNotBlank() } ?: "2.1.1"
        }
    }
}
