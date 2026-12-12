package com.cactus.localchat

import android.content.Context
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.data.CactusInferenceRepository
import com.cactus.localchat.data.HttpsUrlConnectionTransport
import com.cactus.localchat.data.ModelDownloader
import com.cactus.localchat.data.ModelHttpTransport
import com.cactus.localchat.data.OpenedHttpDownload
import com.cactus.localchat.model.ModelDownloadProgress
import com.cactus.localchat.model.ModelDownloadStatus
import com.cactus.localchat.model.ModelImportResult
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.thermal.ThermalBatteryGuard
import com.cactus.localchat.ui.ChatViewModel
import com.cactus.localchat.ui.ModelManagerScreen
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.theme.CactusTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File
import java.io.InputStream
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private class FakeModelHttpTransport(
    private val handler: (String) -> OpenedHttpDownload
) : ModelHttpTransport {
    override fun openDownload(url: String, acceptHeader: String): OpenedHttpDownload = handler(url)
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp")
class ModelDownloaderTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val composeRule = createComposeRule()

    private val lazyListMatcher = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "models").deleteRecursively()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "models").deleteRecursively()
    }

    private fun sha256(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.US, it) }
    }

    @Test
    fun directDownloadStreamsToInternalStorageComputesSha256AndClearsMissingModelError() =
        runTest(mainDispatcherRule.dispatcher) {
            val lifecycleOwner = TestLifecycleOwner(
                initialState = Lifecycle.State.STARTED,
                coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            val guard = ThermalBatteryGuard(FakeThermalTelemetrySource()).apply { start() }
            val repo = CactusInferenceRepository(
                context = context,
                engine = FakeCactusEngineBridge(),
                processLifecycle = lifecycleOwner.lifecycle,
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO
            )

            val payload = "mirage-downloaded-cact-weights-payload".toByteArray()
            val transport = FakeModelHttpTransport {
                OpenedHttpDownload(
                    contentLength = payload.size.toLong(),
                    suggestedFileName = "mirage.cact",
                    stream = ByteArrayInputStream(payload),
                    closeAction = {}
                )
            }
            val downloader = ModelDownloader(
                repository = repo,
                thermalGuard = guard,
                transport = transport,
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO
            )
            val vm = ChatViewModel(
                repository = repo,
                thermalGuard = guard,
                ioDispatcher = Dispatchers.IO,
                modelDownloader = downloader
            )

            // Trigger missing Mirage error first
            vm.attachImage("/tmp/doc.png")
            vm.sendMessage("Read text")
            val errDeadline = System.currentTimeMillis() + 3_000L
            while (vm.uiState.value.missingModelError?.variant != ModelVariant.MIRAGE &&
                System.currentTimeMillis() < errDeadline
            ) {
                runCurrent()
                Thread.sleep(10L)
            }
            assertEquals(ModelVariant.MIRAGE, vm.uiState.value.missingModelError?.variant)

            // Download Mirage directly in-app
            vm.startModelDownload(
                variant = ModelVariant.MIRAGE,
                url = "https://huggingface.co/Cactus-Compute/mirage/resolve/main/mirage.cact",
                preferredFileName = "mirage.cact"
            )

            val dlDeadline = System.currentTimeMillis() + 3_000L
            while (vm.uiState.value.downloadProgress[ModelVariant.MIRAGE]?.status != ModelDownloadStatus.COMPLETED &&
                System.currentTimeMillis() < dlDeadline
            ) {
                runCurrent()
                Thread.sleep(10L)
            }
            advanceUntilIdle()

            val info = repo.getModelStorageInfo(ModelVariant.MIRAGE)
            assertTrue(info.isInstalled)
            assertEquals("mirage.cact", info.fileName)
            assertEquals(sha256(payload), info.sha256)
            assertNull("Missing model error for Mirage should clear after download", vm.uiState.value.missingModelError)
            guard.stop()
        }

    @Test
    fun rejectsCleartextHttpUrlsAndDefersWhenThermallySevere() =
        runTest(mainDispatcherRule.dispatcher) {
            val lifecycleOwner = TestLifecycleOwner(
                initialState = Lifecycle.State.STARTED,
                coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            val telemetry = FakeThermalTelemetrySource(thermalStatus = PowerManager.THERMAL_STATUS_NONE)
            val guard = ThermalBatteryGuard(telemetry).apply { start() }
            val repo = CactusInferenceRepository(
                context = context,
                engine = FakeCactusEngineBridge(),
                processLifecycle = lifecycleOwner.lifecycle,
                scope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )
            val downloader = ModelDownloader(
                repository = repo,
                thermalGuard = guard,
                transport = HttpsUrlConnectionTransport(),
                scope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )

            val httpResult = downloader.performDownload(
                variant = ModelVariant.MIRAGE,
                url = "http://insecure.example.com/mirage.cact"
            )
            assertTrue(httpResult is ModelImportResult.Failure)
            assertEquals(ModelDownloadStatus.ERROR, downloader.progress.value[ModelVariant.MIRAGE]?.status)
            assertTrue(
                downloader.progress.value[ModelVariant.MIRAGE]?.errorMessage?.contains("HTTPS") == true
            )

            // Thermal severe blocks startDownload
            telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
            downloader.startDownload(
                variant = ModelVariant.GEMMA_4_E2B,
                url = "https://huggingface.co/Cactus-Compute/gemma-4-e2b-it-hybrid-GGUF/resolve/main/gemma-4-e2b-it-hybrid-Q4_K_M.gguf"
            )
            assertEquals(ModelDownloadStatus.ERROR, downloader.progress.value[ModelVariant.GEMMA_4_E2B]?.status)
            assertTrue(
                downloader.progress.value[ModelVariant.GEMMA_4_E2B]?.errorMessage?.contains("cooling down") == true
            )
            guard.stop()
        }

    @Test
    fun cancelDownloadStopsStreamAndLeavesNoCorruptModelFile() =
        runTest(mainDispatcherRule.dispatcher) {
            val lifecycleOwner = TestLifecycleOwner(
                initialState = Lifecycle.State.STARTED,
                coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            val guard = ThermalBatteryGuard(FakeThermalTelemetrySource()).apply { start() }
            val repo = CactusInferenceRepository(
                context = context,
                engine = FakeCactusEngineBridge(),
                processLifecycle = lifecycleOwner.lifecycle,
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO
            )

            val startedLatch = CountDownLatch(1)
            val blockingStream = object : InputStream() {
                private var reads = 0
                override fun read(): Int = 1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    reads++
                    if (reads == 1) {
                        startedLatch.countDown()
                        b.fill(42, off, off + minOf(len, 1024))
                        return minOf(len, 1024)
                    }
                    Thread.sleep(50L)
                    return minOf(len, 1024)
                }
            }

            val downloader = ModelDownloader(
                repository = repo,
                thermalGuard = guard,
                transport = FakeModelHttpTransport {
                    OpenedHttpDownload(
                        contentLength = 10_000_000L,
                        suggestedFileName = "gemma-4-e2b.gguf",
                        stream = blockingStream,
                        closeAction = {}
                    )
                },
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO
            )

            downloader.startDownload(
                variant = ModelVariant.GEMMA_4_E2B,
                url = "https://huggingface.co/Cactus-Compute/gemma-4-e2b-it-hybrid-GGUF/resolve/main/gemma-4-e2b-it-hybrid-Q4_K_M.gguf"
            )

            val deadline = System.currentTimeMillis() + 2_000L
            while (!startedLatch.await(10, TimeUnit.MILLISECONDS)) {
                runCurrent()
                if (System.currentTimeMillis() >= deadline) {
                    org.junit.Assert.fail("Download stream did not start in time")
                }
            }
            downloader.cancelDownload(ModelVariant.GEMMA_4_E2B)
            advanceUntilIdle()

            assertEquals(ModelDownloadStatus.CANCELLED, downloader.progress.value[ModelVariant.GEMMA_4_E2B]?.status)
            assertFalse(repo.getModelStorageInfo(ModelVariant.GEMMA_4_E2B).isInstalled)
            guard.stop()
        }

    @Test
    fun modelManagerDownloadPanelExpandsShowsPresetUrlAndStartsDownload() {
        var startedVariant: ModelVariant? = null
        var startedUrl: String? = null
        var startedFileName: String? = null

        composeRule.setContent {
            CactusTheme {
                ModelManagerScreen(
                    uiState = ChatUiState(),
                    onNavigateBack = {},
                    onImportModel = {},
                    onSelectModel = {},
                    onUpdateTemperature = {},
                    onUpdateContextWindow = {},
                    onUpdateCpuThreads = {},
                    onSetAutoUnloadOnBackground = {},
                    onSetThermalAutoThrottling = {},
                    onStartModelDownload = { variant, url, fileName ->
                        startedVariant = variant
                        startedUrl = url
                        startedFileName = fileName
                    }
                )
            }
        }

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("download_mirage"))
        composeRule.onNodeWithTag("download_mirage").assertIsDisplayed().performClick()

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("download_panel_mirage"))
        composeRule.onNodeWithTag("download_panel_mirage").assertIsDisplayed()
        composeRule.onNodeWithTag("download_url_input_mirage").assertIsDisplayed()

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("start_download_mirage"))
        composeRule.onNodeWithTag("start_download_mirage").performClick()

        assertEquals(ModelVariant.MIRAGE, startedVariant)
        assertEquals("https://huggingface.co/Cactus-Compute/mirage/resolve/main/mirage.cact", startedUrl)
        assertEquals("mirage.cact", startedFileName)
    }

    @Test
    fun backgroundDownloadSignalsForegroundLifecycleAndSupportsHttpRangePauseResume() =
        runTest(mainDispatcherRule.dispatcher) {
            val lifecycleOwner = TestLifecycleOwner(
                initialState = Lifecycle.State.STARTED,
                coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            val guard = ThermalBatteryGuard(FakeThermalTelemetrySource()).apply { start() }
            val repo = CactusInferenceRepository(
                context = context,
                engine = FakeCactusEngineBridge(),
                processLifecycle = lifecycleOwner.lifecycle,
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO
            )

            val fullPayload = "0123456789ABCDEF-resumed-payload".toByteArray()
            val firstChunk = fullPayload.copyOfRange(0, 12)
            val firstChunkWrittenLatch = CountDownLatch(1)
            val recordedRangeStarts = CopyOnWriteArrayList<Long>()
            val bgSignals = CopyOnWriteArrayList<Boolean>()

            val firstStream = object : InputStream() {
                private var sentFirst = false
                override fun read(): Int = -1
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (!sentFirst) {
                        sentFirst = true
                        firstChunk.copyInto(b, destinationOffset = off)
                        return firstChunk.size
                    }
                    firstChunkWrittenLatch.countDown()
                    Thread.sleep(50L)
                    return 0
                }
            }

            val transport = object : ModelHttpTransport {
                override fun openDownload(url: String, acceptHeader: String): OpenedHttpDownload {
                    recordedRangeStarts.add(0L)
                    return OpenedHttpDownload(
                        contentLength = fullPayload.size.toLong(),
                        suggestedFileName = "gemma-4-e2b-it-hybrid-Q4_K_M.gguf",
                        stream = firstStream,
                        closeAction = {}
                    )
                }

                override fun openResumableDownload(
                    url: String,
                    startByte: Long,
                    acceptHeader: String
                ): OpenedHttpDownload {
                    recordedRangeStarts.add(startByte)
                    val remaining = fullPayload.copyOfRange(startByte.toInt(), fullPayload.size)
                    return OpenedHttpDownload(
                        contentLength = remaining.size.toLong(),
                        suggestedFileName = "gemma-4-e2b-it-hybrid-Q4_K_M.gguf",
                        stream = ByteArrayInputStream(remaining),
                        closeAction = {},
                        isPartialContent = true,
                        totalContentLength = fullPayload.size.toLong()
                    )
                }
            }

            val downloader = ModelDownloader(
                repository = repo,
                thermalGuard = guard,
                transport = transport,
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO,
                onBackgroundDownloadActive = { active -> bgSignals.add(active) }
            )

            val modelUrl = "https://huggingface.co/Cactus-Compute/gemma-4-e2b-it-hybrid-GGUF/resolve/main/gemma-4-e2b-it-hybrid-Q4_K_M.gguf"
            downloader.startDownload(
                variant = ModelVariant.GEMMA_4_E2B,
                url = modelUrl,
                preferredFileName = "gemma-4-e2b-it-hybrid-Q4_K_M.gguf"
            )

            val pauseDeadline = System.currentTimeMillis() + 2_000L
            while (!firstChunkWrittenLatch.await(10, TimeUnit.MILLISECONDS)) {
                runCurrent()
                if (System.currentTimeMillis() >= pauseDeadline) {
                    org.junit.Assert.fail("First chunk was not written before pause")
                }
            }

            downloader.pauseDownload(ModelVariant.GEMMA_4_E2B)
            advanceUntilIdle()

            val pausedState = downloader.progress.value[ModelVariant.GEMMA_4_E2B]!!
            assertEquals(ModelDownloadStatus.PAUSED, pausedState.status)
            assertEquals(12L, pausedState.bytesDownloaded)
            assertEquals(modelUrl, pausedState.downloadUrl)
            assertTrue(
                "Partial .part file must remain on disk while paused",
                File(repo.partialDownloadDirFor(ModelVariant.GEMMA_4_E2B), "gemma-4-e2b-it-hybrid-Q4_K_M.gguf.part").length() == 12L
            )

            assertTrue(downloader.resumeDownload(ModelVariant.GEMMA_4_E2B))
            val resumeDeadline = System.currentTimeMillis() + 3_000L
            while ((downloader.progress.value[ModelVariant.GEMMA_4_E2B]?.status != ModelDownloadStatus.COMPLETED ||
                    bgSignals.lastOrNull() != false) &&
                System.currentTimeMillis() < resumeDeadline
            ) {
                runCurrent()
                Thread.sleep(10L)
            }
            advanceUntilIdle()

            assertEquals(listOf(0L, 12L), recordedRangeStarts)
            assertTrue("Expected foreground active signals true/false", bgSignals.contains(true) && bgSignals.last() == false)
            val info = repo.getModelStorageInfo(ModelVariant.GEMMA_4_E2B)
            assertTrue(info.isInstalled)
            assertEquals(fullPayload.size.toLong(), info.sizeBytes)
            assertEquals(sha256(fullPayload), info.sha256)
            guard.stop()
        }

    @Test
    fun modelManagerShowsPauseAndResumeControlsForBackgroundDownloads() {
        var pausedVariant: ModelVariant? = null
        var resumedVariant: ModelVariant? = null
        val progressState = androidx.compose.runtime.mutableStateOf(
            mapOf(
                ModelVariant.GEMMA_4_E2B to ModelDownloadProgress(
                    variant = ModelVariant.GEMMA_4_E2B,
                    status = ModelDownloadStatus.DOWNLOADING,
                    fileName = "gemma-4-e2b.gguf",
                    downloadUrl = "https://huggingface.co/example/gemma-4-e2b.gguf",
                    bytesDownloaded = 512L * 1024L * 1024L,
                    totalBytes = 1024L * 1024L * 1024L
                )
            )
        )

        composeRule.setContent {
            CactusTheme {
                ModelManagerScreen(
                    uiState = ChatUiState(downloadProgress = progressState.value),
                    onNavigateBack = {},
                    onImportModel = {},
                    onSelectModel = {},
                    onUpdateTemperature = {},
                    onUpdateContextWindow = {},
                    onUpdateCpuThreads = {},
                    onSetAutoUnloadOnBackground = {},
                    onSetThermalAutoThrottling = {},
                    onPauseModelDownload = { pausedVariant = it },
                    onResumeModelDownload = { resumedVariant = it }
                )
            }
        }

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("pause_download_gemma-4-e2b"))
        composeRule.onNodeWithTag("download_bg_hint_gemma-4-e2b").assertIsDisplayed()
        composeRule.onNodeWithTag("pause_download_gemma-4-e2b").assertIsDisplayed().performClick()
        assertEquals(ModelVariant.GEMMA_4_E2B, pausedVariant)

        composeRule.runOnUiThread {
            progressState.value = mapOf(
                ModelVariant.GEMMA_4_E2B to ModelDownloadProgress(
                    variant = ModelVariant.GEMMA_4_E2B,
                    status = ModelDownloadStatus.PAUSED,
                    fileName = "gemma-4-e2b.gguf",
                    downloadUrl = "https://huggingface.co/example/gemma-4-e2b.gguf",
                    bytesDownloaded = 512L * 1024L * 1024L,
                    totalBytes = 1024L * 1024L * 1024L
                )
            )
        }

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("resume_download_gemma-4-e2b"))
        composeRule.onNodeWithTag("resume_download_gemma-4-e2b").assertIsDisplayed().performClick()
        assertEquals(ModelVariant.GEMMA_4_E2B, resumedVariant)
    }
}
