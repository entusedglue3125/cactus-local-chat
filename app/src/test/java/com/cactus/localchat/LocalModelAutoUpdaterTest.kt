package com.cactus.localchat

import android.content.Context
import android.net.Uri
import android.os.PowerManager
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.testing.TestLifecycleOwner
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.data.CactusInferenceRepository
import com.cactus.localchat.data.LocalDocumentEntry
import com.cactus.localchat.data.LocalModelAutoUpdater
import com.cactus.localchat.data.OfflineUpdateSource
import com.cactus.localchat.model.AutoUpdateConfig
import com.cactus.localchat.model.AutoUpdateState
import com.cactus.localchat.model.AutoUpdateStatus
import com.cactus.localchat.model.ModelLoadResult
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.thermal.ThermalBatteryGuard
import com.cactus.localchat.ui.ChatViewModel
import com.cactus.localchat.ui.ModelManagerScreen
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.theme.CactusTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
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

private class FakeOfflineUpdateSource : OfflineUpdateSource {
    val entriesByTree = mutableMapOf<String, MutableList<LocalDocumentEntry>>()
    val payloadsById = mutableMapOf<String, ByteArray>()
    var label: String = "LocalUpdates"

    fun putFile(
        treeUri: String,
        id: String,
        name: String,
        content: ByteArray,
        lastModifiedMs: Long = 1_000L,
        parentVariantHint: ModelVariant? = null
    ) {
        val list = entriesByTree.getOrPut(treeUri) { mutableListOf() }
        list.removeAll { it.id == id }
        list.add(
            LocalDocumentEntry(
                id = id,
                name = name,
                isDirectory = false,
                sizeBytes = content.size.toLong(),
                lastModifiedMs = lastModifiedMs,
                parentVariantHint = parentVariantHint
            )
        )
        payloadsById[id] = content
    }

    override fun listEntries(treeUri: String): List<LocalDocumentEntry> {
        return entriesByTree[treeUri]?.toList().orEmpty()
    }

    override fun openInputStream(treeUri: String, entry: LocalDocumentEntry): InputStream? {
        val bytes = payloadsById[entry.id] ?: return null
        return ByteArrayInputStream(bytes)
    }

