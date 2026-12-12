package com.cactus.localchat

import android.app.ActivityManager
import android.content.Context
import android.os.PowerManager
import androidx.test.core.app.ApplicationProvider
import com.cactus.localchat.model.ThermalThrottleLevel
import com.cactus.localchat.thermal.AndroidThermalTelemetrySource
import com.cactus.localchat.thermal.ThermalBatteryGuard
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class ThermalBatteryGuardTest {

    @Test
    fun moderateThermalStatusCapsThreadsAt2AndAdds8MsDelay() {
        val telemetry = FakeThermalTelemetrySource(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            batteryTempC = 34.0f,
            isCharging = false,
            memoryUsageGb = 3.2f
        )
        val guard = ThermalBatteryGuard(telemetry)
        guard.start()

        assertEquals(ThermalThrottleLevel.NONE, guard.state.value.throttleLevel)
        assertEquals(4, guard.state.value.effectiveThreads(4))
        assertEquals(0L, guard.state.value.interTokenDelayMs)

        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)

        val state = guard.state.value
        assertEquals(ThermalThrottleLevel.MODERATE, state.throttleLevel)
        assertEquals(2, state.effectiveThreads(4))
        assertEquals(2, state.effectiveThreads(8))
        assertEquals(1, state.effectiveThreads(1))
        assertEquals(8L, state.interTokenDelayMs)
        assertFalse(state.shouldPauseGeneration)
        assertFalse(state.shouldUnloadModels)
        assertEquals(ThermalBatteryGuard.MODERATE_THERMAL_BADGE, state.warningBadgeText)

        guard.stop()
        assertEquals(1, telemetry.stopCount)
    }

    @Test
    fun severeThermalStatusPausesUnloadsAndMaintainsHysteresisUntilLightOrNone() {
        val telemetry = FakeThermalTelemetrySource()
        val guard = ThermalBatteryGuard(telemetry)
        guard.start()

        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)

        var state = guard.state.value
        assertEquals(ThermalThrottleLevel.SEVERE, state.throttleLevel)
        assertTrue(state.shouldPauseGeneration)
        assertTrue(state.shouldUnloadModels)
        assertEquals("Cooling down...", state.statusBannerMessage)
        assertEquals(2, state.effectiveThreads(4))

        // Dropping to MODERATE must keep severe cooldown hysteresis active
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        state = guard.state.value
        assertEquals(ThermalThrottleLevel.SEVERE, state.throttleLevel)
        assertTrue(state.shouldPauseGeneration)
        assertTrue(state.shouldUnloadModels)
        assertEquals("Cooling down...", state.statusBannerMessage)

        // Dropping to LIGHT clears severe cooldown
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_LIGHT)
        state = guard.state.value
        assertEquals(ThermalThrottleLevel.NONE, state.throttleLevel)
        assertFalse(state.shouldPauseGeneration)
        assertFalse(state.shouldUnloadModels)
        assertNull(state.statusBannerMessage)
        assertEquals(4, state.effectiveThreads(4))

        // Re-enter SEVERE (or CRITICAL) and verify NONE also clears cooldown
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_CRITICAL)
        assertTrue(guard.state.value.shouldPauseGeneration)
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        assertFalse(guard.state.value.shouldPauseGeneration)
        assertEquals(ThermalThrottleLevel.NONE, guard.state.value.throttleLevel)
    }

    @Test
    fun fastChargingAbove39CThrottlesThreadsTo2AndShowsWarningBadgeEvenDuringModerate() {
        val telemetry = FakeThermalTelemetrySource(
            thermalStatus = PowerManager.THERMAL_STATUS_NONE,
            batteryTempC = 39.0f,
            isCharging = true
        )
        val guard = ThermalBatteryGuard(telemetry)
        guard.start()

        // Exactly 39.0C is NOT > 39.0C
        assertFalse(guard.state.value.isFastChargingHot)
        assertEquals(4, guard.state.value.effectiveThreads(4))
        assertNull(guard.state.value.warningBadgeText)

        // Unplugged above 39.0C is NOT fast-charging hot
        telemetry.emitBattery(tempC = 41.0f, charging = false)
        assertFalse(guard.state.value.isFastChargingHot)
        assertEquals(4, guard.state.value.effectiveThreads(4))

        // Charging + > 39.0C triggers charging thermal limit
        telemetry.emitBattery(tempC = 39.5f, charging = true)
        var state = guard.state.value
        assertTrue(state.isFastChargingHot)
        assertEquals(2, state.effectiveThreads(4))
        assertEquals("Charging thermal limit (>39C)", state.warningBadgeText)

        // Also preserved during MODERATE thermal status
        telemetry.emitThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        state = guard.state.value
        assertEquals(ThermalThrottleLevel.MODERATE, state.throttleLevel)
        assertTrue(state.isFastChargingHot)
        assertEquals(2, state.effectiveThreads(4))
        assertEquals(8L, state.interTokenDelayMs)
        assertEquals("Charging thermal limit (>39C)", state.warningBadgeText)
    }

    @Test
    fun disablingAutoThrottlingResetsLimitsWhileTelemetryContinuesUpdating() {
        val telemetry = FakeThermalTelemetrySource(
            thermalStatus = PowerManager.THERMAL_STATUS_SEVERE,
            batteryTempC = 42.0f,
            isCharging = true,
            memoryUsageGb = 4.1f
        )
        val guard = ThermalBatteryGuard(telemetry)
        guard.start()

        assertTrue(guard.state.value.shouldPauseGeneration)
        assertEquals(2, guard.state.value.effectiveThreads(6))

        guard.setAutoThrottlingEnabled(false)
        var state = guard.state.value
        assertFalse(state.autoThrottlingEnabled)
        assertEquals(ThermalThrottleLevel.NONE, state.throttleLevel)
        assertEquals(0L, state.interTokenDelayMs)
        assertFalse(state.shouldPauseGeneration)
        assertFalse(state.shouldUnloadModels)
        assertNull(state.statusBannerMessage)
        assertNull(state.warningBadgeText)
        assertEquals(6, state.effectiveThreads(6))

        // Telemetry updates continue while throttling is disabled
        telemetry.emitBattery(tempC = 43.5f, charging = true)
        telemetry.memoryUsageGb = 4.6f
        guard.refreshMemorySnapshot()

        state = guard.state.value
        assertEquals(43.5f, state.batteryTempC, 0.01f)
        assertTrue(state.isFastChargingHot)
        assertEquals(4.6f, state.ramUsedGb, 0.01f)
        assertFalse(state.shouldPauseGeneration)
        assertEquals(6, state.effectiveThreads(6))
    }

    @Test
    fun androidTelemetrySourceComputesRamUsageFromActivityManager() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val activityManager = context.getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
        val shadowAm = Shadows.shadowOf(activityManager)
        val memInfo = ActivityManager.MemoryInfo().apply {
            totalMem = 12L * 1024L * 1024L * 1024L
            availMem = 8L * 1024L * 1024L * 1024L
        }
        shadowAm.setMemoryInfo(memInfo)

        val source = AndroidThermalTelemetrySource(context)
        val guard = ThermalBatteryGuard(source)
        guard.refreshMemorySnapshot()

        assertEquals(4.0f, source.readMemoryUsageGb(), 0.01f)
        assertEquals(4.0f, guard.state.value.ramUsedGb, 0.01f)
    }
}
