package com.cactus.localchat.jni

fun interface CactusTokenCallback {
    fun onToken(token: String): Boolean
}

interface CactusEngineBridge {
    val isNativeAvailable: Boolean
    val unavailableReason: String?

    fun initModel(
        modelPath: String,
        nCtx: Int,
        threads: Int,
        mmap: Boolean = true,
        mmprojPath: String? = null
    ): Long

    fun generate(
        handle: Long,
        prompt: String,
        imagePath: String?,
        temperature: Float,
        maxTokens: Int,
        threads: Int,
        callback: CactusTokenCallback
    ): Int

    fun cancelGeneration(handle: Long)

    fun initMirage(
        modelPath: String,
        threads: Int,
        mmap: Boolean = true
    ): Long

    fun runMirageOcr(
        mirageHandle: Long,
        imagePath: String,
        threads: Int
    ): String

    fun runMirageTask(
        mirageHandle: Long,
        imagePath: String,
        optionsJson: String,
        language: String?,
        keywords: String?,
        threads: Int
    ): String = runMirageOcr(mirageHandle, imagePath, threads)

    fun runMirageRgb(
        mirageHandle: Long,
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        optionsJson: String,
        language: String?,
        keywords: String?,
        threads: Int
    ): String = ""

    fun destroy(handle: Long)

    fun getLastError(): String = ""
}

object CactusJNI : CactusEngineBridge {
    private val nativeLoaded: Boolean
    private val loadErrorMessage: String?

    init {
        var loaded = false
        var errorMsg: String? = null
        try {
            System.loadLibrary("cactus_engine")
            loaded = true
        } catch (err: UnsatisfiedLinkError) {
            errorMsg = err.message ?: "libcactus_engine.so not found"
        } catch (err: SecurityException) {
            errorMsg = err.message ?: "SecurityException loading libcactus_engine.so"
        }
        nativeLoaded = loaded
        loadErrorMessage = errorMsg
    }

    override val isNativeAvailable: Boolean
        get() = nativeLoaded

    override val unavailableReason: String?
        get() = loadErrorMessage

    override fun initModel(
        modelPath: String,
        nCtx: Int,
        threads: Int,
        mmap: Boolean,
        mmprojPath: String?
    ): Long {
        if (!isNativeAvailable) return -1L
        return nativeInit(modelPath, nCtx, threads, mmap, mmprojPath)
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
        if (!isNativeAvailable) return -1
        return nativeGenerate(handle, prompt, imagePath, temperature, maxTokens, threads, callback)
    }

    override fun cancelGeneration(handle: Long) {
        if (!isNativeAvailable) return
        nativeCancelGeneration(handle)
    }

    override fun initMirage(
        modelPath: String,
        threads: Int,
        mmap: Boolean
    ): Long {
        if (!isNativeAvailable) return -1L
        return nativeInitMirage(modelPath, threads, mmap)
    }

    override fun runMirageOcr(
        mirageHandle: Long,
        imagePath: String,
        threads: Int
    ): String {
        if (!isNativeAvailable) return ""
        return nativeRunMirageOcr(mirageHandle, imagePath, threads)
    }

    override fun runMirageTask(
        mirageHandle: Long,
        imagePath: String,
        optionsJson: String,
        language: String?,
        keywords: String?,
        threads: Int
    ): String {
        if (!isNativeAvailable) return ""
        return nativeRunMirageTask(
            mirageHandle,
            imagePath,
            optionsJson,
            language,
            keywords,
            threads
        )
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
        if (!isNativeAvailable) return ""
        return nativeRunMirageRgb(
            mirageHandle,
            rgbBytes,
            width,
            height,
            optionsJson,
            language,
            keywords,
            threads
        )
    }

    override fun destroy(handle: Long) {
        if (!isNativeAvailable) return
        nativeDestroy(handle)
    }

    override fun getLastError(): String {
        if (!isNativeAvailable) return unavailableReason ?: ""
        return nativeGetLastError()
    }

    @JvmStatic
    external fun nativeGetLastError(): String

    @JvmStatic
    external fun nativeInit(
        modelPath: String,
        nCtx: Int,
        threads: Int,
        mmap: Boolean,
        mmprojPath: String?
    ): Long

    @JvmStatic
    external fun nativeGenerate(
        handle: Long,
        prompt: String,
        imagePath: String?,
        temperature: Float,
        maxTokens: Int,
        threads: Int,
        callback: CactusTokenCallback
    ): Int

    @JvmStatic
    external fun nativeCancelGeneration(handle: Long)

    @JvmStatic
    external fun nativeInitMirage(
        modelPath: String,
        threads: Int,
        mmap: Boolean
    ): Long

    @JvmStatic
    external fun nativeRunMirageOcr(
        mirageHandle: Long,
        imagePath: String,
        threads: Int
    ): String

    @JvmStatic
    external fun nativeRunMirageTask(
        mirageHandle: Long,
        imagePath: String,
        optionsJson: String,
        language: String?,
        keywords: String?,
        threads: Int
    ): String

    @JvmStatic
    external fun nativeRunMirageRgb(
        mirageHandle: Long,
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        optionsJson: String,
        language: String?,
        keywords: String?,
        threads: Int
    ): String

    @JvmStatic
    external fun nativeDestroy(handle: Long)
}