    override fun resolveFolderLabel(treeUri: String): String = label
}

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp")
class LocalModelAutoUpdaterTest {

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
        context.getSharedPreferences("cactus_local_updater_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    @After
    fun tearDown() {
        File(context.filesDir, "models").deleteRecursively()
        context.getSharedPreferences("cactus_local_updater_prefs", Context.MODE_PRIVATE)
            .edit()
            .clear()
            .commit()
    }

    private fun sha256(bytes: ByteArray): String {
        return MessageDigest.getInstance("SHA-256")
            .digest(bytes)
            .joinToString("") { "%02x".format(Locale.US, it) }
    }

    @Test
    fun manifestUpdateInstallsNewWeightsUnloadsActiveHandleAndSkipsUnchangedOnRescan() =
        runTest(mainDispatcherRule.dispatcher) {
            val lifecycleOwner = TestLifecycleOwner(
                initialState = Lifecycle.State.STARTED,
                coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            val fakeEngine = FakeCactusEngineBridge(isNativeAvailable = true)
            val telemetry = FakeThermalTelemetrySource()
            val guard = ThermalBatteryGuard(telemetry).apply { start() }
            val repo = CactusInferenceRepository(
                context = context,
                engine = fakeEngine,
                processLifecycle = lifecycleOwner.lifecycle,
                scope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )

            // Pre-install old E4B and load it into active mmap handle
            createDummyModelFile(context, ModelVariant.GEMMA_4_E4B, "gemma-4-e4b.cact", "old-weights".toByteArray())
            assertTrue(repo.ensureLlmLoaded(ModelVariant.GEMMA_4_E4B, 2048, 4) is ModelLoadResult.Success)
            assertTrue(fakeEngine.destroyCalls.isEmpty())

            val source = FakeOfflineUpdateSource()
            val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ALocalUpdates"
            val newE4bBytes = "new-gemma-4-e4b-v2-weights".toByteArray()
            val newMirageBytes = "new-mirage-weights".toByteArray()
            val manifestJson = """
                {
                  "models": {
                    "gemma-4-e4b": {
                      "filename": "gemma-4-e4b-v2.cact",
                      "sha256": "${sha256(newE4bBytes)}"
                    },
                    "mirage": {
                      "filename": "mirage.cact",
                      "sha256": "${sha256(newMirageBytes)}"
                    }
                  }
                }
            """.trimIndent().toByteArray()

            source.putFile(treeUri, "doc_manifest", "manifest.json", manifestJson)
            source.putFile(treeUri, "doc_e4b", "gemma-4-e4b-v2.cact", newE4bBytes)
            source.putFile(treeUri, "doc_mirage", "mirage.cact", newMirageBytes)

            var nowMs = 1_000_000L
            val updater = LocalModelAutoUpdater(
                context = context,
                repository = repo,
                thermalGuard = guard,
                updateSource = source,
                scope = backgroundScope,
                processLifecycle = lifecycleOwner.lifecycle,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                clockMs = { nowMs }
            )
            updater.setWatchFolderUri(Uri.parse(treeUri))

            val firstResult = updater.checkForUpdatesIfDue(force = true)
            assertEquals(AutoUpdateStatus.UPDATED, firstResult.status)
            assertEquals(listOf(ModelVariant.GEMMA_4_E4B, ModelVariant.MIRAGE), firstResult.updatedVariants)
            assertEquals("Active E4B mmap handle must be destroyed before swapping file", 1, fakeEngine.destroyCalls.size)

            val e4bInfo = repo.getModelStorageInfo(ModelVariant.GEMMA_4_E4B)
            assertEquals("gemma-4-e4b-v2.cact", e4bInfo.fileName)
            assertEquals(sha256(newE4bBytes), e4bInfo.sha256)

            // Re-scan with same files -> UP_TO_DATE without re-installing
            nowMs += 60_000L
            val secondResult = updater.checkForUpdatesIfDue(force = true)
            assertEquals(AutoUpdateStatus.UP_TO_DATE, secondResult.status)
            assertTrue(secondResult.updatedVariants.isEmpty())
            guard.stop()
        }

    @Test
    fun sha256MismatchRejectsUpdateAndPreservesExistingModel() =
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
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )

            val originalBytes = "original-e2b".toByteArray()
            createDummyModelFile(context, ModelVariant.GEMMA_4_E2B, "gemma-4-e2b.cact", originalBytes)

            val source = FakeOfflineUpdateSource()
            val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ALocalUpdates"
            val corruptBytes = "corrupted-e2b-payload".toByteArray()
            source.putFile(treeUri, "doc_e2b", "gemma-4-e2b.cact", corruptBytes)
            source.putFile(
                treeUri,
                "doc_e2b_sha",
                "gemma-4-e2b.cact.sha256",
                ("${"0".repeat(64)}  gemma-4-e2b.cact").toByteArray()
            )

            val updater = LocalModelAutoUpdater(
                context = context,
                repository = repo,
                thermalGuard = guard,
                updateSource = source,
                scope = backgroundScope,
                processLifecycle = lifecycleOwner.lifecycle,
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )
            updater.setWatchFolderUri(Uri.parse(treeUri))

            val result = updater.checkForUpdatesIfDue(force = true)
            assertEquals(AutoUpdateStatus.ERROR, result.status)
            assertTrue(result.message?.contains("SHA-256 mismatch") == true)

            // Existing valid file must be untouched
            val info = repo.getModelStorageInfo(ModelVariant.GEMMA_4_E2B)
            assertEquals(sha256(originalBytes), info.sha256)
            guard.stop()
        }

    @Test
    fun severeThermalDefersAutoUpdateAndPeriodicCheckRunsAfterInterval() =
        runTest(mainDispatcherRule.dispatcher) {
            val lifecycleOwner = TestLifecycleOwner(
                initialState = Lifecycle.State.STARTED,
                coroutineDispatcher = UnconfinedTestDispatcher(testScheduler)
            )
            val telemetry = FakeThermalTelemetrySource(
                thermalStatus = PowerManager.THERMAL_STATUS_SEVERE
            )
            val guard = ThermalBatteryGuard(telemetry).apply { start() }
            val repo = CactusInferenceRepository(
                context = context,
                engine = FakeCactusEngineBridge(),
                processLifecycle = lifecycleOwner.lifecycle,
                scope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )

            val source = FakeOfflineUpdateSource()
            val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ALocalUpdates"
            val newE2bBytes = "fresh-e2b".toByteArray()
            source.putFile(treeUri, "doc_e2b", "gemma-4-e2b.cact", newE2bBytes)

            var nowMs = 1_000_000L
            val updater = LocalModelAutoUpdater(
                context = context,
                repository = repo,
                thermalGuard = guard,
                updateSource = source,
                scope = backgroundScope,
                processLifecycle = lifecycleOwner.lifecycle,
                ioDispatcher = StandardTestDispatcher(testScheduler),
                clockMs = { nowMs }
            )
            updater.setWatchFolderUri(Uri.parse(treeUri))

            val deferred = updater.checkOnLaunchOrSettings()
            assertEquals(AutoUpdateStatus.SKIPPED_THERMAL, deferred.status)
            assertFalse(repo.getModelStorageInfo(ModelVariant.GEMMA_4_E2B).isInstalled)

            // Cool down and advance 6 hours -> periodic scheduler applies the update
            telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_NONE)
            nowMs += 6 * 3_600_000L
            advanceTimeBy(6 * 3_600_000L)
            runCurrent()

