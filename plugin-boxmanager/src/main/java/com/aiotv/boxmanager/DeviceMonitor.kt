package com.aiotv.boxmanager

import android.app.ActivityManager
import android.content.Context
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.TrafficStats
import android.net.wifi.WifiManager
import android.os.Build
import android.os.Environment
import android.os.StatFs
import android.os.SystemClock
import android.view.WindowManager
import org.json.JSONObject
import java.io.File
import java.net.Inet4Address
import java.net.NetworkInterface
import java.util.Locale

data class BoxMetrics(
    val deviceModel: String,
    val androidVersion: String,
    val screenInfo: String,
    val uptimeText: String,
    val cpuModel: String,
    val cpuCores: Int,
    val cpuFreqMhz: Int,
    val cpuMaxMhz: Int,
    val cpuTempC: Float?,
    val memUsedBytes: Long,
    val memTotalBytes: Long,
    val memAvailBytes: Long,
    val storageUsedBytes: Long,
    val storageTotalBytes: Long,
    val storageAvailBytes: Long,
    val rxBytesPerSec: Long,
    val txBytesPerSec: Long,
    val totalRxBytes: Long,
    val totalTxBytes: Long,
    val networkType: String,
    val wifiSsid: String,
    val wifiRssi: Int?,
    val lanIp: String,
) {
    val memPercent: Int
        get() = if (memTotalBytes > 0) ((memUsedBytes * 100) / memTotalBytes).toInt().coerceIn(0, 100) else 0

    val storagePercent: Int
        get() = if (storageTotalBytes > 0) ((storageUsedBytes * 100) / storageTotalBytes).toInt().coerceIn(0, 100) else 0

    fun toJson(): JSONObject = JSONObject().apply {
        put("deviceModel", deviceModel)
        put("androidVersion", androidVersion)
        put("screenInfo", screenInfo)
        put("uptime", uptimeText)
        put("cpuModel", cpuModel)
        put("cpuCores", cpuCores)
        put("cpuFreqMhz", cpuFreqMhz)
        put("cpuMaxMhz", cpuMaxMhz)
        put("cpuTempC", cpuTempC?.let { String.format(Locale.ROOT, "%.1f°C", it) } ?: "未知")
        put("memUsed", DeviceMonitor.formatBytes(memUsedBytes))
        put("memTotal", DeviceMonitor.formatBytes(memTotalBytes))
        put("memPercent", memPercent)
        put("storageUsed", DeviceMonitor.formatBytes(storageUsedBytes))
        put("storageTotal", DeviceMonitor.formatBytes(storageTotalBytes))
        put("storagePercent", storagePercent)
        put("rxSpeed", DeviceMonitor.formatSpeed(rxBytesPerSec))
        put("txSpeed", DeviceMonitor.formatSpeed(txBytesPerSec))
        put("networkType", networkType)
        put("wifiSsid", wifiSsid)
        put("lanIp", lanIp)
    }
}

object DeviceMonitor {

    private var lastRxBytes: Long = -1L
    private var lastTxBytes: Long = -1L
    private var lastSampleMs: Long = 0L
    private var cachedCpuModel: String? = null

    fun sample(context: Context): BoxMetrics {
        val now = System.currentTimeMillis()
        val rxNow = TrafficStats.getTotalRxBytes().let { if (it < 0) 0L else it }
        val txNow = TrafficStats.getTotalTxBytes().let { if (it < 0) 0L else it }
        var rxSpeed = 0L
        var txSpeed = 0L
        if (lastSampleMs > 0L && now > lastSampleMs) {
            val dtSec = (now - lastSampleMs) / 1000.0
            if (dtSec > 0.1) {
                rxSpeed = ((rxNow - lastRxBytes).coerceAtLeast(0L) / dtSec).toLong()
                txSpeed = ((txNow - lastTxBytes).coerceAtLeast(0L) / dtSec).toLong()
            }
        }
        lastRxBytes = rxNow
        lastTxBytes = txNow
        lastSampleMs = now

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val mi = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(mi)
        val memTotal = mi.totalMem.coerceAtLeast(1L)
        val memAvail = mi.availMem.coerceAtLeast(0L)
        val memUsed = (memTotal - memAvail).coerceAtLeast(0L)

        val stat = StatFs(Environment.getDataDirectory().path)
        val storTotal = stat.totalBytes.coerceAtLeast(1L)
        val storAvail = stat.availableBytes.coerceAtLeast(0L)
        val storUsed = (storTotal - storAvail).coerceAtLeast(0L)

        val (netType, ssid, rssi) = readNetworkInfo(context)
        return BoxMetrics(
            deviceModel = "${Build.MANUFACTURER} ${Build.MODEL}".trim(),
            androidVersion = "Android ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})",
            screenInfo = readScreenInfo(context),
            uptimeText = formatUptime(SystemClock.elapsedRealtime()),
            cpuModel = readCpuModel(),
            cpuCores = Runtime.getRuntime().availableProcessors(),
            cpuFreqMhz = readCpuFreqKhz("/sys/devices/system/cpu/cpu0/cpufreq/scaling_cur_freq") / 1000,
            cpuMaxMhz = readCpuFreqKhz("/sys/devices/system/cpu/cpu0/cpufreq/cpuinfo_max_freq") / 1000,
            cpuTempC = readCpuTempC(),
            memUsedBytes = memUsed,
            memTotalBytes = memTotal,
            memAvailBytes = memAvail,
            storageUsedBytes = storUsed,
            storageTotalBytes = storTotal,
            storageAvailBytes = storAvail,
            rxBytesPerSec = rxSpeed,
            txBytesPerSec = txSpeed,
            totalRxBytes = rxNow,
            totalTxBytes = txNow,
            networkType = netType,
            wifiSsid = ssid,
            wifiRssi = rssi,
            lanIp = getLanIpv4(),
        )
    }

