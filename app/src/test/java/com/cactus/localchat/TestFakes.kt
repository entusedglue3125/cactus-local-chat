package com.cactus.localchat

import android.content.Context
import com.cactus.localchat.jni.CactusEngineBridge
import com.cactus.localchat.jni.CactusTokenCallback
import com.cactus.localchat.model.ModelVariant
import com.cactus.localchat.thermal.ThermalTelemetrySource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.setMain
import org.junit.rules.TestWatcher
import org.junit.runner.Description
import java.io.File
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

data class InitModelCall(
    val modelPath: String,
    val nCtx: Int,
    val threads: Int,
    val mmap: Boolean,
    val mmprojPath: String?
)

data class InitMirageCall(
    val modelPath: String,
    val threads: Int,
    val mmap: Boolean
)

data class GenerateCall(
    val handle: Long,
    val prompt: String,
    val imagePath: String?,
    val temperature: Float,
    val maxTokens: Int,
    val threads: Int
)

data class RunMirageOcrCall(
    val mirageHandle: Long,
    val imagePath: String,
    val threads: Int
)

data class RunMirageTaskCall(
    val mirageHandle: Long,
    val imagePath: String,
    val optionsJson: String,
    val language: String?,
    val keywords: String?,
    val threads: Int
)

data class RunMirageRgbCall(
    val width: Int,
    val height: Int,
    val optionsJson: String,
    val language: String?,
    val keywords: String?,
    val threads: Int
)

class FakeCactusEngineBridge(
    override var isNativeAvailable: Boolean = true,
    override var unavailableReason: String? = "libcactus_engine.so not loaded"
) : CactusEngineBridge {

    private val handleCounter = AtomicLong(100L)

    val initModelCalls = CopyOnWriteArrayList<InitModelCall>()
    val initMirageCalls = CopyOnWriteArrayList<InitMirageCall>()
    val generateCalls = CopyOnWriteArrayList<GenerateCall>()
    val runMirageOcrCalls = CopyOnWriteArrayList<RunMirageOcrCall>()
    val runMirageTaskCalls = CopyOnWriteArrayList<RunMirageTaskCall>()
    val runMirageRgbCalls = CopyOnWriteArrayList<RunMirageRgbCall>()
    val cancelCalls = CopyOnWriteArrayList<Long>()
    val destroyCalls = CopyOnWriteArrayList<Long>()

    var tokensToEmit: List<String> = listOf("Hello", " ", "world")
    var mirageJsonResponse: String = """
        {
          "scene_description": "A printed receipt on a dark desk",
          "objects": ["receipt", "desk"],
          "text_blocks": [
            {"text": "TOTAL $42.50", "confidence": 0.96, "bbox": [10, 20, 200, 50]},
            {"text": "TAX $3.50", "confidence": 0.91, "bbox": {"left": 12, "top": 55, "right": 180, "bottom": 80}}
          ]
        }
    """.trimIndent()

    var blockGenerateUntilCancelled: Boolean = false
    var simulatedInitError: String? = null
    @Volatile
    var activeGenerationStartedLatch: CountDownLatch? = null
    private val activeGenerateCancelled = AtomicBoolean(false)

    override fun initModel(
        modelPath: String,
        nCtx: Int,
        threads: Int,
        mmap: Boolean,
        mmprojPath: String?
    ): Long {
        initModelCalls.add(InitModelCall(modelPath, nCtx, threads, mmap, mmprojPath))
        if (!isNativeAvailable || simulatedInitError != null) return -1L
        return handleCounter.incrementAndGet()
    }

    override fun getLastError(): String = simulatedInitError ?: ""

    override fun generate(
        handle: Long,
        prompt: String,
        imagePath: String?,
        temperature: Float,
        maxTokens: Int,
        threads: Int,
        callback: CactusTokenCallback
    ): Int {
        generateCalls.add(GenerateCall(handle, prompt, imagePath, temperature, maxTokens, threads))
        if (!isNativeAvailable) return -1
        activeGenerateCancelled.set(false)
        activeGenerationStartedLatch?.countDown()

        for (token in tokensToEmit) {
            if (activeGenerateCancelled.get()) {
                return 0
            }
            val shouldContinue = callback.onToken(token)
            if (!shouldContinue) {
                return 0
            }
        }

        if (blockGenerateUntilCancelled) {
            val deadline = System.currentTimeMillis() + 5_000L
            while (!activeGenerateCancelled.get() && System.currentTimeMillis() < deadline) {
                try {
                    Thread.sleep(5L)
                } catch (_: InterruptedException) {
                    break
                }
            }
        }
        return 0
    }

    override fun cancelGeneration(handle: Long) {
        cancelCalls.add(handle)
        activeGenerateCancelled.set(true)
    }

    override fun initMirage(modelPath: String, threads: Int, mmap: Boolean): Long {
        initMirageCalls.add(InitMirageCall(modelPath, threads, mmap))
        if (!isNativeAvailable) return -1L
        return handleCounter.incrementAndGet()
    }

    override fun runMirageOcr(mirageHandle: Long, imagePath: String, threads: Int): String {
        runMirageOcrCalls.add(RunMirageOcrCall(mirageHandle, imagePath, threads))
        if (!isNativeAvailable) return ""
        return mirageJsonResponse
    }

    override fun runMirageTask(
        mirageHandle: Long,
        imagePath: String,
        optionsJson: String,
        language: String?,
        keywords: String?,
        threads: Int
    ): String {
        runMirageTaskCalls.add(
            RunMirageTaskCall(mirageHandle, imagePath, optionsJson, language, keywords, threads)
        )
        return runMirageOcr(mirageHandle, imagePath, threads)
    }

    override fun runMirageRgb(
        mirageHandle: Long,
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        optionsJson: String,
        language: String?,
        keywords: String?,
        threads: Int
    ): String {
        runMirageRgbCalls.add(RunMirageRgbCall(width, height, optionsJson, language, keywords, threads))
        if (!isNativeAvailable) return ""
        return mirageJsonResponse
    }

    override fun destroy(handle: Long) {
        destroyCalls.add(handle)
    }
}

