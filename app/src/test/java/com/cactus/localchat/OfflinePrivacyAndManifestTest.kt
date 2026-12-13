package com.cactus.localchat

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.jni.CactusJNI
import com.cactus.localchat.jni.CactusTokenCallback
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class OfflinePrivacyAndManifestTest {

    private fun resolveProjectDir(): File {
        val cwd = File(System.getProperty("user.dir") ?: ".")
        return when {
            File(cwd, "src/main/AndroidManifest.xml").exists() -> cwd.parentFile ?: cwd
            File(cwd, "app/src/main/AndroidManifest.xml").exists() -> cwd
            else -> cwd
        }
    }

    @Test
    fun mergedAndSourceManifestDeclareNoNetworkOrExternalStoragePermissions() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val packageInfo = context.packageManager.getPackageInfo(
            context.packageName,
            PackageManager.GET_PERMISSIONS
        )
        val requestedPermissions = packageInfo.requestedPermissions?.toSet().orEmpty()

        val prohibitedPermissions = listOf(
            "android.permission.ACCESS_NETWORK_STATE",
            "android.permission.ACCESS_WIFI_STATE",
            "android.permission.CHANGE_NETWORK_STATE",
            "android.permission.READ_EXTERNAL_STORAGE",
            "android.permission.WRITE_EXTERNAL_STORAGE",
            "android.permission.READ_MEDIA_IMAGES"
        )
        assertTrue(
            "INTERNET permission must be declared solely for user-initiated model downloads",
            "android.permission.INTERNET" in requestedPermissions
        )

        prohibitedPermissions.forEach { permission ->
            assertFalse(
                "Merged PackageInfo must NOT declare $permission",
                permission in requestedPermissions
            )
        }

        val appInfo = context.applicationInfo
        assertEquals(
            "allowBackup must be false",
            0,
            appInfo.flags and ApplicationInfo.FLAG_ALLOW_BACKUP
        )
        assertEquals(
            "usesCleartextTraffic must be false",
            0,
            appInfo.flags and ApplicationInfo.FLAG_USES_CLEARTEXT_TRAFFIC
        )

        val projectDir = resolveProjectDir()
        val sourceManifest = File(projectDir, "app/src/main/AndroidManifest.xml")
        assertTrue("Expected source manifest at ${sourceManifest.absolutePath}", sourceManifest.isFile)
        val manifestXml = sourceManifest.readText()
        prohibitedPermissions.forEach { permission ->
            assertFalse(
                "Source AndroidManifest.xml must NOT contain $permission",
                manifestXml.contains(permission)
            )
        }
        assertTrue(manifestXml.contains("android:allowBackup=\"false\""))
        assertTrue(manifestXml.contains("android:usesCleartextTraffic=\"false\""))

        val mergedManifest = File(
            projectDir,
            "app/build/intermediates/merged_manifests/debug/processDebugMainManifest/AndroidManifest.xml"
        )
        if (mergedManifest.isFile) {
            val mergedXml = mergedManifest.readText()
            prohibitedPermissions.forEach { permission ->
                assertFalse(
                    "Merged AndroidManifest.xml must NOT contain $permission",
                    mergedXml.contains(permission)
                )
            }
        }
    }

    @Test
    fun mainSourceCodeAndGradleContainZeroCloudEndpointsOrNetworkClients() {
        val projectDir = resolveProjectDir()
        val javaRoot = File(projectDir, "app/src/main/java")
        assertTrue("Expected main source dir at ${javaRoot.absolutePath}", javaRoot.isDirectory)

        val sourceFiles = javaRoot.walkTopDown()
            .filter {
                it.isFile &&
                    (it.extension == "kt" || it.extension == "java") &&
                    it.name != "ModelDownloader.kt" &&
                    it.name != "AppSelfUpdater.kt"
            }
            .toList()
        assertTrue("Expected Kotlin source files under app/src/main/java", sourceFiles.isNotEmpty())

        val forbiddenSourcePatterns = listOf(
            Regex("https?://", RegexOption.IGNORE_CASE),
            Regex("\\bokhttp3\\b"),
            Regex("\\bretrofit2\\b"),
            Regex("\\bHttpURLConnection\\b"),
            Regex("\\bHttpsURLConnection\\b"),
            Regex("\\bjava\\.net\\.Socket\\b"),
            Regex("\\bjava\\.net\\.URL\\b"),
            Regex("\\bio\\.ktor\\b"),
            Regex("\\bcoil3\\.network\\b")
        )

        sourceFiles.forEach { file ->
            val content = file.readText()
            forbiddenSourcePatterns.forEach { pattern ->
                assertFalse(
                    "Forbidden network pattern ${pattern.pattern} found in offline file ${file.name}",
                    pattern.containsMatchIn(content)
                )
            }
        }

        val downloaderFile = File(javaRoot, "com/cactus/localchat/data/ModelDownloader.kt")
        assertTrue(downloaderFile.isFile)
        val selfUpdaterFile = File(javaRoot, "com/cactus/localchat/data/AppSelfUpdater.kt")
        assertTrue(selfUpdaterFile.isFile)
        listOf(downloaderFile, selfUpdaterFile).forEach { file ->
            assertFalse(
                "${file.name} must never allow cleartext http:// URLs",
                Regex("http://", RegexOption.IGNORE_CASE).containsMatchIn(file.readText())
            )
        }

        val appGradle = File(projectDir, "app/build.gradle.kts")
        assertTrue(appGradle.isFile)
        val gradleNonCommentLines = appGradle.readLines()
            .filterNot { it.trimStart().startsWith("//") }
            .joinToString("\n")
        assertFalse("Must not depend on coil-network", gradleNonCommentLines.contains("coil-network"))
        assertFalse("Must not depend on okhttp", gradleNonCommentLines.contains("com.squareup.okhttp"))
        assertFalse("Must not depend on retrofit", gradleNonCommentLines.contains("com.squareup.retrofit"))
        assertTrue(
            "jniLibs packaging for libcactus_engine.so must be configured",
            gradleNonCommentLines.contains("libcactus_engine.so") && gradleNonCommentLines.contains("arm64-v8a")
        )
    }

    @Test
    fun cactusJniWrapperNeverThrowsUnsatisfiedLinkErrorWhenNativeLibraryAbsent() {
        assertFalse(
            "libcactus_engine.so should not be loaded in JVM unit test environment",
            CactusJNI.isNativeAvailable
        )

        val modelHandle = CactusJNI.initModel(
            modelPath = "/tmp/nonexistent/gemma-4-e4b.cact",
            nCtx = 2048,
            threads = 4,
            mmap = true,
            mmprojPath = null
        )
        assertTrue("initModel must return non-positive handle when native absent", modelHandle <= 0L)

        val mirageHandle = CactusJNI.initMirage(
            modelPath = "/tmp/nonexistent/mirage.cact",
            threads = 4,
            mmap = true
        )
        assertTrue("initMirage must return non-positive handle when native absent", mirageHandle <= 0L)

        val genStatus = CactusJNI.generate(
            handle = 1L,
            prompt = "Hello",
            imagePath = null,
            temperature = 0.7f,
            maxTokens = 64,
            threads = 4,
            callback = CactusTokenCallback { true }
        )
        assertEquals(-1, genStatus)

        val ocrOutput = CactusJNI.runMirageOcr(
            mirageHandle = 1L,
            imagePath = "/tmp/nonexistent/img.jpg",
            threads = 4
        )
        assertEquals("", ocrOutput)

        // Safe no-ops
        CactusJNI.cancelGeneration(1L)
        CactusJNI.destroy(1L)
    }

    @Test
    fun bundledCactusEngineDoesNotDependOnMissingLibcppShared() {
        val projectDir = resolveProjectDir()
        val jniDir = File(projectDir, "app/src/main/jniLibs/arm64-v8a")
        val soFile = File(jniDir, "libcactus_engine.so")
        assertTrue("Expected ${soFile.absolutePath}", soFile.isFile)
        val hasBundledLibcpp = File(jniDir, "libc++_shared.so").isFile
        if (!hasBundledLibcpp) {
            val bytes = soFile.readBytes()
            val needle = "libc++_shared.so".encodeToByteArray()
            val containsRef = bytes.indices.any { start ->
                start + needle.size <= bytes.size &&
                    needle.indices.all { i -> bytes[start + i] == needle[i] }
            }
            assertFalse(
                "libcactus_engine.so must be statically linked against libstdc++ when libc++_shared.so is not bundled",
                containsRef
            )
        }
    }
}
