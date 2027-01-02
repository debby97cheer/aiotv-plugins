package com.aiotvlauncher.grandmatv

import android.content.Context
import com.aiotvlauncher.grandmatv.ysp.YangshipinNativeClient.YspChannel
import org.json.JSONArray
import org.json.JSONObject

/**
 * 极简本地持久化：默认起播频道、画质、分组筛选、开机自启开关、设备身份与频道表离线缓存。
 */
object GrandmaPrefs {

    private const val PREF = "grandma_tv_prefs"
    private const val K_STARTUP_PID = "startup_pid"
    private const val K_STARTUP_NAME = "startup_name"
    private const val K_DEF = "definition"
    private const val K_FILTER = "group_filter"
    private const val K_BOOT = "boot_auto_start"
    private const val K_VOICE_MODE = "voice_announce_mode"
    private const val K_GUID = "ysp_guid"
    private const val K_ESTID = "ysp_estid"
    private const val K_CACHED_CHANNELS = "cached_channels_v1"

    enum class GroupFilter(val label: String) {
        ALL("全部频道"),
        CCTV("仅看央视"),
        SATELLITE("仅看卫视"),
        ;

        fun next(): GroupFilter = entries[(ordinal + 1) % entries.size]

        companion object {
            fun of(raw: String?): GroupFilter = entries.firstOrNull { it.name == raw } ?: ALL
        }
    }

    fun getStartupPid(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_STARTUP_PID, "").orEmpty()

    fun getStartupName(ctx: Context): String =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_STARTUP_NAME, "").orEmpty()

    fun setStartupChannel(ctx: Context, pid: String, name: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_STARTUP_PID, pid)
            .putString(K_STARTUP_NAME, name)
            .apply()
    }

    fun getDefinition(ctx: Context): String {
        // Android 6/7 老电视默认优先 720P（shd）防老硬解掉帧或 1080P50 黑屏，家人随时可按左键或菜单切 1080P
        val defaultDef = if (android.os.Build.VERSION.SDK_INT <= 24) "shd" else "fhd"
        return ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_DEF, defaultDef).orEmpty()
            .ifBlank { defaultDef }
    }

    fun setDefinition(ctx: Context, def: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_DEF, def)
            .apply()
    }

    fun nextDefinition(cur: String): String = when (cur) {
        "fhd" -> "shd"
        "shd" -> "hd"
        else -> "fhd"
    }

    fun definitionShortLabel(def: String): String = when (def) {
        "fhd" -> "1080P 超清"
        "shd" -> "720P 高清"
        "hd" -> "540P 标清"
        else -> def.uppercase()
    }

    fun getGroupFilter(ctx: Context): GroupFilter =
        GroupFilter.of(ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_FILTER, null))

    fun setGroupFilter(ctx: Context, filter: GroupFilter) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_FILTER, filter.name)
            .apply()
    }

    fun isBootAutoStart(ctx: Context): Boolean =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(K_BOOT, false)

    fun setBootAutoStart(ctx: Context, enabled: Boolean) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(K_BOOT, enabled)
            .apply()
    }

    /** 语音播报模式：0=全开（换台+整点报时+卡顿提醒，默认），1=仅换台与卡顿提醒，2=关闭语音。 */
    fun getVoiceMode(ctx: Context): Int =
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getInt(K_VOICE_MODE, 0).coerceIn(0, 2)

    fun setVoiceMode(ctx: Context, mode: Int) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putInt(K_VOICE_MODE, mode.coerceIn(0, 2))
            .apply()
    }

    fun cycleVoiceMode(ctx: Context): Int {
        val next = (getVoiceMode(ctx) + 1) % 3
        setVoiceMode(ctx, next)
        return next
    }

    fun voiceModeLabel(mode: Int): String = when (mode) {
        0 -> "语音：全开"
        1 -> "语音：不报时"
        else -> "语音：关"
    }

    fun isVoiceEnabled(ctx: Context): Boolean = getVoiceMode(ctx) != 2

    fun isHourlyChimeEnabled(ctx: Context): Boolean = getVoiceMode(ctx) == 0

    fun loadIdentity(ctx: Context): Pair<String?, String?> {
        val p = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return p.getString(K_GUID, null) to p.getString(K_ESTID, null)
    }

    fun saveIdentity(ctx: Context, guid: String, estid: String) {
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_GUID, guid)
            .putString(K_ESTID, estid)
            .apply()
    }

    fun saveCachedChannels(ctx: Context, list: List<YspChannel>) {
        if (list.isEmpty()) return
        ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putString(K_CACHED_CHANNELS, encodeChannels(list))
            .apply()
    }

    fun loadCachedChannels(ctx: Context): List<YspChannel> {
        val raw = ctx.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(K_CACHED_CHANNELS, null)
            ?: return emptyList()
        return decodeChannels(raw)
    }

    internal fun encodeChannels(list: List<YspChannel>): String {
        val arr = JSONArray()
        for (c in list) {
            arr.put(
                JSONObject()
                    .put("pid", c.pid)
                    .put("sid", c.streamId)
                    .put("name", c.name)
                    .put("raw", c.rawName)
                    .put("grp", c.group)
                    .put("logo", c.logo.orEmpty())
            )
        }
        return arr.toString()
    }

    internal fun decodeChannels(json: String): List<YspChannel> = runCatching {
        val arr = JSONArray(json)
        val out = ArrayList<YspChannel>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val pid = o.optString("pid")
            val sid = o.optString("sid")
            val name = o.optString("name")
            if (pid.isBlank() || sid.isBlank() || name.isBlank()) continue
            out += YspChannel(
                pid = pid,
                streamId = sid,
                name = name,
                rawName = o.optString("raw", name),
                group = o.optString("grp", "CCTV"),
                logo = o.optString("logo").takeIf { it.startsWith("http") },
            )
        }
        out
    }.getOrDefault(emptyList())

    internal fun filterChannels(all: List<YspChannel>, filter: GroupFilter): List<YspChannel> = when (filter) {
        GroupFilter.ALL -> all
        GroupFilter.CCTV -> all.filter { it.group == "CCTV" }.ifEmpty { all }
        GroupFilter.SATELLITE -> all.filter { it.group != "CCTV" }.ifEmpty { all }
    }

    /** 决定起播频道下标：优先命中用户设定的起播台 pid；否则优先 CCTV1 综合；再兜底第 0 个。 */
    internal fun pickStartupIndex(list: List<YspChannel>, startupPid: String): Int {
        if (list.isEmpty()) return -1
        if (startupPid.isNotBlank()) {
            val idx = list.indexOfFirst { it.pid == startupPid }
            if (idx >= 0) return idx
        }
        val cctv1 = list.indexOfFirst {
            it.rawName.equals("CCTV1", ignoreCase = true) ||
                it.rawName.equals("CCTV-1", ignoreCase = true) ||
                it.name.startsWith("CCTV1 ", ignoreCase = true)
        }
        return if (cctv1 >= 0) cctv1 else 0
    }

    /** 循环上下换台下标（播完最后一个自动回到第 1 个，往前翻自动到最后一个）。 */
    internal fun wrapIndex(current: Int, delta: Int, size: Int): Int {
        if (size <= 0) return -1
        return ((current + delta) % size + size) % size
    }
}
