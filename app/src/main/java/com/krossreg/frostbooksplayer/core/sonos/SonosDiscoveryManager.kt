package com.krossreg.frostbooksplayer.core.sonos

import android.content.Context
import android.net.wifi.WifiManager
import android.util.Log
import com.vmichalak.sonoscontroller.SonosDevice
import com.vmichalak.sonoscontroller.SonosDiscovery
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Discovers Sonos speakers via SSDP, off the main thread.
 *
 * SSDP relies on UDP multicast, which Android drops by default to save power, so
 * a [WifiManager.MulticastLock] must be held for the duration of the scan
 * (requires `CHANGE_WIFI_MULTICAST_STATE`). Zone names are also fetched here
 * because [SonosDevice.getZoneName] is itself a blocking network call.
 */
object SonosDiscoveryManager {

    private const val TAG = "SonosDiscovery"
    private const val MULTICAST_LOCK_TAG = "frostbooks-sonos-ssdp"

    data class SonosTarget(val device: SonosDevice, val name: String)

    suspend fun discover(context: Context, timeoutMs: Int = 3000): List<SonosTarget> =
        withContext(Dispatchers.IO) {
            val wifi = context.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val lock = wifi?.createMulticastLock(MULTICAST_LOCK_TAG)?.apply {
                setReferenceCounted(true)
                runCatching { acquire() }
            }
            try {
                val devices = try {
                    SonosDiscovery.discover(timeoutMs)
                } catch (e: Exception) {
                    Log.w(TAG, "SSDP discovery failed", e)
                    emptyList()
                }
                devices.map { device ->
                    val name = try {
                        device.zoneName.ifBlank { device.ipAddress }
                    } catch (e: Exception) {
                        device.ipAddress
                    }
                    SonosTarget(device, name)
                }
            } finally {
                runCatching { lock?.release() }
            }
        }

    /** Connect to a Sonos speaker by IP — manual fallback when discovery finds
     *  nothing (e.g. an OEM Wi-Fi stack that silently drops multicast). */
    fun fromIp(ip: String): SonosDevice = SonosDevice(ip.trim())
}
