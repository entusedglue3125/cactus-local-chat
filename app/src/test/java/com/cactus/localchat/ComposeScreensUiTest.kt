package com.cactus.localchat

import android.content.ClipboardManager
import android.content.Context
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToIndex
import androidx.compose.ui.test.performScrollToNode
import androidx.compose.ui.test.performTextInput
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.model.ChatMessage
import com.cactus.localchat.model.InferenceConfig
import com.cactus.localchat.model.MessageRole
import com.cactus.localchat.model.MirageOcrResult
import com.cactus.localchat.model.MissingModelError
import com.cactus.localchat.model.ModelStorageInfo
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.model.OcrTextBlock
import com.cactus.localchat.model.ThermalBatteryState
import com.cactus.localchat.model.ThermalThrottleLevel
import com.cactus.localchat.ui.ChatScreen
import com.cactus.localchat.ui.ModelManagerScreen
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.state.PendingAttachment
import com.cactus.localchat.ui.theme.CactusTheme
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp")
class ComposeScreensUiTest {

    private val lazyListMatcher = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)

    @get:Rule
    val composeRule = createComposeRule()

    private fun resolveProjectDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return when {
            File(cwd, "src/main/res/values/strings.xml").exists() -> cwd.parentFile ?: cwd
            File(cwd, "app/src/main/res/values/strings.xml").exists() -> cwd
            else -> cwd
        }
    }

    @Test
    fun chatScreenDisplaysTopBarIndicatorsThermalBannersAndMissingModelCta() {
        var toggleModelCount = 0
        var openModelManagerCount = 0

        val uiState = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E4B,
            thermalState = ThermalBatteryState(
                thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
                batteryTempC = 36.4f,
                isCharging = true,
                ramUsedGb = 3.8f,
                throttleLevel = ThermalThrottleLevel.SEVERE,
                isFastChargingHot = true,
                shouldPauseGeneration = true,
                shouldUnloadModels = true,
                statusBannerMessage = "Cooling down...",
                warningBadgeText = "Charging thermal limit (>39C)"
            ),
            missingModelError = MissingModelError(
                variant = ModelVariant.GEMMA_4_E4B,
                expectedDir = "/data/user/0/com.cactus.localchat/files/models/gemma-4-e4b",
                message = "Gemma 4 E4B weights not found"
            )
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = uiState,
                    onToggleModelMode = { toggleModelCount++ },
                    onOpenModelManager = { openModelManagerCount++ },
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = {},
                    onStopGeneration = {}
                )
            }
        }

        // Model Mode Pill & Thermal/RAM Indicator
        composeRule.onNodeWithTag("model_mode_pill").assertIsDisplayed().assertTextContains("Quality: E4B")
        composeRule.onNodeWithTag("model_mode_pill").performClick()
        assertEquals(1, toggleModelCount)

        composeRule.onNodeWithTag("thermal_ram_indicator").assertIsDisplayed().assertTextContains("36°C • 3.8 GB")
        composeRule.onNodeWithTag("thermal_warning_badge").assertIsDisplayed()
        composeRule.onNodeWithText("Charging thermal limit (>39C)").assertIsDisplayed()
        composeRule.onNodeWithTag("cooling_down_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Cooling down...").assertIsDisplayed()

        // Missing-model banner + Open Model Manager CTA
        composeRule.onNodeWithTag("missing_model_banner").assertIsDisplayed()
        composeRule.onNodeWithText("Open Model Manager").assertIsDisplayed().performClick()
        assertEquals(1, openModelManagerCount)
    }

    @Test
    fun chatScreenDisplaysOcrDetailsMarkdownCopyAndComposerWithOcrPreview() {
        var cameraClickCount = 0
        var galleryClickCount = 0
        var deepOcrToggleValue: Boolean? = null
        var lastSentText: String? = null

        val mirageResult = MirageOcrResult(
            sceneDescription = "Coffee shop receipt",
            objects = listOf("receipt", "cup"),
            textBlocks = listOf(OcrTextBlock("ESPRESSO $4.00", 0.95f, null)),
            rawJson = """{"scene_description":"Coffee shop receipt"}"""
        )

        val assistantMarkdown = """
            Here is the Kotlin snippet:

            ```kotlin
            val total = 42
            ```
        """.trimIndent()

        val uiState = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E4B,
            thermalState = ThermalBatteryState(
                batteryTempC = 35.0f,
                ramUsedGb = 3.2f
            ),
            pendingAttachment = PendingAttachment(
                imagePath = "/tmp/sample.jpg",
                deepDocumentOcr = false
            ),
            messages = listOf(
                ChatMessage(
                    id = "u1",
                    role = MessageRole.USER,
                    content = "Summarize this receipt",
                    imagePath = "/tmp/sample.jpg",
                    mirageOcrResult = mirageResult
                ),
                ChatMessage(
                    id = "a1",
                    role = MessageRole.ASSISTANT,
                    content = assistantMarkdown,
                    modelLabel = "Gemma 4 E4B"
                )
            )
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = uiState,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = { cameraClickCount++ },
                    onAttachImageFromGallery = { galleryClickCount++ },
                    onToggleDeepDocumentOcr = { deepOcrToggleValue = it },
                    onClearAttachment = {},
                    onSendMessage = { lastSentText = it },
                    onStopGeneration = {}
                )
            }
        }

        // Collapsible Mirage OCR <details> chip (scroll LazyColumn to user message item)
        composeRule.onNode(lazyListMatcher).performScrollToIndex(0)
        composeRule.onNodeWithTag("ocr_details_chip").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_details_expanded").assertDoesNotExist()
        composeRule.onNodeWithTag("ocr_details_chip").performClick()
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("ocr_details_expanded"))
        composeRule.onNodeWithTag("ocr_details_expanded").assertIsDisplayed()
        composeRule.onNodeWithText("Scene: Coffee shop receipt").assertIsDisplayed()
        composeRule.onNodeWithTag("ocr_details_chip").performClick()
        composeRule.onNodeWithTag("ocr_details_expanded").assertDoesNotExist()

        // Markdown code block Copy button -> copies raw code to clipboard
        composeRule.onNode(lazyListMatcher).performScrollToIndex(1)
        composeRule.onNodeWithTag("copy_code_button").assertIsDisplayed().performClick()
        val context = ApplicationProvider.getApplicationContext<Context>()
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        val copiedText = clipboard.primaryClip?.getItemAt(0)?.text?.toString()
        assertEquals("val total = 42", copiedText)

        // Inline OcrPreviewSheet + Deep Document OCR toggle + composer remains accessible
        composeRule.onNodeWithTag("ocr_preview_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("deep_document_ocr_chip").assertIsDisplayed().performClick()
        assertEquals(true, deepOcrToggleValue)

        composeRule.onNodeWithTag("camera_button").assertIsDisplayed().performClick()
        assertEquals(1, cameraClickCount)
        composeRule.onNodeWithTag("gallery_button").assertIsDisplayed().performClick()
        assertEquals(1, galleryClickCount)

        composeRule.onNodeWithTag("chat_input").assertIsDisplayed().performTextInput("Check total")
        composeRule.onNodeWithTag("send_button").assertIsDisplayed().assertIsEnabled().performClick()
        assertEquals("Check total", lastSentText)
    }

    @Test
    fun chatScreenShowsStopGenerationButtonAndEcoPillWhenStreaming() {
        var stopClicks = 0
        val uiState = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E2B,
            isGenerating = true
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = uiState,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = {},
                    onStopGeneration = { stopClicks++ }
                )
            }
        }

        composeRule.onNodeWithTag("model_mode_pill").assertIsDisplayed().assertTextContains("Eco: E2B")
        composeRule.onNodeWithTag("stop_generation_button").assertIsDisplayed().performClick()
        assertEquals(1, stopClicks)
        composeRule.onNodeWithTag("send_button").assertDoesNotExist()
    }

    @Test
    fun modelManagerScreenRendersModelCardsSha256SlidersAndToggles() {
        val importedVariants = mutableListOf<ModelVariant>()
        var autoUnloadChanged: Boolean? = null
        var thermalThrottlingChanged: Boolean? = null

        val uiState = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E4B,
            config = InferenceConfig(
                temperature = 0.7f,
                contextWindow = 2048,
                cpuThreads = 4,
                autoUnloadOnBackground = true,
                thermalAutoThrottling = true
            ),
            modelStorageInfo = listOf(
                ModelStorageInfo(
                    variant = ModelVariant.GEMMA_4_E4B,
                    isInstalled = true,
                    fileName = "gemma-4-e4b.cact",
                    filePath = "/data/user/0/com.cactus.localchat/files/models/gemma-4-e4b/gemma-4-e4b.cact",
                    sizeBytes = 2_400_000_000L,
                    sha256 = "abcdef1234567890"
                ),
                ModelStorageInfo(
                    variant = ModelVariant.GEMMA_4_E2B,
                    isInstalled = false,
                    fileName = null,
                    filePath = null,
                    sizeBytes = 0L,
                    sha256 = null
                ),
                ModelStorageInfo(
                    variant = ModelVariant.MIRAGE,
                    isInstalled = true,
                    fileName = "mirage.cact",
                    filePath = "/data/user/0/com.cactus.localchat/files/models/mirage/mirage.cact",
                    sizeBytes = 22_000_000L,
                    sha256 = "9988776655443322"
                )
            )
        )

        composeRule.setContent {
            CactusTheme {
                ModelManagerScreen(
                    uiState = uiState,
                    onNavigateBack = {},
                    onImportModel = { importedVariants.add(it) },
                    onSelectModel = {},
                    onUpdateTemperature = {},
                    onUpdateContextWindow = {},
                    onUpdateCpuThreads = {},
                    onSetAutoUnloadOnBackground = { autoUnloadChanged = it },
                    onSetThermalAutoThrottling = { thermalThrottlingChanged = it }
                )
            }
        }

        // Model cards + SHA-256 + Import buttons
        composeRule.onNodeWithTag("status_gemma-4-e4b").assertIsDisplayed().assertTextContains("Installed")
        composeRule.onNodeWithTag("sha256_gemma-4-e4b").assertIsDisplayed().assertTextContains("abcdef1234567890", substring = true)
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("import_gemma-4-e4b"))
        composeRule.onNodeWithTag("import_gemma-4-e4b").performClick()

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("status_gemma-4-e2b"))
        composeRule.onNodeWithTag("status_gemma-4-e2b").assertIsDisplayed().assertTextContains("Missing")
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("import_gemma-4-e2b"))
        composeRule.onNodeWithTag("import_gemma-4-e2b").performClick()

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("sha256_mirage"))
        composeRule.onNodeWithTag("sha256_mirage").assertIsDisplayed().assertTextContains("9988776655443322", substring = true)
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("import_mirage"))
        composeRule.onNodeWithTag("import_mirage").performClick()

        assertEquals(
            listOf(ModelVariant.GEMMA_4_E4B, ModelVariant.GEMMA_4_E2B, ModelVariant.MIRAGE),
            importedVariants
        )

        // Sliders
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("slider_temperature"))
        composeRule.onNodeWithTag("slider_temperature").assertIsDisplayed()
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("slider_context_window"))
        composeRule.onNodeWithTag("slider_context_window").assertIsDisplayed()
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("slider_cpu_threads"))
        composeRule.onNodeWithTag("slider_cpu_threads").assertIsDisplayed()

        // Toggles
        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("toggle_auto_unload"))
        composeRule.onNodeWithTag("toggle_auto_unload").assertIsDisplayed().performClick()
        assertEquals(false, autoUnloadChanged)

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("toggle_thermal_throttling"))
        composeRule.onNode(hasTestTag("toggle_thermal_throttling")).assertIsDisplayed().performClick()
        assertEquals(false, thermalThrottlingChanged)
    }

    @Test
    fun chatScreenRendersBreathingIndicatorModelLoadBarAndModalSheets() {
        var selectedModel: ModelVariant? = null
        var updatedPrompt: String? = null
        var regeneratedCount = 0

        val streamingUiState = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E4B,
            isLoadingModel = true,
            modelLoadLabel = "Warming Gemma 4 E4B into RAM...",
            isGenerating = true,
            tokensPerSec = 18.4f,
            ttftMs = 140L,
            messages = listOf(
                ChatMessage(
                    id = "m-user",
                    role = MessageRole.USER,
                    content = "Hello"
                ),
                ChatMessage(
                    id = "m-assistant",
                    role = MessageRole.ASSISTANT,
                    content = "",
                    modelLabel = "Gemma 4 E4B",
                    isStreaming = true
                )
            )
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = streamingUiState,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = {},
                    onStopGeneration = {},
                    onSelectModel = { selectedModel = it },
                    onUpdateSystemPrompt = { updatedPrompt = it },
                    onRegenerateLastResponse = { regeneratedCount++ }
                )
            }
        }

        composeRule.onNodeWithTag("model_load_bar").assertIsDisplayed()
        composeRule.onNodeWithTag("breathing_inference_indicator").assertIsDisplayed()

        composeRule.onNodeWithTag("model_switcher_button").performClick()
        composeRule.onNodeWithTag("model_switcher_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("switcher_option_GEMMA_4_E2B").performClick()
        assertEquals(ModelVariant.GEMMA_4_E2B, selectedModel)

        composeRule.onNodeWithTag("system_prompt_button").performClick()
        composeRule.onNodeWithTag("system_prompt_sheet").assertIsDisplayed()
        composeRule.onNodeWithTag("system_prompt_input").performTextInput("Be concise.")
        composeRule.onNodeWithTag("save_system_prompt_button").performClick()
        assertEquals("Be concise.", updatedPrompt)

        composeRule.onNodeWithTag("thermal_ram_indicator").performClick()
        composeRule.onNodeWithTag("hardware_telemetry_sheet").assertIsDisplayed()
        composeRule.onNodeWithText("18.4 tok/s").assertIsDisplayed()
        composeRule.onNodeWithText("140 ms").assertIsDisplayed()
    }

    @Test
    fun chatScreenShowsRegenerateAndCopyButtonMorphsToCopied() {
        var regeneratedCount = 0
        val completedUiState = ChatUiState(
            activeModel = ModelVariant.GEMMA_4_E4B,
            isGenerating = false,
            tokensPerSec = 14.2f,
            ttftMs = 95L,
            messages = listOf(
                ChatMessage(
                    id = "m-user-2",
                    role = MessageRole.USER,
                    content = "Show code"
                ),
                ChatMessage(
                    id = "m-assistant-2",
                    role = MessageRole.ASSISTANT,
                    content = "Here is code:\n\n```kotlin\nval x = 1\n```",
                    modelLabel = "Gemma 4 E4B",
                    isStreaming = false
                )
            )
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = completedUiState,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = {},
                    onStopGeneration = {},
                    onRegenerateLastResponse = { regeneratedCount++ }
                )
            }
        }

        composeRule.onNode(lazyListMatcher).performScrollToIndex(1)
        composeRule.waitUntil(timeoutMillis = 3_000L) {
            composeRule.onAllNodes(hasTestTag("copy_code_button")).fetchSemanticsNodes().isNotEmpty()
        }
        composeRule.onNodeWithTag("regenerate_button").assertIsDisplayed().performClick()
        assertEquals(1, regeneratedCount)

        composeRule.onNodeWithTag("copy_code_button").assertIsDisplayed().performClick()
        composeRule.onNodeWithText("Copied").assertIsDisplayed()
    }

    @Test
    fun ocrPreviewSheetDisplaysAllSixMirageTaskOptionsAndSubControls() {
        var currentConfig = com.cactus.localchat.model.MirageTaskConfig()

        composeRule.setContent {
            val attachmentState = androidx.compose.runtime.remember {
                androidx.compose.runtime.mutableStateOf(
                    PendingAttachment(
                        imagePath = "/tmp/local_capture.jpg",
                        deepDocumentOcr = false,
                        mirageConfig = currentConfig
                    )
                )
            }
            CactusTheme {
                com.cactus.localchat.ui.OcrPreviewSheet(
                    attachment = attachmentState.value,
                    onToggleDeepDocumentOcr = { enabled ->
                        attachmentState.value = attachmentState.value.copy(deepDocumentOcr = enabled)
                    },
                    onClearAttachment = {},
                    onUpdateMirageConfig = { updated ->
                        currentConfig = updated
                        attachmentState.value = attachmentState.value.copy(
                            mirageConfig = updated,
                            deepDocumentOcr = false
                        )
                    }
                )
            }
        }

        // All 6 Cactus Mirage option chips exist
        composeRule.onNodeWithTag("mirage_task_scene").assertExists()
        composeRule.onNodeWithTag("mirage_task_objects").assertExists()
        composeRule.onNodeWithTag("mirage_task_mask").assertExists()
        composeRule.onNodeWithTag("mirage_task_regions").assertExists()
        composeRule.onNodeWithTag("mirage_task_relations").assertExists()
        composeRule.onNodeWithTag("mirage_task_form").assertExists()

        // Selecting Segment and Form Fill reveals their controls and updates MirageTaskConfig
        composeRule.onNodeWithTag("mirage_task_mask").performClick()
        composeRule.onNodeWithTag("mirage_mask_bitmap").performClick()
        assertEquals(com.cactus.localchat.model.MirageMaskFormat.BITMAP, currentConfig.maskFormat)

        composeRule.onNodeWithTag("mirage_task_form").performClick()
        composeRule.onNodeWithTag("mirage_form_input").assertIsDisplayed()
        composeRule.onNodeWithTag("mirage_lang_de").performClick()
        assertEquals(com.cactus.localchat.model.MirageLanguage.GERMAN, currentConfig.language)
    }

    @Test
    fun chatScreenRendersYoloMaskOverlayWhatItIsStripAndInspectorDialog() {
        val annotatedResult = MirageOcrResult(
            sceneDescription = "Coffee cup beside laptop",
            objects = listOf("laptop", "cup"),
            detectedObjects = listOf(
                com.cactus.localchat.model.MirageDetectedObject(
                    id = 1,
                    name = "laptop",
                    description = "silver laptop",
                    confidence = 0.94f,
                    boundingBox = com.cactus.localchat.model.OcrBoundingBox(100f, 150f, 800f, 700f),
                    hasMask = true,
                    polygonCount = 1,
                    maskPolygons = listOf(
                        listOf(
                            com.cactus.localchat.model.MiragePoint(100f, 150f),
                            com.cactus.localchat.model.MiragePoint(800f, 150f),
                            com.cactus.localchat.model.MiragePoint(800f, 700f),
                        )
                    )
                )
            ),
            textBlocks = listOf(
                OcrTextBlock(
                    text = "CAPPUCCINO",
                    confidence = 0.92f,
                    boundingBox = com.cactus.localchat.model.OcrBoundingBox(50f, 50f, 300f, 110f)
                )
            ),
            rawJson = "{}"
        )

        val uiState = ChatUiState(
            messages = listOf(
                ChatMessage(
                    id = "yolo-msg-1",
                    role = MessageRole.USER,
                    content = "What is this?",
                    imagePath = "/tmp/fake_yolo.jpg",
                    mirageOcrResult = annotatedResult
                )
            )
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = uiState,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = {},
                    onStopGeneration = {}
                )
            }
        }

        composeRule.onNodeWithTag("message_yolo_overlay").assertIsDisplayed()
        composeRule.onNodeWithTag("what_it_is_strip").assertIsDisplayed()
        composeRule.onNodeWithTag("open_yolo_inspector").assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("yolo_inspector_dialog").assertIsDisplayed()
    }

    @Test
    fun zeroEmojisExistInUiStringsAndMainSourceFiles() {
        val projectDir = resolveProjectDir()
        val filesToScan = mutableListOf<File>()
        filesToScan.add(File(projectDir, "app/src/main/res/values/strings.xml"))
        filesToScan.addAll(
            File(projectDir, "app/src/main/java")
                .walkTopDown()
                .filter { it.isFile && it.extension == "kt" }
                .toList()
        )

        filesToScan.forEach { file ->
            assertTrue("Expected file ${file.absolutePath}", file.isFile)
            val text = file.readText()
            var index = 0
            while (index < text.length) {
                val cp = text.codePointAt(index)
                assertFalse(
                    "Emoji code point U+${Integer.toHexString(cp)} found in ${file.name}",
                    isEmojiCodePoint(cp)
                )
                index += Character.charCount(cp)
            }
        }
    }

    private fun isEmojiCodePoint(cp: Int): Boolean {
        return cp in 0x1F300..0x1FAFF ||
            cp in 0x2600..0x27BF ||
            cp == 0xFE0F ||
            cp == 0x200D ||
            cp in 0x1F1E6..0x1F1FF
    }
}
