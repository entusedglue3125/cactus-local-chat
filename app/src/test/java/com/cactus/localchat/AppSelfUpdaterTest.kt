package com.cactus.localchat

import android.content.Context
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollToNode
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.data.ApkInstallLaunchResult
import com.cactus.localchat.data.ApkInstaller
import com.cactus.localchat.data.AppSelfUpdater
import com.cactus.localchat.data.ModelHttpTransport
import com.cactus.localchat.data.OpenedHttpDownload
import com.cactus.localchat.model.AppUpdateState
import com.cactus.localchat.model.AppUpdateStatus
import com.cactus.localchat.ui.ChatScreen
import com.cactus.localchat.ui.ModelManagerScreen
import com.cactus.localchat.ui.state.ChatUiState
import com.cactus.localchat.ui.theme.CactusTheme
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.advanceUntilIdle
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.ByteArrayInputStream
import java.io.File

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], qualifiers = "w411dp-h915dp")
class AppSelfUpdaterTest {

    @get:Rule
    val mainDispatcherRule = MainDispatcherRule()

    @get:Rule
    val composeRule = createComposeRule()

    private val lazyListMatcher = SemanticsMatcher.keyIsDefined(SemanticsActions.ScrollToIndex)
    private lateinit var context: Context

    @Before
    fun setUp() {
        context = ApplicationProvider.getApplicationContext()
        File(context.cacheDir, "updates").deleteRecursively()
    }

    @After
    fun tearDown() {
        File(context.cacheDir, "updates").deleteRecursively()
    }

    @Test
    fun semVerComparisonAndCheckReleaseDetectUpdateOrUpToDate() =
        runTest(mainDispatcherRule.dispatcher) {
            assertTrue(AppSelfUpdater.compareSemVer("1.0.10", "1.0.2") > 0)
            assertEquals(0, AppSelfUpdater.compareSemVer("v1.0.2", "1.0.2"))
            assertTrue(AppSelfUpdater.compareSemVer("1.0.1", "1.0.2") < 0)

            val releaseJson = """
                {
                  "tag_name": "v9.9.9",
                  "body": "Faster OCR and bug fixes",
                  "assets": [
                    {
                      "name": "app-debug.apk",
                      "size": 123456,
                      "browser_download_url": "https://github.com/entusedglue3125/cactus-local-chat/releases/download/v9.9.9/app-debug.apk"
                    }
                  ]
                }
            """.trimIndent().toByteArray()

            val transport = object : ModelHttpTransport {
                override fun openDownload(url: String, acceptHeader: String): OpenedHttpDownload {
                    return OpenedHttpDownload(
                        contentLength = releaseJson.size.toLong(),
                        suggestedFileName = null,
                        stream = ByteArrayInputStream(releaseJson),
                        closeAction = {}
                    )
                }
            }

            val updater = AppSelfUpdater(
                context = context,
                transport = transport,
                apkInstaller = object : ApkInstaller {
                    override fun installApk(apkFile: File) = ApkInstallLaunchResult.Launched
                },
                scope = backgroundScope,
                ioDispatcher = StandardTestDispatcher(testScheduler)
            )

            val state = updater.checkForUpdate(force = true)
            assertEquals(AppUpdateStatus.UPDATE_AVAILABLE, state.status)
            assertEquals("9.9.9", state.latestVersion)
            assertEquals("app-debug.apk", state.apkName)
        }

