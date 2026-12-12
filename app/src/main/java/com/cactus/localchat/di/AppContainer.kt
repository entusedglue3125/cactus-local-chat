package com.cactus.localchat.di

import android.content.Context
import androidx.lifecycle.ProcessLifecycleOwner
import com.cactus.localchat.data.AppSelfUpdater
import com.cactus.localchat.data.CactusInferenceRepository
import com.cactus.localchat.data.LocalModelAutoUpdater
import com.cactus.localchat.data.ModelDownloader
import com.cactus.localchat.jni.CactusJNI
import com.cactus.localchat.service.ModelDownloadService
import com.cactus.localchat.thermal.ThermalBatteryGuard
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob

class AppContainer(context: Context) {
    private val appContext: Context = context.applicationContext

    val applicationScope: CoroutineScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)

    val thermalBatteryGuard: ThermalBatteryGuard = ThermalBatteryGuard(appContext)

    val inferenceRepository: CactusInferenceRepository = CactusInferenceRepository(
        context = appContext,
        engine = CactusJNI,
        processLifecycle = ProcessLifecycleOwner.get().lifecycle,
        scope = applicationScope,
        ioDispatcher = Dispatchers.IO
    )

    val localModelAutoUpdater: LocalModelAutoUpdater = LocalModelAutoUpdater(
        context = appContext,
        repository = inferenceRepository,
        thermalGuard = thermalBatteryGuard,
        scope = applicationScope,
        processLifecycle = ProcessLifecycleOwner.get().lifecycle,
        ioDispatcher = Dispatchers.IO
    )

    val modelDownloader: ModelDownloader = ModelDownloader(
        repository = inferenceRepository,
        thermalGuard = thermalBatteryGuard,
        scope = applicationScope,
        ioDispatcher = Dispatchers.IO,
        onBackgroundDownloadActive = { active ->
            if (active) {
                ModelDownloadService.start(appContext)
            }
        }
    )

    val appSelfUpdater: AppSelfUpdater = AppSelfUpdater(
        context = appContext,
        scope = applicationScope,
        ioDispatcher = Dispatchers.IO,
        onDownloadStarted = {
            ModelDownloadService.start(appContext)
        }
    )
}