class FakeThermalTelemetrySource(
    var thermalStatus: Int = android.os.PowerManager.THERMAL_STATUS_NONE,
    var batteryTempC: Float = 32.0f,
    var isCharging: Boolean = false,
    var memoryUsageGb: Float = 3.5f
) : ThermalTelemetrySource {

    private var thermalCallback: ((Int) -> Unit)? = null
    private var batteryCallback: ((Float, Boolean) -> Unit)? = null
    var startCount: Int = 0
        private set
    var stopCount: Int = 0
        private set

    override fun start(
        onThermalStatusChanged: (Int) -> Unit,
        onBatteryChanged: (tempC: Float, isCharging: Boolean) -> Unit
    ) {
        startCount++
        thermalCallback = onThermalStatusChanged
        batteryCallback = onBatteryChanged
    }

    override fun stop() {
        stopCount++
        thermalCallback = null
        batteryCallback = null
    }

    override fun readThermalStatus(): Int = thermalStatus

    override fun readBatteryTempC(): Float = batteryTempC

    override fun readIsCharging(): Boolean = isCharging

    override fun readMemoryUsageGb(): Float = memoryUsageGb

    fun emitThermalStatus(status: Int) {
        thermalStatus = status
        thermalCallback?.invoke(status)
    }

    fun emitBattery(tempC: Float, charging: Boolean) {
        batteryTempC = tempC
        isCharging = charging
        batteryCallback?.invoke(tempC, charging)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
class MainDispatcherRule(
    val dispatcher: TestDispatcher = StandardTestDispatcher()
) : TestWatcher() {
    override fun starting(description: Description) {
        Dispatchers.setMain(dispatcher)
    }

    override fun finished(description: Description) {
        Dispatchers.resetMain()
    }
}

fun createDummyModelFile(
    context: Context,
    variant: ModelVariant,
    filename: String = variant.expectedFilenames.first(),
    content: ByteArray = byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8)
): File {
    val dir = File(File(context.filesDir, "models"), variant.dirName).apply { mkdirs() }
    val file = File(dir, filename)
    file.writeBytes(content)
    return file
}
