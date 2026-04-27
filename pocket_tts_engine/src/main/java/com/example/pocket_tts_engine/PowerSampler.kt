package com.example.pocket_tts_engine

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager

/**
 * Snapshots energy / current / charge / temperature from BatteryManager.
 *
 * Notes on Android battery counters:
 *
 *   * BATTERY_PROPERTY_ENERGY_COUNTER (nWh): cumulative remaining energy in
 *     the battery. Decreases as the device discharges. The cleanest way to
 *     measure energy used: delta = start_nwh - end_nwh. Not implemented on
 *     all devices — `Long.MIN_VALUE` means unsupported.
 *
 *   * BATTERY_PROPERTY_CHARGE_COUNTER (µAh): remaining charge. Same idea
 *     as energy counter but in coulombs. Multiply delta by nominal voltage
 *     (~3.85 V) for a rough energy estimate when the energy counter isn't
 *     available.
 *
 *   * BATTERY_PROPERTY_CURRENT_NOW / _AVERAGE (µA, signed): instantaneous
 *     and short-window-averaged current. Negative = discharging. Useful
 *     for "average draw during workload" but noisier than the counters.
 *
 *   * EXTRA_TEMPERATURE (tenths of °C, from ACTION_BATTERY_CHANGED):
 *     battery pack temperature. Not the same as SoC die temp but tracks
 *     it loosely. CPU/skin temps require DEVICE_POWER permission which
 *     normal apps can't hold, so this is the best we can do.
 *
 * Counter resolution is ~1 second / ~1 mAh. Don't expect to measure
 * individual sub-second calls — accumulate over many iterations instead.
 */
class PowerSampler(private val context: Context) {

    private val bm = context.getSystemService(Context.BATTERY_SERVICE) as BatteryManager

    data class Sample(
        val wallTimeNs: Long,
        val energyCounterNwh: Long,   // remaining battery energy, nWh. MIN_VALUE if unsupported.
        val chargeCounterUah: Long,   // remaining charge, µAh. MIN_VALUE if unsupported.
        val currentNowUa: Long,       // instantaneous current, µA (signed). MIN_VALUE if unsupported.
        val currentAvgUa: Long,       // short-window avg current, µA (signed).
        val temperatureC: Float?,     // battery pack temperature, °C. null if unavailable.
        val voltageMv: Int?,          // battery voltage, mV. null if unavailable.
        val isCharging: Boolean
    )

    fun sample(): Sample {
        val intent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val tempC = intent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Int.MIN_VALUE)?.let {
            if (it != Int.MIN_VALUE) it / 10f else null
        }
        val voltageMv = intent?.getIntExtra(BatteryManager.EXTRA_VOLTAGE, -1)?.takeIf { it > 0 }
        val isCharging = bm.isCharging

        return Sample(
            wallTimeNs       = System.nanoTime(),
            energyCounterNwh = tryProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER),
            chargeCounterUah = tryProperty(BatteryManager.BATTERY_PROPERTY_CHARGE_COUNTER),
            currentNowUa     = tryProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW),
            currentAvgUa     = tryProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE),
            temperatureC     = tempC,
            voltageMv        = voltageMv,
            isCharging       = isCharging
        )
    }

    private fun tryProperty(prop: Int): Long =
        try { bm.getLongProperty(prop) } catch (_: Exception) { Long.MIN_VALUE }

    companion object {
        /**
         * Compute energy used between two samples, in microjoules.
         * Tries energy counter first (most accurate), then charge × voltage,
         * then average current × voltage × duration. Returns null if no
         * method is supported on this device.
         */
        fun energyUsedUj(start: Sample, end: Sample): Long? {
            // Best: cumulative energy counter delta (nWh -> µJ: 1 nWh = 3.6 µJ)
            if (start.energyCounterNwh != Long.MIN_VALUE &&
                end.energyCounterNwh   != Long.MIN_VALUE) {
                val deltaNwh = start.energyCounterNwh - end.energyCounterNwh   // discharge is positive
                return (deltaNwh * 36L) / 10L   // ×3.6 in integer arithmetic
            }
            // Fallback: charge counter × voltage
            // 1 µAh × 1 mV = 3.6 µJ
            if (start.chargeCounterUah != Long.MIN_VALUE &&
                end.chargeCounterUah   != Long.MIN_VALUE) {
                val voltageMv = end.voltageMv ?: start.voltageMv ?: 3850   // typical Li-ion
                val deltaUah = start.chargeCounterUah - end.chargeCounterUah
                return (deltaUah * voltageMv * 36L) / 10L
            }
            // Last resort: avg current × voltage × time
            if (end.currentAvgUa != Long.MIN_VALUE) {
                val voltageMv = end.voltageMv ?: 3850
                val durationS = (end.wallTimeNs - start.wallTimeNs) / 1_000_000_000.0
                // µA × mV × s = nJ; ÷1000 = µJ
                val nJ = (-end.currentAvgUa) * voltageMv * durationS   // negate because discharge is negative
                return (nJ / 1000.0).toLong()
            }
            return null
        }
    }
}
