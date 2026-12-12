package com.cactus.localchat

import android.app.Application
import com.cactus.localchat.di.AppContainer

class CactusApplication : Application() {
    val container: AppContainer by lazy {
        AppContainer(this)
    }

    override fun onCreate() {
        super.onCreate()
        container.thermalBatteryGuard.start()
    }
}
