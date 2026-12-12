package com.cactus.localchat

import android.content.Context
import android.net.Uri
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.data.CactusInferenceRepository
import com.cactus.localchat.data.MissingModelException
import com.cactus.localchat.di.AppContainer
import com.cactus.localchat.model.ModelImportResult
import com.cactus.localchat.model.ModelLoadResult
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.model.OcrBoundingBox
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.security.MessageDigest
import java.util.Locale
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class CactusInferenceRepositoryTest {

    private lateinit var context: Context
    private lateinit var fakeEngine: FakeCactusEngineBridge

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "models").deleteRecursively()
        fakeEngine = FakeCactusEngineBridge(isNativeAvailable = true)
    }

    @After
    fun tearDown() {
        File(context.filesDir, "models").deleteRecursively()
    }

    @Test
    fun repositoryAndAppContainerDoNotEagerlyLoadModelsAtConstruction() = runTest {
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.MIRAGE)

        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )
        advanceUntilIdle()

        assertTrue("Repository construction must not call initModel", fakeEngine.initModelCalls.isEmpty())
        assertTrue("Repository construction must not call initMirage", fakeEngine.initMirageCalls.isEmpty())

        val container = AppContainer(context)
        assertNotNull(container.inferenceRepository)
        assertEquals(
            File(context.filesDir, "models").absolutePath,
            repo.modelsRoot.absolutePath
        )
        assertTrue(fakeEngine.initModelCalls.isEmpty())
        assertTrue(fakeEngine.initMirageCalls.isEmpty())
    }

    @Test
    fun ensureLlmLoadedUsesMmapAndInternalFilesDirModelsPath() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val modelFile = createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        val mmprojFile = createDummyModelFile(
            context,
            ModelVariant.GEMMA_4_E4B,
            filename = "mmproj-gemma-4.gguf"
        )

        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = testDispatcher
        )

        val result = repo.ensureLlmLoaded(
            variant = ModelVariant.GEMMA_4_E4B,
            nCtx = 2048,
            threads = 4
        )

        assertTrue(result is ModelLoadResult.Success)
        val success = result as ModelLoadResult.Success
        assertTrue(success.mmapEnabled)
        assertEquals(2048, success.nCtx)
        assertEquals(4, success.threadsUsed)
        assertTrue(success.modelPath.startsWith(File(context.filesDir, "models/gemma-4-e4b").absolutePath))
        assertEquals(modelFile.absolutePath, success.modelPath)

        assertEquals(1, fakeEngine.initModelCalls.size)
        val initCall = fakeEngine.initModelCalls.single()
        assertTrue("mmap must always be true", initCall.mmap)
        assertEquals(modelFile.absolutePath, initCall.modelPath)
        assertEquals(mmprojFile.absolutePath, initCall.mmprojPath)
    }

    @Test
    fun missingModelTakesPrecedenceOverNativeUnavailable() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        fakeEngine.isNativeAvailable = false

        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = testDispatcher
        )

        val loadResult = repo.ensureLlmLoaded(ModelVariant.GEMMA_4_E4B, nCtx = 2048, threads = 4)
        assertTrue(
            "Expected MissingModel before NativeUnavailable, got $loadResult",
            loadResult is ModelLoadResult.MissingModel
        )
        val missing = loadResult as ModelLoadResult.MissingModel
        assertEquals(ModelVariant.GEMMA_4_E4B, missing.variant)
        assertEquals(
            File(context.filesDir, "models/gemma-4-e4b").absolutePath,
            missing.expectedDir
        )

        val mirageResult = repo.runMirageOcr("/tmp/sample.jpg", threads = 4)
        assertTrue(mirageResult.isFailure)
        assertTrue(
            "Expected MissingModelException before NativeUnavailableException",
            mirageResult.exceptionOrNull() is MissingModelException
        )
        assertTrue(fakeEngine.initModelCalls.isEmpty())
        assertTrue(fakeEngine.initMirageCalls.isEmpty())
    }

    @Test
    fun processLifecycleOnStopAutoUnloadsLlmAndMirageAfter60Seconds() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.MIRAGE)

        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = testDispatcher,
            autoUnloadDelayMs = 60_000L
        )

        assertTrue(repo.ensureLlmLoaded(ModelVariant.GEMMA_4_E4B, 2048, 4) is ModelLoadResult.Success)
        assertTrue(repo.runMirageOcr("/tmp/doc.jpg", 4).isSuccess)
        assertEquals(1, fakeEngine.initMirageCalls.size)
        assertTrue(fakeEngine.initMirageCalls.single().mmap)
        assertTrue(fakeEngine.destroyCalls.isEmpty())

        // Background the app
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        advanceTimeBy(59_999L)
        runCurrent()
        assertTrue("Models must remain loaded before 60s elapses", fakeEngine.destroyCalls.isEmpty())

        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals("Both LLM and Mirage handles must be destroyed at 60s", 2, fakeEngine.destroyCalls.size)
    }

    @Test
    fun onStartBefore60sAndDisablingAutoUnloadCancelPendingUnload() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)

        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = testDispatcher,
            autoUnloadDelayMs = 60_000L
        )

        repo.ensureLlmLoaded(ModelVariant.GEMMA_4_E4B, 2048, 4)

        // ON_STOP then ON_START before 60s -> cancels timer
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        advanceTimeBy(30_000L)
        runCurrent()
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertTrue("ON_START before 60s must cancel auto-unload", fakeEngine.destroyCalls.isEmpty())

        // ON_STOP then setAutoUnloadEnabled(false) -> cancels timer
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        advanceTimeBy(20_000L)
        runCurrent()
        repo.setAutoUnloadEnabled(false)
        advanceTimeBy(60_000L)
        advanceUntilIdle()
        assertTrue("setAutoUnloadEnabled(false) must cancel auto-unload", fakeEngine.destroyCalls.isEmpty())
    }

    @Test
    fun mirageJsonParsingAndOcrContextFormattingExtractAllFields() = runTest {
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )

        val rawJson = """
            {
              "scene_description": "Invoice on white paper",
              "objects": ["invoice", "table"],
              "text_blocks": [
                {"text": "Invoice #1042", "confidence": 0.98, "bbox": [10.0, 20.0, 120.0, 45.0]},
                {"text": "Amount Due: $199.00", "confidence": 0.87, "bbox": {"left": 15.0, "top": 60.0, "right": 210.0, "bottom": 85.0}}
              ]
            }
        """.trimIndent()

        val parsed = repo.parseMirageJson(rawJson)
        assertEquals("Invoice on white paper", parsed.sceneDescription)
        assertEquals(listOf("invoice", "table"), parsed.objects)
        assertEquals(2, parsed.textBlocks.size)
        assertEquals("Invoice #1042", parsed.textBlocks[0].text)
        assertEquals(0.98f, parsed.textBlocks[0].confidence, 0.001f)
        assertEquals(OcrBoundingBox(10f, 20f, 120f, 45f), parsed.textBlocks[0].boundingBox)
        assertEquals("Amount Due: $199.00", parsed.textBlocks[1].text)
        assertEquals(0.87f, parsed.textBlocks[1].confidence, 0.001f)
        assertEquals(OcrBoundingBox(15f, 60f, 210f, 85f), parsed.textBlocks[1].boundingBox)

        val formatted = repo.formatOcrContext(parsed)
        assertTrue(formatted.startsWith("<ocr_context>"))
        assertTrue(formatted.endsWith("</ocr_context>"))
        assertTrue(formatted.contains("scene: Invoice on white paper"))
        assertTrue(formatted.contains("objects: invoice, table"))
        assertTrue(formatted.contains("- [conf=0.98] Invoice #1042"))
        assertTrue(formatted.contains("- [conf=0.87] Amount Due: $199.00"))
        assertTrue(formatted.contains("raw_json:"))
        assertTrue(formatted.contains("\"Invoice #1042\""))
    }

    @Test
    fun importModelFromUriCopiesToInternalStorageComputesSha256AndRejectsEmptyFiles() = runTest {
        val testDispatcher = StandardTestDispatcher(testScheduler)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = testDispatcher
        )

        val payload = "cactus-gemma-4-e2b-weights-payload".toByteArray()
        val expectedSha256 = MessageDigest.getInstance("SHA-256")
            .digest(payload)
            .joinToString("") { "%02x".format(Locale.US, it) }

        val sourceFile = File(context.cacheDir, "test-gemma-4-e2b.cact").apply {
            writeBytes(payload)
        }
        val importResult = repo.importModelFromUri(
            uri = Uri.fromFile(sourceFile),
            targetVariant = ModelVariant.GEMMA_4_E2B,
            displayName = "gemma-4-e2b.cact"
        )

        assertTrue(importResult is ModelImportResult.Success)
        val info = (importResult as ModelImportResult.Success).info
        assertTrue(info.isInstalled)
        assertEquals("gemma-4-e2b.cact", info.fileName)
        assertEquals(payload.size.toLong(), info.sizeBytes)
        assertEquals(expectedSha256, info.sha256)

        val storedFile = File(context.filesDir, "models/gemma-4-e2b/gemma-4-e2b.cact")
        val sidecarFile = File(context.filesDir, "models/gemma-4-e2b/gemma-4-e2b.cact.sha256")
        assertTrue(storedFile.isFile)
        assertTrue(sidecarFile.isFile)
        assertEquals(expectedSha256, sidecarFile.readText().trim())
        assertEquals(storedFile.absolutePath, info.filePath)

        // Reject 0-byte import
        val emptyFile = File(context.cacheDir, "empty-mirage.cact").apply { writeBytes(ByteArray(0)) }
        val emptyResult = repo.importModelFromUri(
            uri = Uri.fromFile(emptyFile),
            targetVariant = ModelVariant.MIRAGE,
            displayName = "mirage.cact"
        )
        assertTrue("0-byte file import must fail", emptyResult is ModelImportResult.Failure)
        assertNull(repo.getModelStorageInfo(ModelVariant.MIRAGE).filePath)
    }

    @Test
    fun generateStreamAppliesInterTokenDelayAndSupportsCancellation() = runTest {
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)

        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = TestScope(testScheduler),
            ioDispatcher = Dispatchers.IO
        )

        fakeEngine.tokensToEmit = listOf("One", "Two", "Three")
        val startVirtualMs = testScheduler.currentTime
        val collected = repo.generateStream(
            variant = ModelVariant.GEMMA_4_E4B,
            prompt = "Test prompt",
            imagePath = null,
            nCtx = 2048,
            temperature = 0.7f,
            threads = 4,
            interTokenDelayMsProvider = { 8L }
        ).toList()
        val elapsedVirtualMs = testScheduler.currentTime - startVirtualMs

        assertEquals(listOf("One", "Two", "Three"), collected)
        assertEquals("Expected 3 tokens * 8ms virtual delay", 24L, elapsedVirtualMs)

        // Cancellation test
        val blockingEngine = FakeCactusEngineBridge(isNativeAvailable = true).apply {
            tokensToEmit = listOf("Partial")
            blockGenerateUntilCancelled = true
            activeGenerationStartedLatch = java.util.concurrent.CountDownLatch(1)
        }
        val cancelRepo = CactusInferenceRepository(
            context = context,
            engine = blockingEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = TestScope(testScheduler),
            ioDispatcher = Dispatchers.IO
        )
        val received = mutableListOf<String>()
        val collectJob = launch {
            cancelRepo.generateStream(
                variant = ModelVariant.GEMMA_4_E4B,
                prompt = "Cancel me",
                imagePath = null,
                nCtx = 2048,
                temperature = 0.7f,
                threads = 4,
                interTokenDelayMsProvider = { 0L }
            ).collect { token ->
                received.add(token)
            }
        }

        val latchDeadline = System.currentTimeMillis() + 2_000L
        while (!blockingEngine.activeGenerationStartedLatch!!.await(10, TimeUnit.MILLISECONDS)) {
            runCurrent()
            if (System.currentTimeMillis() >= latchDeadline) {
                org.junit.Assert.fail("Native generate did not start in time")
            }
        }
        // Allow "Partial" token to flow before cancelling
        val waitDeadline = System.currentTimeMillis() + 2_000L
        while (received.isEmpty() && System.currentTimeMillis() < waitDeadline) {
            runCurrent()
            Thread.sleep(5L)
        }
        assertEquals(listOf("Partial"), received)

        cancelRepo.cancelActiveGeneration()
        collectJob.join()
        assertFalse("cancelGeneration should have been invoked", blockingEngine.cancelCalls.isEmpty())
    }

    @Test
    fun parseMirageJsonSupportsRealCactusMirageSchemaWithCaptionAndObjectMaps() = runTest {
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this
        )

        val realMirageJson = """
            {
              "caption": "Developer sitting with a glowing laptop keyboard",
              "objects": [
                {"label": "laptop", "confidence": 0.96},
                {"name": "keyboard"}
              ],
              "text": [
                {"text": "GIGABYTE", "confidence": 0.94, "bbox": [120, 410, 260, 438]},
                "val state = uiState.collectAsState()"
              ]
            }
        """.trimIndent()

        val parsed = repo.parseMirageJson(realMirageJson)
        assertEquals("Developer sitting with a glowing laptop keyboard", parsed.sceneDescription)
        assertEquals(listOf("laptop", "keyboard"), parsed.objects)
        assertEquals(2, parsed.textBlocks.size)
        assertEquals("GIGABYTE", parsed.textBlocks[0].text)
        assertEquals(0.94f, parsed.textBlocks[0].confidence, 0.001f)
        assertEquals(120f, parsed.textBlocks[0].boundingBox!!.left, 0.001f)
        assertEquals("val state = uiState.collectAsState()", parsed.textBlocks[1].text)
        assertEquals(1.0f, parsed.textBlocks[1].confidence, 0.001f)
    }

    @Test
    fun ensureLlmLoadedSurfacesNativeDiagnosticErrorAndDeleteModelClearsWeights() = runTest {
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B, filename = "gemma-4-E4B-it-Q4_K_M.gguf")
        fakeEngine.simulatedInitError = "Unsupported model format"

        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this
        )

        val errResult = repo.ensureLlmLoaded(ModelVariant.GEMMA_4_E4B, nCtx = 2048, threads = 4)
        assertTrue(errResult is com.cactus.localchat.model.ModelLoadResult.Error)
        val errMsg = (errResult as com.cactus.localchat.model.ModelLoadResult.Error).message
        assertTrue("Expected filename in error message: $errMsg", errMsg.contains("gemma-4-E4B-it-Q4_K_M.gguf"))
        assertTrue("Expected native diagnostic in error message: $errMsg", errMsg.contains("Unsupported model format"))

        fakeEngine.simulatedInitError = null
        val okResult = repo.ensureLlmLoaded(ModelVariant.GEMMA_4_E4B, nCtx = 2048, threads = 4)
        assertTrue(okResult is com.cactus.localchat.model.ModelLoadResult.Success)

        val refreshed = repo.deleteModel(ModelVariant.GEMMA_4_E4B)
        assertFalse(refreshed.first { it.variant == ModelVariant.GEMMA_4_E4B }.isInstalled)
        assertFalse("Active LLM handle must be destroyed before deletion", fakeEngine.destroyCalls.isEmpty())
    }
}