    @Suppress("DEPRECATION")
    private fun readScreenInfo(context: Context): String = runCatching {
        val dm = context.resources.displayMetrics
        val wm = context.getSystemService(Context.WINDOW_SERVICE) as? WindowManager
        val hz = runCatching { wm?.defaultDisplay?.refreshRate?.toInt() ?: 60 }.getOrDefault(60)
        "${dm.widthPixels}x${dm.heightPixels} @ ${hz}Hz"
    }.getOrDefault("标准大屏")

    private fun formatUptime(ms: Long): String {
        val totalMin = (ms / 60_000L).coerceAtLeast(0L)
        val days = totalMin / (60 * 24)
        val hours = (totalMin % (60 * 24)) / 60
        val mins = totalMin % 60
        return when {
            days > 0 -> "${days}天 ${hours}小时 ${mins}分"
            hours > 0 -> "${hours}小时 ${mins}分"
            else -> "${mins}分钟"
        }
    }

    private fun readCpuTempC(): Float? {
        val zones = (0..6).map { "/sys/class/thermal/thermal_zone$it/temp" } + listOf(
            "/sys/devices/virtual/thermal/thermal_zone0/temp",
        )
        for (p in zones) {
            val raw = runCatching { File(p).readText().trim().toFloatOrNull() }.getOrNull() ?: continue
            val c = if (raw > 1000f) raw / 1000f else raw
            if (c in 10f..120f) return c
        }
        return null
    }

    private fun readCpuModel(): String {
        cachedCpuModel?.let { return it }
        val soc = if (Build.VERSION.SDK_INT >= 31) {
            runCatching { Build.SOC_MODEL }.getOrNull()?.takeIf { it.isNotBlank() && it != "unknown" }
        } else null
        val fromProc = runCatching {
            val lines = File("/proc/cpuinfo").readLines()
            val hw = lines.firstOrNull { it.startsWith("Hardware", true) }?.substringAfter(':')?.trim()
            val model = lines.firstOrNull { it.startsWith("model name", true) }?.substringAfter(':')?.trim()
            hw?.takeIf { it.isNotBlank() } ?: model?.takeIf { it.isNotBlank() }
        }.getOrNull()
        val abi = Build.SUPPORTED_ABIS.firstOrNull().orEmpty()
        val result = listOfNotNull(soc, fromProc, Build.HARDWARE.takeIf { it.isNotBlank() && it != "unknown" })
            .distinct()
            .take(2)
            .joinToString(" / ")
            .ifBlank { Build.BOARD }
            .let { if (abi.isNotBlank()) "$it ($abi)" else it }
        cachedCpuModel = result
        return result
    }

    private fun readCpuFreqKhz(path: String): Int = runCatching {
        File(path).readText().trim().toIntOrNull() ?: 0
    }.getOrDefault(0)

    @Suppress("DEPRECATION")
    private fun readNetworkInfo(context: Context): Triple<String, String, Int?> {
        var netType = "未连接"
        runCatching {
            val cm = context.getSystemService(Context.CONNECTIVITY_SERVICE) as? ConnectivityManager
            if (cm != null && Build.VERSION.SDK_INT >= 23) {
                val caps = cm.getNetworkCapabilities(cm.activeNetwork)
                netType = when {
                    caps == null -> "未连接"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "有线以太网"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "Wi-Fi 无线"
                    caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "移动网络"
                    else -> "已连接"
                }
            }
        }
        var rssi: Int? = null
        val ssid = runCatching {
            val wm = context.applicationContext.getSystemService(Context.WIFI_SERVICE) as? WifiManager
            val info = wm?.connectionInfo
            if (info != null && info.rssi in -110..-1) rssi = info.rssi
            val raw = info?.ssid?.trim()?.removePrefix("\"")?.removeSuffix("\"").orEmpty()
            when {
                netType == "有线以太网" -> "有线直连"
                raw.isBlank() || raw.equals("<unknown ssid>", true) -> "已连接（系统隐藏名称）"
                else -> raw
            }
        }.getOrDefault("未知")
        return Triple(netType, ssid, rssi)
    }

    fun getLanIpv4(): String {
        val candidates = mutableListOf<String>()
        runCatching {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return@runCatching
            while (ifaces.hasMoreElements()) {
                val nif = ifaces.nextElement()
                if (!nif.isUp || nif.isLoopback) continue
                val addrs = nif.inetAddresses
                while (addrs.hasMoreElements()) {
                    val addr = addrs.nextElement()
                    if (addr is Inet4Address && !addr.isLoopbackAddress) {
                        val ip = addr.hostAddress ?: continue
                        if (ip.startsWith("192.168.") || ip.startsWith("10.") || ip.startsWith("172.")) {
                            candidates.add(0, ip)
                        } else {
                            candidates.add(ip)
                        }
                    }
                }
            }
        }
        return candidates.firstOrNull() ?: "127.0.0.1"
    }

    fun formatBytes(bytes: Long): String {
        val b = bytes.coerceAtLeast(0L).toDouble()
        return when {
            b >= 1024.0 * 1024 * 1024 -> String.format(Locale.ROOT, "%.2f GB", b / (1024.0 * 1024 * 1024))
            b >= 1024.0 * 1024 -> String.format(Locale.ROOT, "%.1f MB", b / (1024.0 * 1024))
            b >= 1024.0 -> String.format(Locale.ROOT, "%.1f KB", b / 1024.0)
            else -> "$bytes B"
        }
    }

    fun formatSpeed(bytesPerSec: Long): String = "${formatBytes(bytesPerSec)}/s"
}