    @Test
    fun downloadAndInstallHandlesUnknownSourcesPermissionThenInstallsCachedApk() =
        runTest(mainDispatcherRule.dispatcher) {
            val releaseJson = """
                {
                  "tag_name": "v9.9.9",
                  "assets": [
                    {
                      "name": "app-debug.apk",
                      "size": 16,
                      "browser_download_url": "https://github.com/entusedglue3125/cactus-local-chat/releases/download/v9.9.9/app-debug.apk"
                    }
                  ]
                }
            """.trimIndent().toByteArray()
            val fakeApkBytes = "FAKE_APK_PAYLOAD".toByteArray()

            var apkDownloadCount = 0
            val transport = object : ModelHttpTransport {
                override fun openDownload(url: String, acceptHeader: String): OpenedHttpDownload {
                    return if (url.contains("/releases/latest")) {
                        OpenedHttpDownload(
                            contentLength = releaseJson.size.toLong(),
                            suggestedFileName = null,
                            stream = ByteArrayInputStream(releaseJson),
                            closeAction = {}
                        )
                    } else {
                        apkDownloadCount++
                        OpenedHttpDownload(
                            contentLength = fakeApkBytes.size.toLong(),
                            suggestedFileName = "app-debug.apk",
                            stream = ByteArrayInputStream(fakeApkBytes),
                            closeAction = {}
                        )
                    }
                }
            }

            var permissionGranted = false
            val installedFiles = mutableListOf<File>()
            val installer = object : ApkInstaller {
                override fun installApk(apkFile: File): ApkInstallLaunchResult {
                    return if (!permissionGranted) {
                        ApkInstallLaunchResult.UnknownSourcesPermissionRequired
                    } else {
                        installedFiles.add(apkFile)
                        ApkInstallLaunchResult.Launched
                    }
                }
            }

            val updater = AppSelfUpdater(
                context = context,
                transport = transport,
                apkInstaller = installer,
                scope = backgroundScope,
                ioDispatcher = Dispatchers.IO
            )

            updater.checkForUpdate(force = true)
            assertEquals(AppUpdateStatus.UPDATE_AVAILABLE, updater.state.value.status)

            updater.startDownloadAndInstall()
            val deadline = System.currentTimeMillis() + 3_000L
            while (updater.state.value.status != AppUpdateStatus.PERMISSION_REQUIRED &&
                System.currentTimeMillis() < deadline
            ) {
                runCurrent()
                Thread.sleep(10L)
            }
            advanceUntilIdle()

            assertEquals(AppUpdateStatus.PERMISSION_REQUIRED, updater.state.value.status)
            assertNotNull(updater.state.value.downloadedApkPath)
            assertTrue(File(updater.state.value.downloadedApkPath!!).isFile)
            assertEquals(1, apkDownloadCount)

            // User grants permission and taps Install Update again -> reuses cached APK without re-downloading
            permissionGranted = true
            updater.startDownloadAndInstall()
            assertEquals(AppUpdateStatus.READY_TO_INSTALL, updater.state.value.status)
            assertEquals(1, installedFiles.size)
            assertEquals(1, apkDownloadCount)
        }

    @Test
    fun chatBannerRendersAndTriggersInstall() {
        var bannerInstallClicks = 0

        val state = ChatUiState(
            appUpdateState = AppUpdateState(
                currentVersion = "1.0.2",
                status = AppUpdateStatus.UPDATE_AVAILABLE,
                latestVersion = "1.0.3",
                apkName = "app-debug.apk",
                apkDownloadUrl = "https://github.com/entusedglue3125/cactus-local-chat/releases/download/v1.0.3/app-debug.apk",
                apkSizeBytes = 68_000_000L,
                message = "Version 1.0.3 is available."
            )
        )

        composeRule.setContent {
            CactusTheme {
                ChatScreen(
                    uiState = state,
                    onToggleModelMode = {},
                    onOpenModelManager = {},
                    onDismissMissingModelError = {},
                    onAttachImageFromCamera = {},
                    onAttachImageFromGallery = {},
                    onToggleDeepDocumentOcr = {},
                    onClearAttachment = {},
                    onSendMessage = {},
                    onStopGeneration = {},
                    onInstallAppUpdate = { bannerInstallClicks++ }
                )
            }
        }

        composeRule.onNodeWithTag("app_update_banner").assertIsDisplayed()
        composeRule.onNodeWithTag("banner_install_update_button").performClick()
        assertEquals(1, bannerInstallClicks)
    }

    @Test
    fun modelManagerAppUpdateCardRendersAndTriggersActions() {
        var checkClicks = 0
        var managerInstallClicks = 0

        val state = ChatUiState(
            appUpdateState = AppUpdateState(
                currentVersion = "1.0.2",
                status = AppUpdateStatus.UPDATE_AVAILABLE,
                latestVersion = "1.0.3",
                apkName = "app-debug.apk",
                apkDownloadUrl = "https://github.com/entusedglue3125/cactus-local-chat/releases/download/v1.0.3/app-debug.apk",
                apkSizeBytes = 68_000_000L,
                message = "Version 1.0.3 is available."
            )
        )

        composeRule.setContent {
            CactusTheme {
                ModelManagerScreen(
                    uiState = state,
                    onNavigateBack = {},
                    onImportModel = {},
                    onSelectModel = {},
                    onUpdateTemperature = {},
                    onUpdateContextWindow = {},
                    onUpdateCpuThreads = {},
                    onSetAutoUnloadOnBackground = {},
                    onSetThermalAutoThrottling = {},
                    onCheckForAppUpdate = { checkClicks++ },
                    onInstallAppUpdate = { managerInstallClicks++ }
                )
            }
        }

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("app_self_update_card"))
        composeRule.onNodeWithTag("app_update_status").assertIsDisplayed().assertTextContains("Update Available")
        composeRule.onNodeWithTag("app_latest_version").assertIsDisplayed().assertTextContains("1.0.3", substring = true)

        composeRule.onNode(lazyListMatcher).performScrollToNode(hasTestTag("check_app_update_button"))
        composeRule.onNodeWithTag("check_app_update_button").performClick()
        assertEquals(1, checkClicks)

        composeRule.onNodeWithTag("install_app_update_button").performClick()
        assertEquals(1, managerInstallClicks)
    }
}
