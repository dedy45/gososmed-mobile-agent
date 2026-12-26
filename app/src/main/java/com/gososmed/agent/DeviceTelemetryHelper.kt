package com.gososmed.agent

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.wifi.WifiManager
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.PowerManager
import java.util.Locale

/**
 * Mengumpulkan data telemetri kesehatan fisik perangkat secara live
 * (Baterai, Suhu, Termal OS, RAM Agent PSS vs RAM Sistem, Jaringan, dan deteksi platform sosial media terpasang).
 */
object DeviceTelemetryHelper {

    enum class ThermalLevel {
        NORMAL,
        WARM,
        HOT,
        THROTTLING,
        CRITICAL
    }

    data class TelemetrySnapshot(
        val batteryPct: Int,
        val isCharging: Boolean,
        val temperatureCelsius: Float,
        val wifiSsid: String,
        val pingLatencyMs: Long,
        val isTiktokInstalled: Boolean,
        val isInstagramInstalled: Boolean,
        val isFacebookInstalled: Boolean,
        val isThreadsInstalled: Boolean,
        val isYoutubeInstalled: Boolean,
        val isShopeeInstalled: Boolean = false,
        val isXInstalled: Boolean = false,
        val agentPssKb: Int = -1,
        val agentJavaHeapMb: Int = -1,
        val systemRamUsedBytes: Long = -1L,
        val systemRamTotalBytes: Long = -1L,
        val cpuCores: Int = Runtime.getRuntime().availableProcessors(),
        val thermalLevel: ThermalLevel = ThermalLevel.NORMAL,
        val powerLeaseActive: Boolean = false
    )

    internal fun classifyThermalStatus(androidThermalStatus: Int?, batteryTempC: Float): ThermalLevel {
        if (androidThermalStatus != null && androidThermalStatus >= 0) {
            return when {
                androidThermalStatus >= 4 -> ThermalLevel.CRITICAL
                androidThermalStatus == 3 -> ThermalLevel.THROTTLING
                androidThermalStatus == 2 -> ThermalLevel.HOT
                androidThermalStatus == 1 -> ThermalLevel.WARM
                else -> when {
                    batteryTempC >= 40.0f -> ThermalLevel.HOT
                    batteryTempC >= 37.0f -> ThermalLevel.WARM
                    else -> ThermalLevel.NORMAL
                }
            }
        }
        return when {
            batteryTempC >= 43.0f -> ThermalLevel.CRITICAL
            batteryTempC >= 40.0f -> ThermalLevel.HOT
            batteryTempC >= 37.0f -> ThermalLevel.WARM
            else -> ThermalLevel.NORMAL
        }
    }

    internal fun formatAgentRam(pssKb: Int, heapMb: Int): String = when {
        pssKb > 0 && heapMb >= 0 -> "${pssKb / 1024} MB (Heap $heapMb MB)"
        pssKb > 0 -> "${pssKb / 1024} MB"
        heapMb >= 0 -> "Heap $heapMb MB"
        else -> "N/A"
    }

    internal fun formatSystemRam(usedBytes: Long, totalBytes: Long): String {
        if (totalBytes <= 0L || usedBytes < 0L) return "N/A"
        val gbDiv = 1024.0 * 1024.0 * 1024.0
        val totalGb = totalBytes.toDouble() / gbDiv
        val usedGb = usedBytes.toDouble() / gbDiv
        val pct = ((usedBytes.toDouble() / totalBytes.toDouble()) * 100.0).toInt().coerceIn(0, 100)
        return String.format(Locale.US, "%.1f / %.1f GB (%d%%)", usedGb, totalGb, pct)
    }

    fun getSnapshot(context: Context): TelemetrySnapshot {
        // 1. Baterai & Suhu
        val batteryIntent = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = batteryIntent?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = batteryIntent?.getIntExtra(BatteryManager.EXTRA_SCALE, -1) ?: -1
        val batteryPct = if (level >= 0 && scale > 0) (level * 100) / scale else -1

        val status = batteryIntent?.getIntExtra(BatteryManager.EXTRA_STATUS, -1) ?: -1
        val isCharging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL

        val tempRaw = batteryIntent?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0) ?: 0
        val tempCelsius = tempRaw / 10.0f

        // 2. RAM proses GoSosmed (PSS nyata) & RAM OS keseluruhan (terpisah jelas)
        val agentPssKb = resolveAgentPssKb()
        val rt = Runtime.getRuntime()
        val agentJavaHeapMb = ((rt.totalMemory() - rt.freeMemory()) / (1024L * 1024L)).toInt().coerceAtLeast(0)
        var sysUsedBytes = -1L
        var sysTotalBytes = -1L
        try {
            val am = context.applicationContext.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            if (am != null) {
                val mi = ActivityManager.MemoryInfo()
                am.getMemoryInfo(mi)
                sysTotalBytes = mi.totalMem
                sysUsedBytes = (mi.totalMem - mi.availMem).coerceAtLeast(0L)
            }
        } catch (_: Throwable) {}

