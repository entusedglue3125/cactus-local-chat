package com.cactus.localchat

import android.content.Context
import android.os.PowerManager
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.data.CactusInferenceRepository
import com.cactus.localchat.model.ChatMessage
import com.cactus.localchat.model.MessageRole
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.thermal.ThermalBatteryGuard
import com.cactus.localchat.ui.ChatViewModel
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.UnconfinedTestDispatcher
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
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ChatViewModelPipelineTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    private lateinit var context: Context
    private lateinit var fakeEngine: FakeCactusEngineBridge
    private lateinit var telemetrySource: FakeThermalTelemetrySource
    private lateinit var thermalGuard: ThermalBatteryGuard
    private lateinit var lifecycleOwner: TestLifecycleOwner

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.filesDir, "models").deleteRecursively()
        fakeEngine = FakeCactusEngineBridge(isNativeAvailable = true)
        telemetrySource = FakeThermalTelemetrySource(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            batteryTempC = 33.0f,
            isCharging = false,
            memoryUsageGb = 3.8f
        )
        thermalGuard = ThermalBatteryGuard(telemetrySource).apply { start() }
        lifecycleOwner = TestLifecycleOwner(
            initialState = Lifecycle.State.STARTED,
            coroutineDispatcher = UnconfinedTestDispatcher(mainDispatcherRule.dispatcher.scheduler)
        )
    }

    @After
    fun tearDown() {
        thermalGuard.stop()
        File(context.filesDir, "models").deleteRecursively()
    }

    private fun createViewModel(scope: TestScope): ChatViewModel {
        val repository = CactusInferenceRepository(
            context = context,
            engine = fakeEngine,
            processLifecycle = lifecycleOwner.lifecycle,
            scope = scope,
            ioDispatcher = Dispatchers.IO
        )
        return ChatViewModel(
            repository = repository,
            thermalGuard = thermalGuard,
            ioDispatcher = Dispatchers.IO
        )
    }

    private fun waitForIdleCondition(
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

    @Test
    fun twoStageMirageOcrInjectsOcrContextIntoActiveGemmaModel() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E2B)
        createDummyModelFile(context, ModelVariant.MIRAGE)

        val vm = createViewModel(this)
        vm.toggleModelMode() // Switch to Eco: E2B
        assertEquals(ModelVariant.GEMMA_4_E2B, vm.uiState.value.activeModel)

        // Update context window to 4096; OCR mode allows up to 4096
        vm.updateContextWindow(4096)

        vm.attachImage("/tmp/receipt.jpg")
        assertNotNull(vm.uiState.value.pendingAttachment)
        assertFalse(vm.uiState.value.pendingAttachment!!.deepDocumentOcr)

        fakeEngine.tokensToEmit = listOf("Total ", "is ", "$42.50.")
        vm.sendMessage("What is the total?")

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && !it.isStreaming }
        }

        // Stage 1: Mirage ran
        assertEquals(1, fakeEngine.initMirageCalls.size)
        assertEquals(1, fakeEngine.runMirageOcrCalls.size)
        assertEquals("/tmp/receipt.jpg", fakeEngine.runMirageOcrCalls.single().imagePath)

        // Stage 2: Active Gemma 4 E2B received <ocr_context> with imagePath == null
        assertEquals(1, fakeEngine.initModelCalls.size)
        assertTrue(fakeEngine.initModelCalls.single().modelPath.contains("gemma-4-e2b"))
        assertEquals(4096, fakeEngine.initModelCalls.single().nCtx)

        val genCall = fakeEngine.generateCalls.single()
        assertNull("Two-stage Mirage mode passes imagePath=null to LLM", genCall.imagePath)
        assertTrue(genCall.prompt.contains("<ocr_context>"))
        assertTrue(genCall.prompt.contains("TOTAL $42.50"))
        assertTrue(genCall.prompt.contains("What is the total?"))

        val userMsg = vm.uiState.value.messages.first { it.role == MessageRole.USER }
        assertNotNull(userMsg.mirageOcrResult)
        assertFalse(userMsg.usedDeepDocumentOcr)

        val assistantMsg = vm.uiState.value.messages.first { it.role == MessageRole.ASSISTANT }
        assertEquals("Total is $42.50.", assistantMsg.content)
        assertEquals(ModelVariant.GEMMA_4_E2B.displayName, assistantMsg.modelLabel)
    }

    @Test
    fun deepDocumentOcrBypassesMirageAndForcesGemma4E4B() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.GEMMA_4_E2B)
        createDummyModelFile(context, ModelVariant.MIRAGE)

        val vm = createViewModel(this)
        vm.toggleModelMode() // Currently Eco: E2B
        assertEquals(ModelVariant.GEMMA_4_E2B, vm.uiState.value.activeModel)

        vm.attachImage("/tmp/dense_contract.png")
        vm.setDeepDocumentOcr(true)
        assertTrue(vm.uiState.value.pendingAttachment!!.deepDocumentOcr)

        fakeEngine.tokensToEmit = listOf("Clause 4.2 ", "verified.")
        vm.sendMessage("Read clause 4.2")

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && !it.isStreaming }
        }

        // Mirage MUST NOT be initialized or executed
        assertTrue("Mirage init must be bypassed", fakeEngine.initMirageCalls.isEmpty())
        assertTrue("Mirage OCR must be bypassed", fakeEngine.runMirageOcrCalls.isEmpty())

        // Gemma 4 E4B MUST be forced with direct imagePath
        assertEquals(1, fakeEngine.initModelCalls.size)
        assertTrue(fakeEngine.initModelCalls.single().modelPath.contains("gemma-4-e4b"))

        val genCall = fakeEngine.generateCalls.single()
        assertEquals("/tmp/dense_contract.png", genCall.imagePath)
        assertFalse(genCall.prompt.contains("<ocr_context>"))

        val userMsg = vm.uiState.value.messages.first { it.role == MessageRole.USER }
        assertNull(userMsg.mirageOcrResult)
        assertTrue(userMsg.usedDeepDocumentOcr)

        val assistantMsg = vm.uiState.value.messages.first { it.role == MessageRole.ASSISTANT }
        assertEquals(ModelVariant.GEMMA_4_E4B.displayName, assistantMsg.modelLabel)
        assertTrue(assistantMsg.usedDeepDocumentOcr)
    }

    @Test
    fun threadClampingContextWindowCapsAndSlidingWindowTrimmerAreEnforced() = runTest(mainDispatcherRule.dispatcher) {
        val vm = createViewModel(this)

        // Default 4 threads, clamped to 1..8
        assertEquals(4, vm.uiState.value.config.cpuThreads)
        vm.updateCpuThreads(0)
        assertEquals(1, vm.uiState.value.config.cpuThreads)
        vm.updateCpuThreads(16)
        assertEquals(8, vm.uiState.value.config.cpuThreads)

        // Context window caps: 2048 standard chat, 4096 OCR mode
        vm.updateContextWindow(4096)
        assertEquals(2048, vm.effectiveContextLimit(isOcrMode = false))
        assertEquals(4096, vm.effectiveContextLimit(isOcrMode = true))

        vm.updateContextWindow(512)
        assertEquals(1024, vm.effectiveContextLimit(isOcrMode = false))
        assertEquals(1024, vm.effectiveContextLimit(isOcrMode = true))

        // Sliding window trimming preserves chronological order and latest turn
        val turn1 = ChatMessage(id = "1", role = MessageRole.USER, content = "A".repeat(800)) // ~208 tokens
        val turn2 = ChatMessage(id = "2", role = MessageRole.ASSISTANT, content = "B".repeat(800)) // ~208 tokens
        val turn3 = ChatMessage(id = "3", role = MessageRole.USER, content = "C".repeat(800)) // ~208 tokens
        val turn4 = ChatMessage(id = "4", role = MessageRole.ASSISTANT, content = "D".repeat(400)) // ~108 tokens

        // Budget = maxContextTokens(1024) - reserved(512) = 512 tokens
        // From end: turn4(108) + turn3(208) = 316 <= 512; adding turn2(+208=524) exceeds 512 -> stops.
        val trimmed = vm.trimConversationHistory(
            messages = listOf(turn1, turn2, turn3, turn4),
            maxContextTokens = 1024,
            reservedResponseTokens = 512
        )
        assertEquals(listOf("3", "4"), trimmed.map { it.id })

        // Even if latest message alone exceeds budget, latest turn is always retained
        val hugeLatest = ChatMessage(id = "latest", role = MessageRole.USER, content = "Z".repeat(5000))
        val trimmedHuge = vm.trimConversationHistory(
            messages = listOf(turn1, hugeLatest),
            maxContextTokens = 1024,
            reservedResponseTokens = 512
        )
        assertEquals(listOf("latest"), trimmedHuge.map { it.id })
    }

    @Test
    fun severeThermalCancelsStreamingUnloadsModelsBlocksAndRecoversOnLight() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)

        val startedLatch = CountDownLatch(1)
        fakeEngine.tokensToEmit = listOf("Working")
        fakeEngine.blockGenerateUntilCancelled = true
        fakeEngine.activeGenerationStartedLatch = startedLatch

        val vm = createViewModel(this)
        vm.sendMessage("Start long generation")

        val startDeadline = System.currentTimeMillis() + 2_000L
        while (!startedLatch.await(10, TimeUnit.MILLISECONDS)) {
            runCurrent()
            if (System.currentTimeMillis() >= startDeadline) {
                org.junit.Assert.fail("Generation should start")
            }
        }
        waitForIdleCondition(this) {
            vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && it.content.contains("Working") }
        }

        // Trigger THERMAL_STATUS_SEVERE
        telemetrySource.emitThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.statusMessage == "Cooling down..." &&
                fakeEngine.destroyCalls.isNotEmpty()
        }

        assertFalse(fakeEngine.cancelCalls.isEmpty())
        assertEquals("Cooling down...", vm.uiState.value.thermalState.statusBannerMessage)

        // Sending or opening session during cooldown is blocked and does not reload model
        val initCountBeforeCooldownSend = fakeEngine.initModelCalls.size
        val msgCountBeforeCooldownSend = vm.uiState.value.messages.size
        vm.onChatSessionOpened()
        vm.sendMessage("Should be blocked")
        advanceUntilIdle()
        assertEquals(initCountBeforeCooldownSend, fakeEngine.initModelCalls.size)
        assertEquals(msgCountBeforeCooldownSend, vm.uiState.value.messages.size)
        assertEquals("Cooling down...", vm.uiState.value.statusMessage)

        // Recover to THERMAL_STATUS_LIGHT
        fakeEngine.blockGenerateUntilCancelled = false
        fakeEngine.tokensToEmit = listOf("Recovered!")
        telemetrySource.emitThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)

        waitForIdleCondition(this) {
            vm.uiState.value.statusMessage == null &&
                !vm.uiState.value.thermalState.shouldUnloadModels
        }

        vm.sendMessage("Now recover")
        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.lastOrNull()?.content == "Recovered!"
        }
        assertEquals(initCountBeforeCooldownSend + 1, fakeEngine.initModelCalls.size)
    }

    @Test
    fun stopGenerationCancelsStreamingAndPreservesPartialResponse() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)

        val startedLatch = CountDownLatch(1)
        fakeEngine.tokensToEmit = listOf("Partial ", "answer")
        fakeEngine.blockGenerateUntilCancelled = true
        fakeEngine.activeGenerationStartedLatch = startedLatch

        val vm = createViewModel(this)
        vm.sendMessage("Tell me a story")

        val stopStartDeadline = System.currentTimeMillis() + 2_000L
        while (!startedLatch.await(10, TimeUnit.MILLISECONDS)) {
            runCurrent()
            if (System.currentTimeMillis() >= stopStartDeadline) {
                org.junit.Assert.fail("Generation should start before stop")
            }
        }
        waitForIdleCondition(this) {
            vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && it.content == "Partial answer" }
        }

        vm.stopGeneration()
        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.lastOrNull()?.isStreaming == false
        }

        assertFalse(fakeEngine.cancelCalls.isEmpty())
        val assistantMsg = vm.uiState.value.messages.last { it.role == MessageRole.ASSISTANT }
        assertEquals("Partial answer", assistantMsg.content)
        assertFalse(assistantMsg.isStreaming)
    }

    @Test
    fun missingModelWeightsProducesMissingModelErrorState() = runTest(mainDispatcherRule.dispatcher) {
        val vm = createViewModel(this)

        vm.onChatSessionOpened()
        waitForIdleCondition(this) { vm.uiState.value.missingModelError != null }

        val openErr = vm.uiState.value.missingModelError!!
        assertEquals(ModelVariant.GEMMA_4_E4B, openErr.variant)
        assertTrue(openErr.expectedDir.endsWith("models/gemma-4-e4b"))

        vm.dismissMissingModelError()
        assertNull(vm.uiState.value.missingModelError)

        // Also test missing Mirage weights when sending image in standard OCR mode
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        vm.attachImage("/tmp/doc.png")
        vm.sendMessage("Extract text")
        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating && vm.uiState.value.missingModelError != null
        }
        assertEquals(ModelVariant.MIRAGE, vm.uiState.value.missingModelError!!.variant)
    }

    @Test
    fun mirageOnlyOcrDisplaysExtractedSummaryWhenGemma4IsMissing() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.MIRAGE)
        fakeEngine.mirageJsonResponse = """
            {
              "scene": "Invoice receipt on desk",
              "objects": [{"label": "receipt"}],
              "text": [{"text": "Total: $42.50", "confidence": 0.95}]
            }
        """.trimIndent()

        val vm = createViewModel(this)
        vm.attachImage("/tmp/receipt_only.jpg")
        vm.sendMessage("Analyze this image.")

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.missingModelError != null &&
                vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && it.content.isNotBlank() }
        }

        val err = vm.uiState.value.missingModelError!!
        assertEquals(ModelVariant.GEMMA_4_E4B, err.variant)

        val assistantMsg = vm.uiState.value.messages.last { it.role == MessageRole.ASSISTANT }
        assertEquals(ModelVariant.MIRAGE.displayName, assistantMsg.modelLabel)
        assertTrue(assistantMsg.content.contains("Invoice receipt on desk"))
        assertTrue(assistantMsg.content.contains("receipt"))
        assertTrue(assistantMsg.content.contains("Total: $42.50"))
        assertTrue(assistantMsg.content.contains("Gemma 4 E4B"))
        assertFalse(assistantMsg.isStreaming)
    }

    @Test
    fun mirageDescriptionFlowsIntoGemmaAndPersistsAcrossFollowUpTurns() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.MIRAGE)
        fakeEngine.mirageJsonResponse = """
            {
              "description": "A developer debugging Kotlin code on a glowing gaming laptop.",
              "objects": ["laptop", "keyboard"],
              "text": [{"text": "ChatViewModel.kt", "confidence": 0.94}]
            }
        """.trimIndent()

        val vm = createViewModel(this)
        vm.attachImage("/tmp/laptop_screen.jpg")
        fakeEngine.tokensToEmit = listOf("This photo shows a developer debugging Kotlin code.")
        vm.sendMessage("Explain what you see")

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && !it.isStreaming }
        }

        val firstPrompt = fakeEngine.generateCalls.first().prompt
        assertTrue(firstPrompt.contains("<ocr_context>"))
        assertTrue(firstPrompt.contains("scene: A developer debugging Kotlin code on a glowing gaming laptop."))
        assertTrue(firstPrompt.contains("Based on the Cactus Mirage visual description"))
        assertTrue(firstPrompt.contains("Explain what you see"))

        fakeEngine.tokensToEmit = listOf("The visible filename is ChatViewModel.kt.")
        vm.sendMessage("What file is open?")

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.count { it.role == MessageRole.ASSISTANT && !it.isStreaming } == 2
        }

        val followUpPrompt = fakeEngine.generateCalls.last().prompt
        assertTrue(
            "Follow-up turn must retain compact Mirage description context",
            followUpPrompt.contains("scene: A developer debugging Kotlin code on a glowing gaming laptop.")
        )
        assertTrue(followUpPrompt.contains("ChatViewModel.kt"))
        assertFalse("Follow-up turn compacts out verbose raw_json", followUpPrompt.contains("raw_json:"))
    }

    @Test
    fun emptyGemmaResponseFallsBackToMirageExtractedSummary() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.MIRAGE)
        fakeEngine.mirageJsonResponse = """
            {
              "description": "Printed invoice on wooden desk",
              "objects": ["paper"],
              "text": [{"text": "Amount Due: $99.00", "confidence": 0.97}]
            }
        """.trimIndent()
        fakeEngine.tokensToEmit = emptyList()

        val vm = createViewModel(this)
        vm.attachImage("/tmp/empty_llm_test.jpg")
        vm.sendMessage("Explain this")

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && !it.isStreaming && it.content.isNotBlank() }
        }

        val assistantMsg = vm.uiState.value.messages.last { it.role == MessageRole.ASSISTANT }
        assertTrue(assistantMsg.content.contains("Printed invoice on wooden desk"))
        assertTrue(assistantMsg.content.contains("Amount Due: $99.00"))
        assertTrue(assistantMsg.content.contains("returned an empty response"))
    }

    @Test
    fun systemPromptTelemetryCountersWarmupPulseAndRegenerateWork() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        fakeEngine.tokensToEmit = listOf("First ", "draft ", "reply.")

        val vm = createViewModel(this)
        vm.onChatSessionOpened()
        waitForIdleCondition(this) {
            !vm.uiState.value.isLoadingModel && vm.uiState.value.modelReadyPulseCount > 0
        }
        assertEquals(1, vm.uiState.value.modelReadyPulseCount)

        vm.updateSystemPrompt("Always respond in uppercase.")
        vm.sendMessage("Ping")
        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && !it.isStreaming }
        }

        val firstPrompt = fakeEngine.generateCalls.last().prompt
        assertTrue(firstPrompt.startsWith("System: Always respond in uppercase."))
        assertNotNull(vm.uiState.value.ttftMs)
        assertTrue(vm.uiState.value.tokensPerSec > 0f)
        assertEquals(3, vm.uiState.value.emittedTokenCount)

        fakeEngine.tokensToEmit = listOf("REGENERATED.")
        vm.regenerateLastResponse()
        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.lastOrNull()?.content == "REGENERATED."
        }
        assertEquals(2, vm.uiState.value.messages.size)
        assertEquals("REGENERATED.", vm.uiState.value.messages.last().content)
    }

    @Test
    fun mirageTaskOptionsLanguageMaskFormatAndFormSchemaFlowEndToEnd() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.GEMMA_4_E4B)
        createDummyModelFile(context, ModelVariant.MIRAGE)

        fakeEngine.mirageJsonResponse = """
            {
              "scene": "Ein Schreibtisch mit Kaffeetasse",
              "objects": [
                {"id": 1, "name": "Kaffeetasse", "description": "ceramic mug", "score": 0.94, "bbox": [100, 200, 300, 400], "mask": {"polygons": [[[100, 200], [300, 200], [300, 400]]]}}
              ],
              "regions": [
                {"string": "CAFÉ #42", "score": 0.98, "bbox": [50, 50, 200, 90]}
              ],
              "relations": [
                {"subject": "Kaffeetasse", "predicate": "sits on", "object": "Schreibtisch"}
              ],
              "events": [
                {"actor": "mug", "action": "resting", "target": "desk"}
              ],
              "reasoning": "Ceramic mug positioned directly on flat desk surface.",
              "form": {
                "setting": {"value": "indoor", "probability": 0.99},
                "object_count": {"value": 1, "probability": 0.92}
              }
            }
        """.trimIndent()
        fakeEngine.tokensToEmit = listOf("It shows a coffee mug indoors.")

        val customConfig = com.cactus.localchat.model.MirageTaskConfig(
            selectedTasks = setOf(
                com.cactus.localchat.model.MirageTaskMode.SCENE_DESCRIPTION,
                com.cactus.localchat.model.MirageTaskMode.OBJECT_DETECTION,
                com.cactus.localchat.model.MirageTaskMode.IMAGE_SEGMENTATION,
                com.cactus.localchat.model.MirageTaskMode.OCR_TEXT,
                com.cactus.localchat.model.MirageTaskMode.SPATIAL_RELATIONS,
                com.cactus.localchat.model.MirageTaskMode.STRUCTURED_FORM,
            ),
            language = com.cactus.localchat.model.MirageLanguage.GERMAN,
            maskFormat = com.cactus.localchat.model.MirageMaskFormat.POLYGONS,
            detectionKeywords = "mug, desk",
            formSchemaJson = com.cactus.localchat.model.MirageFormPreset.SCENE_CHECKLIST.schemaJson,
        )

        val vm = createViewModel(this)
        vm.attachImage("/tmp/custom_capture.jpg")
        vm.updateMirageTaskConfig(customConfig)
        vm.sendMessage("Analyze all tasks")

        waitForIdleCondition(this) {
            !vm.uiState.value.isGenerating &&
                vm.uiState.value.messages.any { it.role == MessageRole.ASSISTANT && !it.isStreaming }
        }

        val nativeCall = fakeEngine.runMirageTaskCalls.last()
        assertEquals("de", nativeCall.language)
        assertEquals("mug, desk", nativeCall.keywords)
        assertTrue(nativeCall.optionsJson.contains("\"scene\""))
        assertTrue(nativeCall.optionsJson.contains("\"objects\""))
        assertTrue(nativeCall.optionsJson.contains("\"regions\""))
        assertTrue(nativeCall.optionsJson.contains("\"relations\""))
        assertTrue(nativeCall.optionsJson.contains("\"events\""))
        assertTrue(nativeCall.optionsJson.contains("\"reasoning\""))
        assertTrue(nativeCall.optionsJson.contains("\"mask_format\":\"polygons\""))
        assertTrue(nativeCall.optionsJson.contains("\"form\":{"))

        val userMsg = vm.uiState.value.messages.first { it.role == MessageRole.USER }
        val parsed = userMsg.mirageOcrResult!!
        assertEquals("Ein Schreibtisch mit Kaffeetasse", parsed.sceneDescription)
        assertEquals(1, parsed.detectedObjects.size)
        assertEquals(1, parsed.detectedObjects.first().id)
        assertEquals("Kaffeetasse sits on Schreibtisch", "${parsed.relations.first().subject} ${parsed.relations.first().predicate} ${parsed.relations.first().objectName}")
        assertEquals("setting", parsed.formDecisions.first().field)
        assertEquals("indoor", parsed.formDecisions.first().value)

        val gemmaPrompt = fakeEngine.generateCalls.last().prompt
        assertTrue(gemmaPrompt.contains("relations:"))
        assertTrue(gemmaPrompt.contains("events:"))
        assertTrue(gemmaPrompt.contains("reasoning:"))
        assertTrue(gemmaPrompt.contains("form_decisions:"))
        assertTrue(gemmaPrompt.contains("CAFÉ #42"))
    }

    @Test
    fun liveCameraRgbFrameDecodesYoloPolygonAndRleMasksAndRespectsThermalGuard() = runTest(mainDispatcherRule.dispatcher) {
        createDummyModelFile(context, ModelVariant.MIRAGE)
        fakeEngine.mirageJsonResponse = """
            {
              "scene": "Desk with monitor and cup",
              "objects": [
                {
                  "id": 1,
                  "name": "monitor",
                  "description": "ultrawide display",
                  "score": 0.91,
                  "bbox": [50, 80, 920, 620],
                  "mask": {"polygons": [[[50, 80], [920, 80], [920, 620], [50, 620]]]}
                },
                {
                  "id": 2,
                  "name": "cup",
                  "score": 0.86,
                  "bbox": [650, 640, 780, 820],
                  "mask": {"size": [4, 4], "counts": [4, 4, 4, 4]}
                }
              ],
              "regions": [
                {"string": "DELL", "score": 0.95, "bbox": [450, 560, 520, 600]}
              ]
            }
        """.trimIndent()

        val vm = createViewModel(this)
        val dummyRgb = ByteArray(16 * 16 * 3)
        val result = vm.analyzeLiveCameraFrame(
            rgbBytes = dummyRgb,
            width = 16,
            height = 16,
            config = com.cactus.localchat.model.MirageTaskConfig()
        )

        assertNotNull(result)
        assertEquals(2, result!!.detectedObjects.size)
        assertEquals(1, result.detectedObjects[0].maskPolygons.size)
        assertEquals(4, result.detectedObjects[0].maskPolygons[0].size)
        assertNotNull(result.detectedObjects[1].rleMask)
        assertEquals(4, result.detectedObjects[1].rleMask!!.width)
        assertEquals("DELL", result.textBlocks.single().text)

        val liveCall = fakeEngine.runMirageRgbCalls.single()
        assertEquals(16, liveCall.width)
        assertEquals(16, liveCall.height)
        assertTrue(liveCall.optionsJson.contains("\"mask_format\":\"polygons\""))
        assertTrue(liveCall.optionsJson.contains("\"text_conf\":0.2"))

        // Severe thermal status skips live camera analysis cleanly
        telemetrySource.emitThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        runCurrent()
        val pausedResult = vm.analyzeLiveCameraFrame(
            rgbBytes = dummyRgb,
            width = 16,
            height = 16,
            config = com.cactus.localchat.model.MirageTaskConfig()
        )
        assertNull(pausedResult)
    }
}
