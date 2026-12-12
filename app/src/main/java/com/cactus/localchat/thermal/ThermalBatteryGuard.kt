package com.cactus.localchat.thermal

import android.app.ActivityManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.PowerManager
import androidx.core.content.ContextCompat
import com.cactus.localchat.model.ThermalBatteryState
import com.cactus.localchat.model.ThermalThrottleLevel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

interface ThermalTelemetrySource {
    fun start(
        onThermalStatusChanged: (Int) -> Unit,
        onBatteryChanged: (tempC: Float, isCharging: Boolean) -> Unit
    )

    fun stop()

    fun readThermalStatus(): Int

    fun readBatteryTempC(): Float

    fun readIsCharging(): Boolean

    fun readMemoryUsageGb(): Float
}

class AndroidThermalTelemetrySource(
    context: Context
) : ThermalTelemetrySource {
    private val appContext: Context = context.applicationContext
    private val powerManager: PowerManager? =
        appContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
    private val activityManager: ActivityManager? =
        appContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager

    private var thermalListener: PowerManager.OnThermalStatusChangedListener? = null
    private var batteryReceiver: BroadcastReceiver? = null

    @Volatile
    private var lastBatteryTempC: Float = 30.0f

    @Volatile
    private var lastIsCharging: Boolean = false

    override fun start(
        onThermalStatusChanged: (Int) -> Unit,
        onBatteryChanged: (tempC: Float, isCharging: Boolean) -> Unit
    ) {
        stop()

        val pm = powerManager
        if (pm != null) {
            val listener = PowerManager.OnThermalStatusChangedListener { status ->
                onThermalStatusChanged(status)
            }
            thermalListener = listener
            try {
                pm.addThermalStatusListener(listener)
            } catch (_: RuntimeException) {
                thermalListener = null
            }
        }

        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent == null) return
                val rawTemp = intent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
                val tempC = if (rawTemp >= 0) rawTemp / 10f else lastBatteryTempC
                val plugged = intent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0)
                val charging = plugged != 0
                lastBatteryTempC = tempC
                lastIsCharging = charging
                onBatteryChanged(tempC, charging)
            }
        }
        batteryReceiver = receiver
        val stickyIntent = try {
            ContextCompat.registerReceiver(
                appContext,
                receiver,
                IntentFilter(Intent.ACTION_BATTERY_CHANGED),
                ContextCompat.RECEIVER_NOT_EXPORTED
            )
        } catch (_: RuntimeException) {
            batteryReceiver = null
            null
        }
        if (stickyIntent != null) {
            val rawTemp = stickyIntent.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, -1)
            if (rawTemp >= 0) {
                lastBatteryTempC = rawTemp / 10f
            }
            lastIsCharging = stickyIntent.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0
        }
    }

    override fun stop() {
        val listener = thermalListener
        thermalListener = null
        if (listener != null) {
            try {
                powerManager?.removeThermalStatusListener(listener)
            } catch (_: RuntimeException) {
            }
        }

        val receiver = batteryReceiver
        batteryReceiver = null
        if (receiver != null) {
            try {
                appContext.unregisterReceiver(receiver)
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    override fun readThermalStatus(): Int {
        return try {
            powerManager?.currentThermalStatus ?: PowerManager.THERMAL_STATUS_NONE
        } catch (_: RuntimeException) {
            PowerManager.THERMAL_STATUS_NONE
        }
    }

    override fun readBatteryTempC(): Float = lastBatteryTempC

    override fun readIsCharging(): Boolean = lastIsCharging

    override fun readMemoryUsageGb(): Float {
        val am = activityManager ?: return 0f
        return try {
            val memInfo = ActivityManager.MemoryInfo()
            am.getMemoryInfo(memInfo)
            if (memInfo.totalMem <= 0L) {
                0f
            } else {
                val usedBytes = (memInfo.totalMem - memInfo.availMem).coerceAtLeast(0L)
                usedBytes / (1024f * 1024f * 1024f)
            }
        } catch (_: RuntimeException) {
            0f
        }
    }
}

class ThermalBatteryGuard(
    private val telemetrySource: ThermalTelemetrySource
) {
    constructor(context: Context) : this(AndroidThermalTelemetrySource(context))

    private val stateLock = Any()
    private var started: Boolean = false

    private var currentThermalStatus: Int = PowerManager.THERMAL_STATUS_NONE
    private var currentBatteryTempC: Float = 30.0f
    private var currentIsCharging: Boolean = false
    private var currentRamUsedGb: Float = 0.0f
    private var autoThrottlingEnabled: Boolean = true
    private var inSevereCooldown: Boolean = false

    private val _state = MutableStateFlow(ThermalBatteryState())
    val state: StateFlow<ThermalBatteryState> = _state.asStateFlow()

    fun start() {
        synchronized(stateLock) {
            if (started) return
            started = true
        }
        telemetrySource.start(
            onThermalStatusChanged = { status ->
                onThermalStatusUpdated(status)
            },
            onBatteryChanged = { tempC, isCharging ->
                onBatteryUpdated(tempC, isCharging)
            }
        )
        synchronized(stateLock) {
            currentThermalStatus = telemetrySource.readThermalStatus()
            currentBatteryTempC = telemetrySource.readBatteryTempC()
            currentIsCharging = telemetrySource.readIsCharging()
            currentRamUsedGb = telemetrySource.readMemoryUsageGb()
            recomputeStateLocked()
        }
    }

    fun stop() {
        synchronized(stateLock) {
            if (!started) return
            started = false
        }
        telemetrySource.stop()
    }

    fun setAutoThrottlingEnabled(enabled: Boolean) {
        synchronized(stateLock) {
            autoThrottlingEnabled = enabled
            recomputeStateLocked()
        }
    }

    fun refreshMemorySnapshot() {
        val ramGb = telemetrySource.readMemoryUsageGb()
        synchronized(stateLock) {
            currentRamUsedGb = ramGb
            recomputeStateLocked()
        }
    }

    fun onThermalStatusUpdated(status: Int) {
        synchronized(stateLock) {
            currentThermalStatus = status
            recomputeStateLocked()
        }
    }

    fun onBatteryUpdated(tempC: Float, isCharging: Boolean) {
        synchronized(stateLock) {
            currentBatteryTempC = tempC
            currentIsCharging = isCharging
            recomputeStateLocked()
        }
    }

    private fun recomputeStateLocked() {
        val fastChargingHot = currentIsCharging && currentBatteryTempC > FAST_CHARGING_HOT_TEMP_C

        if (!autoThrottlingEnabled) {
            inSevereCooldown = false
            _state.value = ThermalBatteryState(
                thermalStatus = currentThermalStatus,
                batteryTempC = currentBatteryTempC,
                isCharging = currentIsCharging,
                ramUsedGb = currentRamUsedGb,
                autoThrottlingEnabled = false,
                throttleLevel = ThermalThrottleLevel.NONE,
                isFastChargingHot = fastChargingHot,
                interTokenDelayMs = 0L,
                shouldPauseGeneration = false,
                shouldUnloadModels = false,
                statusBannerMessage = null,
                warningBadgeText = null
            )
            return
        }

        if (currentThermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            inSevereCooldown = true
        } else if (currentThermalStatus <= PowerManager.THERMAL_STATUS_LIGHT) {
            inSevereCooldown = false
        }

        if (inSevereCooldown) {
            _state.value = ThermalBatteryState(
                thermalStatus = currentThermalStatus,
                batteryTempC = currentBatteryTempC,
                isCharging = currentIsCharging,
                ramUsedGb = currentRamUsedGb,
                autoThrottlingEnabled = true,
                throttleLevel = ThermalThrottleLevel.SEVERE,
                isFastChargingHot = fastChargingHot,
                interTokenDelayMs = 0L,
                shouldPauseGeneration = true,
                shouldUnloadModels = true,
                statusBannerMessage = COOLING_DOWN_BANNER,
                warningBadgeText = if (fastChargingHot) CHARGING_THERMAL_BADGE else null
            )
            return
        }

        if (currentThermalStatus == PowerManager.THERMAL_STATUS_MODERATE) {
            _state.value = ThermalBatteryState(
                thermalStatus = currentThermalStatus,
                batteryTempC = currentBatteryTempC,
                isCharging = currentIsCharging,
                ramUsedGb = currentRamUsedGb,
                autoThrottlingEnabled = true,
                throttleLevel = ThermalThrottleLevel.MODERATE,
                isFastChargingHot = fastChargingHot,
                interTokenDelayMs = MODERATE_INTER_TOKEN_DELAY_MS,
                shouldPauseGeneration = false,
                shouldUnloadModels = false,
                statusBannerMessage = null,
                warningBadgeText = if (fastChargingHot) CHARGING_THERMAL_BADGE else MODERATE_THERMAL_BADGE
            )
            return
        }

        _state.value = ThermalBatteryState(
            thermalStatus = currentThermalStatus,
            batteryTempC = currentBatteryTempC,
            isCharging = currentIsCharging,
            ramUsedGb = currentRamUsedGb,
            autoThrottlingEnabled = true,
            throttleLevel = ThermalThrottleLevel.NONE,
            isFastChargingHot = fastChargingHot,
            interTokenDelayMs = 0L,
            shouldPauseGeneration = false,
            shouldUnloadModels = false,
            statusBannerMessage = null,
            warningBadgeText = if (fastChargingHot) CHARGING_THERMAL_BADGE else null
        )
    }

    companion object {
        const val FAST_CHARGING_HOT_TEMP_C = 39.0f
        const val MODERATE_INTER_TOKEN_DELAY_MS = 8L
        const val COOLING_DOWN_BANNER = "Cooling down..."
        const val CHARGING_THERMAL_BADGE = "Charging thermal limit (>39C)"
        const val MODERATE_THERMAL_BADGE = "Thermal throttle"
    }
}
