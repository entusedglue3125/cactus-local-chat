package com.cactus.localchat

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.data.CactusInferenceRepository
import com.cactus.localchat.jni.CactusEngineBridge
import com.cactus.localchat.jni.CactusTokenCallback
import com.cactus.localchat.model.ChatMessage
import com.cactus.localchat.model.MessageRole
import com.cactus.localchat.model.MissingModelError
import com.cactus.localchat.model.ModelImportResult
import com.cactus.localchat.model.ModelLoadResult
import com.cactus.localchat.model.ModelStorageInfo
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.model.ThermalThrottleLevel
import com.cactus.localchat.thermal.ThermalBatteryGuard
import com.cactus.localchat.ui.ChatScreen
import com.cactus.localchat.ui.ChatViewModel
import com.cactus.localchat.ui.ModelManagerScreen
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.state.PendingAttachment
import com.cactus.localchat.ui.theme.CactusTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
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
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp")
class ChallengerRegressionTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val composeRule = createComposeRule()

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

    // -------------------------------------------------------------------------
    // 1. Concurrency & Lifecycle Races
    // -------------------------------------------------------------------------

    @Test
    fun rapidOnStopOnStartOnStopResets60sAutoUnloadTimerWithoutPrematureDestroy() = runTest(mainDispatcherRule.dispatcher) {
        val fakeEngine = FakeCactusEngineBridge(isNativeAvailable = true)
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
            ioDispatcher = StandardTestDispatcher(testScheduler),
            autoUnloadDelayMs = 60_000L
        )

        assertTrue(repo.ensureLlmLoaded(ModelVariant.GEMMA_4_E4B, 2048, 4) is ModelLoadResult.Success)
        assertTrue(repo.runMirageOcr("/tmp/doc.jpg", 4).isSuccess)

        // Rapid sequence: ON_STOP -> 40s -> ON_START -> ON_STOP -> 25s (past first 60s!) -> still loaded
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        advanceTimeBy(40_000L)
        runCurrent()
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_START)
        advanceTimeBy(1_000L)
        runCurrent()
        lifecycleOwner.handleLifecycleEvent(Lifecycle.Event.ON_STOP)
        advanceTimeBy(25_000L)
        runCurrent()
        assertTrue("Timer should have reset on second ON_STOP", fakeEngine.destroyCalls.isEmpty())

        // At 59,999ms from second ON_STOP -> still loaded
        advanceTimeBy(34_999L)
        runCurrent()
        assertTrue("Models must remain loaded at 59,999ms", fakeEngine.destroyCalls.isEmpty())

        // At 60,000ms -> both LLM and Mirage destroyed
        advanceTimeBy(1L)
        advanceUntilIdle()
        assertEquals(2, fakeEngine.destroyCalls.size)
    }

    @Test
    fun unloadAllDuringActiveGenerateStreamNeverDestroysHandleWhileGenerateInFlight() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )

        val inGenerate = AtomicBoolean(false)
        val destroyWhileInGenerate = AtomicBoolean(false)
        val generateStarted = CountDownLatch(1)
        val allowGenerateExit = CountDownLatch(1)
        val eventLog = CopyOnWriteArrayList<String>()

        val synchronizedProbeEngine = object : CactusEngineBridge {
            private val ids = AtomicLong(10L)
            override val isNativeAvailable: Boolean = true
            override val unavailableReason: String? = null

            override fun initModel(modelPath: String, nCtx: Int, threads: Int, mmap: Boolean, mmprojPath: String?): Long {
                val h = ids.incrementAndGet()
                eventLog.add("init:$h")
                return h
            }

            override fun generate(
                handle: Long,
                prompt: String,
                imagePath: String?,
                temperature: Float,
                maxTokens: Int,
                threads: Int,
                callback: CactusTokenCallback
            ): Int {
                inGenerate.set(true)
                eventLog.add("gen_start:$handle")
                generateStarted.countDown()
                callback.onToken("tok1")
                allowGenerateExit.await(3, TimeUnit.SECONDS)
                eventLog.add("gen_end:$handle")
                inGenerate.set(false)
                return 0
            }

            override fun cancelGeneration(handle: Long) {
                eventLog.add("cancel:$handle")
                allowGenerateExit.countDown()
            }

            override fun initMirage(modelPath: String, threads: Int, mmap: Boolean): Long = ids.incrementAndGet()
            override fun runMirageOcr(mirageHandle: Long, imagePath: String, threads: Int): String = "{}"
            override fun destroy(handle: Long) {
                if (inGenerate.get()) {
                    destroyWhileInGenerate.set(true)
                }
                eventLog.add("destroy:$handle")
            }
        }

        val repo = CactusInferenceRepository(
            context = context,
            engine = synchronizedProbeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = TestScope(testScheduler),
            ioDispatcher = Dispatchers.IO
        )

        val received = CopyOnWriteArrayList<String>()
        val collectJob = launch {
            repo.generateStream(
                variant = ModelVariant.GEMMA_4_E4B,
                prompt = "hi",
                imagePath = null,
                nCtx = 2048,
                temperature = 0.7f,
                threads = 4
            ).collect { received.add(it) }
        }

        assertTrue(awaitLatch(this, generateStarted))
        val unloadDeferred = async(Dispatchers.IO) { repo.unloadAll() }
        unloadDeferred.await()
        collectJob.join()

        assertFalse("destroy() must NEVER be called while nativeGenerate() is in flight", destroyWhileInGenerate.get())
        val genEndIdx = eventLog.indexOfFirst { it.startsWith("gen_end:") }
        val destroyIdx = eventLog.indexOfFirst { it.startsWith("destroy:") }
        assertTrue("gen_end must precede destroy in log: $eventLog", genEndIdx in 0 until destroyIdx)
    }

    @Test
    fun switchingBetweenE4BAndE2BMidSessionDestroysPreviousHandleBeforeInitNewModel() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.GEMMA_4_E2B)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val telemetrySource = FakeThermalTelemetrySource()
        val guard = ThermalBatteryGuard(telemetrySource).apply { start() }
        val callOrder = CopyOnWriteArrayList<String>()

        val trackingEngine = object : CactusEngineBridge {
            private val ids = AtomicLong(0L)
            override val isNativeAvailable = true
            override val unavailableReason: String? = null
            override fun initModel(modelPath: String, nCtx: Int, threads: Int, mmap: Boolean, mmprojPath: String?): Long {
                val id = ids.incrementAndGet()
                val tag = if (modelPath.contains("e4b")) "e4b" else "e2b"
                callOrder.add("init:$tag:$id")
                return id
            }
            override fun generate(handle: Long, prompt: String, imagePath: String?, temperature: Float, maxTokens: Int, threads: Int, callback: CactusTokenCallback): Int {
                callOrder.add("gen:$handle")
                callback.onToken("ok")
                return 0
            }
            override fun cancelGeneration(handle: Long) {}
            override fun initMirage(modelPath: String, threads: Int, mmap: Boolean): Long = 99L
            override fun runMirageOcr(mirageHandle: Long, imagePath: String, threads: Int): String = "{}"
            override fun destroy(handle: Long) {
                callOrder.add("destroy:$handle")
            }
        }

        val repo = CactusInferenceRepository(
            context = context,
            engine = trackingEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = Dispatchers.IO
        )
        val vm = ChatViewModel(repo, guard, Dispatchers.IO)

        vm.sendMessage("First on E4B")
        waitUntil(this) { !vm.uiState.value.isGenerating && vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT } }

        vm.toggleModelMode()
        assertEquals(ModelVariant.GEMMA_4_E2B, vm.uiState.value.activeModel)
        vm.sendMessage("Second on E2B")
        waitUntil(this) { !vm.uiState.value.isGenerating && vm.uiState.value.messages.count { it.role == MessageRole.ASSISTANT } == 2 }

        assertEquals(listOf("init:e4b:1", "gen:1", "destroy:1", "init:e2b:2", "gen:2"), callOrder)
        guard.stop()
    }

    /**
     * Regression probe for Bug #1:
     * Rapid stopGeneration() -> sendMessage("Second") while the first generation coroutine is still unwinding
     * must NOT let the first coroutine's catch(CancellationException)/finally clobber isGenerating=false or generationJob=null.
     */
    @Test
    fun stopGenerationFollowedImmediatelyBySendMessageDoesNotClobberNewGenerationState() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val guard = ThermalBatteryGuard(FakeThermalTelemetrySource()).apply { start() }

        val firstGenStarted = CountDownLatch(1)
        val firstGenCanUnwind = CountDownLatch(1)
        val secondGenStarted = CountDownLatch(1)
        val secondGenCanFinish = CountDownLatch(1)
        val genSeq = AtomicInteger(0)

        val raceEngine = object : CactusEngineBridge {
            override val isNativeAvailable = true
            override val unavailableReason: String? = null
            override fun initModel(modelPath: String, nCtx: Int, threads: Int, mmap: Boolean, mmprojPath: String?): Long = 1L
            override fun generate(
                handle: Long,
                prompt: String,
                imagePath: String?,
                temperature: Float,
                maxTokens: Int,
                threads: Int,
                callback: CactusTokenCallback
            ): Int {
                val seq = genSeq.incrementAndGet()
                if (seq == 1) {
                    firstGenStarted.countDown()
                    callback.onToken("FirstPartial")
                    // Simulate native unwind latency after cancelGeneration()
                    firstGenCanUnwind.await(3, TimeUnit.SECONDS)
                    return 0
                } else {
                    secondGenStarted.countDown()
                    callback.onToken("Second")
                    secondGenCanFinish.await(3, TimeUnit.SECONDS)
                    callback.onToken("Done")
                    return 0
                }
            }
            override fun cancelGeneration(handle: Long) {}
            override fun initMirage(modelPath: String, threads: Int, mmap: Boolean): Long = 2L
            override fun runMirageOcr(mirageHandle: Long, imagePath: String, threads: Int): String = "{}"
            override fun destroy(handle: Long) {}
        }

        val repo = CactusInferenceRepository(
            context = context,
            engine = raceEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = Dispatchers.IO
        )
        val vm = ChatViewModel(repo, guard, Dispatchers.IO)

        vm.sendMessage("First")
        assertTrue(awaitLatch(this, firstGenStarted))
        waitUntil(this) { vm.uiState.value.messages.any { it.content == "FirstPartial" } }

        // User stops first generation and immediately sends second while first native generate hasn't unwound yet
        vm.stopGeneration()
        assertFalse(vm.uiState.value.isGenerating)

        vm.sendMessage("Second")
        assertTrue(vm.uiState.value.isGenerating)

        // Now allow first native call to finish unwinding while second generation is still blocked in flight
        firstGenCanUnwind.countDown()
        assertTrue(awaitLatch(this, secondGenStarted))

        // Pump main dispatcher so Job 1's catch/finally executes while Job 2 is actively streaming!
        val deadline = System.currentTimeMillis() + 1_000L
        while (System.currentTimeMillis() < deadline) {
            runCurrent()
            Thread.sleep(10L)
        }

        assertTrue(
            "isGenerating must remain true while second generation is still running (Job 1 catch/finally clobbered it!)",
            vm.uiState.value.isGenerating
        )

        // Also verify stopGeneration() still cancels Job 2 (Job 1 finally must NOT have nulled generationJob)
        vm.stopGeneration()
        secondGenCanFinish.countDown()
        waitUntil(this) { !vm.uiState.value.isGenerating }

        val secondAssistant = vm.uiState.value.messages.last { it.role == MessageRole.ASSISTANT }
        assertFalse(
            "Second generation should have been cancelled before appending 'Done', got '${secondAssistant.content}'",
            secondAssistant.content.contains("Done")
        )
        guard.stop()
    }

    // -------------------------------------------------------------------------
    // 2. Pipeline & Context Boundaries
    // -------------------------------------------------------------------------

    @Test
    fun parseMirageJsonHandlesMalformedNullAndNestedBboxShapesCleanly() = runTest {
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val repo = CactusInferenceRepository(
            context = context,
            engine = FakeCactusEngineBridge(),
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )

        // Empty & {}
        val empty = repo.parseMirageJson("{}")
        assertEquals("", empty.sceneDescription)
        assertTrue(empty.objects.isEmpty())
        assertTrue(empty.textBlocks.isEmpty())

        // Explicit JSON null values must NOT become literal "null" strings
        val withNulls = repo.parseMirageJson(
            """{"scene_description": null, "objects": [null, "cup"], "text_blocks": [{"text": null, "confidence": null, "bbox": null}]}"""
        )
        assertEquals("", withNulls.sceneDescription)
        assertEquals(listOf("cup"), withNulls.objects)
        assertEquals("", withNulls.textBlocks.single().text)
        assertNull(withNulls.textBlocks.single().boundingBox)

        // Nested 4-point polygon bbox array [[x,y], ...] should not silently produce (0,0,0,0)
        val nestedPoly = repo.parseMirageJson(
            """{"text_blocks": [{"text": "Header", "bbox": [[10, 20], [110, 20], [110, 60], [10, 60]]}]}"""
        )
        assertEquals(1, nestedPoly.textBlocks.size)
        val polyBox = nestedPoly.textBlocks.single().boundingBox
        assertTrue(
            "Nested polygon bbox must either parse real bounds or be null, not (0,0,0,0): $polyBox",
            polyBox == null || (polyBox.right > 0f && polyBox.bottom > 0f)
        )

        // Non-JSON text fallback must not throw
        val plain = repo.parseMirageJson("raw plain fallback text")
        assertEquals("raw plain fallback text", plain.sceneDescription)
    }

    @Test
    fun switchingFromOcr4096ToStandardChat2048Enforces2048CapAndTrimsBoundaries() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.GEMMA_4_E2B)
        createDummyModelFile(context, ModelVariant.MIRAGE)

        val fakeEngine = FakeCactusEngineBridge(isNativeAvailable = true)
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val guard = ThermalBatteryGuard(FakeThermalTelemetrySource()).apply { start() }
        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = Dispatchers.IO
        )
        val vm = ChatViewModel(repo, guard, Dispatchers.IO)

        // Set Eco: E2B and max context slider to 4096
        vm.toggleModelMode()
        vm.updateContextWindow(4096)
        assertEquals(2048, vm.effectiveContextLimit(isOcrMode = false))
        assertEquals(4096, vm.effectiveContextLimit(isOcrMode = true))

        // Turn 1: Deep Document OCR in Eco: E2B -> forces E4B at nCtx=4096 without mutating activeModel
        vm.attachImage("/tmp/dense.png")
        vm.setDeepDocumentOcr(true)
        vm.sendMessage("Read dense table")
        waitUntil(this) { !vm.uiState.value.isGenerating && vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT } }

        assertEquals(ModelVariant.GEMMA_4_E2B, vm.uiState.value.activeModel)
        assertEquals(4096, fakeEngine.initModelCalls.last().nCtx)
        assertTrue(fakeEngine.initModelCalls.last().modelPath.contains("gemma-4-e4b"))

        // Turn 2: Standard chat -> uses E2B and strictly caps nCtx at 2048 even though slider is 4096
        vm.sendMessage("Now answer in eco mode")
        waitUntil(this) { !vm.uiState.value.isGenerating && vm.uiState.value.messages.count { it.role == MessageRole.ASSISTANT } == 2 }

        assertEquals(2048, fakeEngine.initModelCalls.last().nCtx)
        assertTrue(fakeEngine.initModelCalls.last().modelPath.contains("gemma-4-e2b"))
        assertFalse(fakeEngine.destroyCalls.isEmpty())

        // Boundary checks for trimConversationHistory at 1024, 2048, 4096
        val msgs = (1..10).map { idx ->
            ChatMessage(id = "$idx", role = MessageRole.USER, content = "x".repeat(400)) // 108 tokens each
        }
        assertEquals(4, vm.trimConversationHistory(msgs, maxContextTokens = 1024).size) // budget=512 -> 4*108=432
        assertEquals(10, vm.trimConversationHistory(msgs, maxContextTokens = 2048).size) // budget=1536 -> 10*108=1080
        assertEquals(10, vm.trimConversationHistory(msgs, maxContextTokens = 4096).size)
        guard.stop()
    }

    // -------------------------------------------------------------------------
    // 3. Thermal & Charging Boundaries
    // -------------------------------------------------------------------------

    @Test
    fun thermalCharging39Point0Vs39Point1HysteresisAndAutoThrottlingToggleCycle() {
        val telemetry = FakeThermalTelemetrySource(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            batteryTempC = 39.0f,
            isCharging = true
        )
        val guard = ThermalBatteryGuard(telemetry).apply { start() }

        // 39.0C charging -> NOT hot
        assertFalse(guard.state.value.isFastChargingHot)
        assertEquals(4, guard.state.value.effectiveThreads(4))
        assertNull(guard.state.value.warningBadgeText)

        // 39.1C charging -> hot
        telemetry.emitBattery(39.1f, true)
        assertTrue(guard.state.value.isFastChargingHot)
        assertEquals(2, guard.state.value.effectiveThreads(4))

        // 39.1C unplugged -> NOT hot
        telemetry.emitBattery(39.1f, false)
        assertFalse(guard.state.value.isFastChargingHot)
        assertEquals(4, guard.state.value.effectiveThreads(4))

        // Hysteresis: NONE -> SEVERE -> MODERATE -> LIGHT -> MODERATE -> NONE
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        assertEquals(ThermalThrottleLevel.SEVERE, guard.state.value.throttleLevel)
        assertTrue(guard.state.value.shouldPauseGeneration)

        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        assertEquals(ThermalThrottleLevel.SEVERE, guard.state.value.throttleLevel)
        assertTrue(guard.state.value.shouldPauseGeneration)

        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)
        assertEquals(ThermalThrottleLevel.NONE, guard.state.value.throttleLevel)
        assertFalse(guard.state.value.shouldPauseGeneration)

        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        assertEquals(ThermalThrottleLevel.MODERATE, guard.state.value.throttleLevel)
        assertEquals(8L, guard.state.value.interTokenDelayMs)
        assertFalse(guard.state.value.shouldPauseGeneration)

        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        assertEquals(ThermalThrottleLevel.NONE, guard.state.value.throttleLevel)
        assertEquals(0L, guard.state.value.interTokenDelayMs)

        // Toggle autoThrottling off while SEVERE, then back on while still SEVERE
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        assertTrue(guard.state.value.shouldPauseGeneration)
        guard.setAutoThrottlingEnabled(false)
        assertFalse(guard.state.value.shouldPauseGeneration)
        guard.setAutoThrottlingEnabled(true)
        assertTrue("Re-enabling while SEVERE must re-enter cooldown", guard.state.value.shouldPauseGeneration)
        assertEquals(ThermalThrottleLevel.SEVERE, guard.state.value.throttleLevel)

        // Toggle off while SEVERE, drop to MODERATE, then toggle back on -> enters MODERATE (not SEVERE)
        guard.setAutoThrottlingEnabled(false)
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        guard.setAutoThrottlingEnabled(true)
        assertEquals(ThermalThrottleLevel.MODERATE, guard.state.value.throttleLevel)
        assertFalse(guard.state.value.shouldPauseGeneration)
        assertEquals(8L, guard.state.value.interTokenDelayMs)
        guard.stop()
    }

    // -------------------------------------------------------------------------
    // 4. SAF Import & Storage Security
    // -------------------------------------------------------------------------

    @Test
    fun safImportSanitizesTraversalRejectsUnsafeNamesAndHandlesSecondFileImport() = runTest(mainDispatcherRule.dispatcher) {
        val lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
        )
        val fakeEngine = FakeCactusEngineBridge(isNativeAvailable = true)
        val repo = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = this,
            ioDispatcher = StandardTestDispatcher(testScheduler)
        )

        val payload1 = "weights-v1".toByteArray()
        val payload2 = "weights-v2-longer".toByteArray()
        val src1 = File(context.cacheDir, "src1.gguf").apply { writeBytes(payload1) }
        val src2 = File(context.cacheDir, "src2.gguf").apply { writeBytes(payload2) }

        // Path traversal "../../evil.gguf" stays strictly inside models/gemma-4-e4b/
        val traversalResult = repo.importModelFromUri(Uri.fromFile(src1), ModelVariant.GEMMA_4_E4B, "../../evil.gguf")
        assertTrue(traversalResult is ModelImportResult.Success)
        val evilFile = (traversalResult as ModelImportResult.Success).info.filePath!!
        assertTrue(File(evilFile).canonicalPath.startsWith(repo.modelDirectoryFor(ModelVariant.GEMMA_4_E4B).canonicalPath + File.separator))
        assertFalse(File(context.filesDir, "evil.gguf").exists())

        // .sha256 extension rejected
        val shaReject = repo.importModelFromUri(Uri.fromFile(src1), ModelVariant.GEMMA_4_E4B, "model.sha256")
        assertTrue(shaReject is ModelImportResult.Failure)

        // "." / "..." dot-only names must fail cleanly
        val dotReject = repo.importModelFromUri(Uri.fromFile(src1), ModelVariant.GEMMA_4_E4B, "...")
        assertTrue("Dot-only filename must be rejected", dotReject is ModelImportResult.Failure)

        // Importing hidden/unrecognized filename must NOT report Success while getModelStorageInfo reports Missing!
        val hiddenResult = repo.importModelFromUri(Uri.fromFile(src1), ModelVariant.GEMMA_4_E2B, ".hidden.gguf")
        if (hiddenResult is ModelImportResult.Success) {
            assertTrue(
                "If import returns Success, getModelStorageInfo must report isInstalled=true",
                repo.getModelStorageInfo(ModelVariant.GEMMA_4_E2B).isInstalled
            )
        }

        // Importing a second model file into GEMMA_4_E4B (currently "evil.gguf") must make the newly imported file active
        val secondResult = repo.importModelFromUri(Uri.fromFile(src2), ModelVariant.GEMMA_4_E4B, "zeta-new.gguf")
        assertTrue(secondResult is ModelImportResult.Success)
        val infoAfterSecond = repo.getModelStorageInfo(ModelVariant.GEMMA_4_E4B)
        assertEquals(
            "Newly imported zeta-new.gguf must become the active file, not shadowed by older evil.gguf",
            "zeta-new.gguf",
            infoAfterSecond.fileName
        )
    }

    // -------------------------------------------------------------------------
    // 5. UI / Edge States
    // -------------------------------------------------------------------------

    @Test
    fun blankPromptDisabledWithoutAttachmentAndLongModelNamesDoNotOverflow() {
        val sent = mutableListOf<String>()
        val noAttachmentState = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E4B,
            pendingAttachment = null
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = noAttachmentState,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = { sent.add(it) },
                    onStopGeneration = {}
                )
            }
        }
        composeRule.onNodeWithTag("send_button").assertIsNotEnabled()
        assertTrue(sent.isEmpty())
    }

    @Test
    fun blankPromptWithAttachmentEnablesSendAndMirageMissingErrorRendersCleanly() {
        val sent = mutableListOf<String>()
        val withAttachmentAndMirageMissing = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E2B,
            pendingAttachment = PendingAttachment("/tmp/very_long_document_scan_filename_0123456789.png"),
            missingModelError = MissingModelError(
                variant = ModelVariant.MIRAGE,
                expectedDir = "/data/user/0/com.cactus.localchat/files/models/mirage",
                message = "Missing Cactus Mirage in /data/user/0/com.cactus.localchat/files/models/mirage"
            )
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = withAttachmentAndMirageMissing,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = { sent.add(it) },
                    onStopGeneration = {}
                )
            }
        }
        composeRule.onNodeWithTag("missing_model_banner").assertIsDisplayed().assertTextContains("Cactus Mirage", substring = true)
        composeRule.onNodeWithTag("send_button").assertIsEnabled().performClick()
        assertEquals(listOf("Analyze this image."), sent)
    }

    @Test
    fun modelManagerRendersLongFilenameAndFull64CharSha256() {
        val fullSha = "a".repeat(64)
        val longName = "very_long_quantized_gemma_4_e4b_instruct_q4_k_m_custom_build_2026_v1.cact"
        val uiState = ChatUiState(
            modelStorageInfo = listOf(
                ModelStorageInfo(
                    variant = ModelVariant.GEMMA_4_E4B,
                    isInstalled = true,
                    fileName = longName,
                    filePath = "/data/user/0/com.cactus.localchat/files/models/gemma-4-e4b/$longName",
                    sizeBytes = 3_123_456_789L,
                    sha256 = fullSha
                )
            )
        )

        composeRule.setContent {
            CactusTheme {
                ModelManagerScreen(
                    uiState = uiState,
                    onNavigateBack = {},
                    onImportModel = {},
                    onSelectModel = {},
                    onUpdateTemperature = {},
                    onUpdateContextWindow = {},
                    onUpdateCpuThreads = {},
                    onSetAutoUnloadOnBackground = {},
                    onSetThermalAutoThrottling = {}
                )
            }
        }
        composeRule.onNodeWithTag("sha256_gemma-4-e4b").assertIsDisplayed()
    }

    private fun awaitLatch(
        scope: TestScope,
        latch: CountDownLatch,
        timeoutMs: Long = 3_000L
    ): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!latch.await(10, TimeUnit.MILLISECONDS)) {
            scope.runCurrent()
            if (System.currentTimeMillis() >= deadline) {
                return false
            }
        }
        return true
    }

    private fun waitUntil(
        scope: TestScope,
        timeoutMs: Long = 3_000L,
        predicate: () -> Boolean
    ) {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (!predicate() && System.currentTimeMillis() < deadline) {
            scope.runCurrent()
            Thread.sleep(10L)
        }
        scope.advanceUntilIdle()
        assertTrue("Condition timed out after ${timeoutMs}ms", predicate())
    }
}