            assertTrue(repo.getModelStorageInfo(ModelVariant.GEMMA_4_E2B).isInstalled)
            assertEquals(AutoUpdateStatus.UPDATED, updater.state.value.status)

            updater.setAutoUpdateEnabled(false)
            guard.stop()
        }

    @Test
    fun viewModelRunsLaunchAndModelManagerAutoUpdateChecks() =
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
            val source = FakeOfflineUpdateSource()
            val treeUri = "content://com.android.externalstorage.documents/tree/primary%3ALocalUpdates"
            val e4bBytes = "auto-downloaded-e4b".toByteArray()
            source.putFile(treeUri, "doc_e4b", "gemma-4-e4b.cact", e4bBytes)

            val updater = LocalModelAutoUpdater(
                context = context,
                repository = repo,
                thermalGuard = guard,
                updateSource = source,
                scope = backgroundScope,
                processLifecycle = lifecycleOwner.lifecycle,
                ioDispatcher = Dispatchers.IO
            )
            updater.setWatchFolderUri(Uri.parse(treeUri))
            updater.setPeriodicCheckEnabled(false)

            val vm = ChatViewModel(
                repository = repo,
                thermalGuard = guard,
                ioDispatcher = Dispatchers.IO,
                autoUpdater = updater
            )

            vm.onModelManagerOpened()
            val deadline = System.currentTimeMillis() + 3_000L
            while ((vm.uiState.value.autoUpdateState.status != AutoUpdateStatus.UPDATED ||
                    vm.uiState.value.modelStorageInfo.firstOrNull { it.variant == ModelVariant.GEMMA_4_E4B }?.isInstalled != true) &&
                System.currentTimeMillis() < deadline
            ) {
                runCurrent()
                Thread.sleep(10L)
            }
            advanceUntilIdle()

            assertEquals(AutoUpdateStatus.UPDATED, vm.uiState.value.autoUpdateState.status)
            assertTrue(vm.uiState.value.modelStorageInfo.first { it.variant == ModelVariant.GEMMA_4_E4B }.isInstalled)
            guard.stop()
        }

    @Test
    fun modelManagerDisplaysOfflineAutoUpdateControlsAndTriggersCallbacks() {
        var selectFolderClicks = 0
        var checkNowClicks = 0
        var autoUpdateToggle: Boolean? = null
        var periodicToggle: Boolean? = null

        val uiState = ChatUiState(
            autoUpdateConfig = AutoUpdateConfig(
                enabled = true,
                periodicCheckEnabled = true,
                watchFolderUri = "content://tree/LocalUpdates",
                watchFolderLabel = "Download/CactusModels"
            ),
            autoUpdateState = AutoUpdateState(
                status = AutoUpdateStatus.UPDATED,
                lastCheckedAtMs = 1_700_000_000_000L,
                updatedVariants = listOf(ModelVariant.GEMMA_4_E4B),
                message = "Updated Gemma 4 E4B offline"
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
                    onSetThermalAutoThrottling = {},
                    onSelectWatchFolder = { selectFolderClicks++ },
                    onSetAutoUpdateEnabled = { autoUpdateToggle = it },
                    onSetPeriodicAutoUpdateEnabled = { periodicToggle = it },
                    onCheckForUpdatesNow = { checkNowClicks++ }
                )
            }
        }

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("offline_auto_update_card"))
        composeRule.onNodeWithTag("watch_folder_label").assertIsDisplayed().assertTextContains("Download/CactusModels")
        composeRule.onNodeWithTag("auto_update_status").assertIsDisplayed().assertTextContains("Updated")
        composeRule.onNodeWithTag("auto_update_message").assertIsDisplayed().assertTextContains("Updated Gemma 4 E4B offline")

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("select_watch_folder_button"))
        composeRule.onNodeWithTag("select_watch_folder_button").performClick()
        assertEquals(1, selectFolderClicks)

        composeRule.onNodeWithTag("check_updates_now_button").performClick()
        assertEquals(1, checkNowClicks)

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("toggle_auto_update"))
        composeRule.onNodeWithTag("toggle_auto_update").performClick()
        assertEquals(false, autoUpdateToggle)

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("toggle_periodic_auto_update"))
        composeRule.onNodeWithTag("toggle_periodic_auto_update").performClick()
        assertEquals(false, periodicToggle)
    }
}