        // 3. Status termal OS + lease daya aktif
        val androidThermalStatus = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            try {
                val pm = context.applicationContext.getSystemService(Context.POWER_SERVICE) as? PowerManager
                pm?.currentThermalStatus
            } catch (_: Throwable) {
                null
            }
        } else {
            null
        }
        val thermalLevel = classifyThermalStatus(androidThermalStatus, tempCelsius)
        val powerLeaseActive = AgentForegroundService.instance?.isPowerLeaseActive() == true

        // 4. Info Jaringan & Wi-Fi (defensif terhadap SecurityException / OEM)
        val wifiSsid = try {
            val cm = context.applicationContext.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            val caps = cm?.activeNetwork?.let { cm.getNetworkCapabilities(it) }
            when {
                caps == null -> "Offline"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> {
                    val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
                    @Suppress("DEPRECATION")
                    val rawSsid = wm?.connectionInfo?.ssid?.replace("\"", "").orEmpty()
                    if (rawSsid.isEmpty() || rawSsid == "<unknown ssid>") "Terhubung Wi-Fi" else rawSsid
                }
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "Data Seluler"
                else -> "Terhubung"
            }
        } catch (_: Throwable) {
            "Terhubung Wi-Fi"
        }
        // 5. Latensi Ping real-time
        val pingLatency = AgentWsClient.lastPingLatencyMs

        // 6. Deteksi aplikasi terpasang (cache 60 detik agar ticker UI tidak memicu 5 Binder IPC)
        val apps = resolveInstalledApps(context)

        return TelemetrySnapshot(
            batteryPct = batteryPct,
            isCharging = isCharging,
            temperatureCelsius = tempCelsius,
            wifiSsid = wifiSsid,
            pingLatencyMs = pingLatency,
            isTiktokInstalled = apps.tiktok,
            isInstagramInstalled = apps.instagram,
            isFacebookInstalled = apps.facebook,
            isThreadsInstalled = apps.threads,
            isYoutubeInstalled = apps.youtube,
            isShopeeInstalled = apps.shopee,
            isXInstalled = apps.x,
            agentPssKb = agentPssKb,
            agentJavaHeapMb = agentJavaHeapMb,
            systemRamUsedBytes = sysUsedBytes,
            systemRamTotalBytes = sysTotalBytes,
            cpuCores = rt.availableProcessors(),
            thermalLevel = thermalLevel,
            powerLeaseActive = powerLeaseActive
        )
    }

    private const val PSS_CACHE_TTL_MS = 6_000L
    @Volatile private var cachedPssAtMs: Long = 0L
    @Volatile private var cachedPssKb: Int = -1

    private fun resolveAgentPssKb(): Int {
        val now = System.currentTimeMillis()
        val cached = cachedPssKb
        if (cached > 0 && now - cachedPssAtMs < PSS_CACHE_TTL_MS) {
            return cached
        }
        return try {
            val info = Debug.MemoryInfo()
            Debug.getMemoryInfo(info)
            val pss = info.totalPss
            if (pss > 0) {
                cachedPssKb = pss
                cachedPssAtMs = now
            }
            pss
        } catch (_: Throwable) {
            cached
        }
    }

    val SOCIAL_PLATFORM_PACKAGES: Map<String, List<String>> = linkedMapOf(
        "instagram" to listOf("com.instagram.android"),
        "tiktok" to listOf("com.ss.android.ugc.trill", "com.zhiliaoapp.musically"),
        "youtube" to listOf("com.google.android.youtube"),
        "facebook" to listOf("com.facebook.katana"),
        "threads" to listOf("com.instagram.barcelona"),
        "shopee" to listOf("com.shopee.id"),
        "x" to listOf("com.twitter.android"),
    )

    internal fun detectInstalledPlatforms(isInstalled: (String) -> Boolean): List<String> =
        SOCIAL_PLATFORM_PACKAGES.entries
            .filter { (_, pkgs) -> pkgs.any(isInstalled) }
            .map { it.key }

    private data class InstalledAppsCache(
        val fetchedAtMs: Long,
        val tiktok: Boolean,
        val instagram: Boolean,
        val facebook: Boolean,
        val threads: Boolean,
        val youtube: Boolean,
        val shopee: Boolean,
        val x: Boolean
    )

    private const val INSTALLED_APPS_CACHE_TTL_MS = 60_000L
    @Volatile private var installedAppsCache: InstalledAppsCache? = null

    private fun resolveInstalledApps(context: Context): InstalledAppsCache {
        val now = System.currentTimeMillis()
        val cached = installedAppsCache
        if (cached != null && now - cached.fetchedAtMs < INSTALLED_APPS_CACHE_TTL_MS) {
            return cached
        }
        val pm = context.applicationContext.packageManager
        fun isPkgInstalled(pkg: String): Boolean = try {
            pm.getPackageInfo(pkg, 0)
            true
        } catch (_: PackageManager.NameNotFoundException) {
            false
        }
        val installed = detectInstalledPlatforms(::isPkgInstalled).toSet()
        return InstalledAppsCache(
            fetchedAtMs = now,
            tiktok = "tiktok" in installed,
            instagram = "instagram" in installed,
            facebook = "facebook" in installed,
            threads = "threads" in installed,
            youtube = "youtube" in installed,
            shopee = "shopee" in installed,
            x = "x" in installed
        ).also { installedAppsCache = it }
    }
}
