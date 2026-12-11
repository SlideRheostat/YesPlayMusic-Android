package com.litemusic

import android.content.Context
import android.content.SharedPreferences
import java.util.UUID

/** 轻量偏好存储：登录态、设备标识、用户资料 */
object Prefs {
    private lateinit var sp: SharedPreferences

    fun init(ctx: Context) {
        sp = ctx.getSharedPreferences("lite", Context.MODE_PRIVATE)
        if (deviceId.isEmpty()) {
            deviceId = randomHex()
        }
        if (musicA.isEmpty()) {
            musicA = randomHex()
        }
        // web 会话访客标识需保持稳定：每次请求随机生成会被服务端视为新会话，
        // 更容易触发风控与"登录状态已过期"
        if (ntesNuid.isEmpty()) {
            ntesNuid = randomHex()
            ntesNnid = "$ntesNuid,${System.currentTimeMillis()}"
        }
        if (nmtid.isEmpty()) {
            nmtid = newNmtid()
        } else if (!nmtid.startsWith("00O")) {
            // 旧版本随机 hex 不是官方 NMTID 格式，重新生成以免被风控
            nmtid = newNmtid()
        }
        if (wnmcid.isEmpty()) {
            wnmcid = newWnmcid()
        }
    }

    private fun randomHex(): String = UUID.randomUUID().toString().replace("-", "")

    var deviceId: String
        get() = sp.getString("deviceId", "") ?: ""
        set(v) { sp.edit().putString("deviceId", v).apply() }

    var musicA: String
        get() = sp.getString("musicA", "") ?: ""
        set(v) { sp.edit().putString("musicA", v).apply() }

    private var ntesNuid: String
        get() = sp.getString("ntesNuid", "") ?: ""
        set(v) { sp.edit().putString("ntesNuid", v).apply() }

    private var ntesNnid: String
        get() = sp.getString("ntesNnid", "") ?: ""
        set(v) { sp.edit().putString("ntesNnid", v).apply() }

    private var nmtid: String
        get() = sp.getString("nmtid", "") ?: ""
        set(v) { sp.edit().putString("nmtid", v).apply() }

    private var wnmcid: String
        get() = sp.getString("wnmcid", "") ?: ""
        set(v) { sp.edit().putString("wnmcid", v).apply() }

    var musicU: String
        get() = sp.getString("musicU", "") ?: ""
        set(v) { sp.edit().putString("musicU", v).apply() }

    var csrf: String
        get() = sp.getString("csrf", "") ?: ""
        set(v) { sp.edit().putString("csrf", v).apply() }

    var userId: Long
        get() = sp.getLong("userId", 0)
        set(v) { sp.edit().putLong("userId", v).apply() }

    var nickname: String
        get() = sp.getString("nickname", "") ?: ""
        set(v) { sp.edit().putString("nickname", v).apply() }

    var avatar: String
        get() = sp.getString("avatar", "") ?: ""
        set(v) { sp.edit().putString("avatar", v).apply() }

    var vipType: Int
        get() = sp.getInt("vipType", 0)
        set(v) { sp.edit().putInt("vipType", v).apply() }

    /** 音质：standard=128k exhigh=320k lossless=无损（服务端仅支持这三档；旧值 higher 归一化为 standard） */
    var level: String
        get() {
            val v = sp.getString("level", "standard") ?: "standard"
            return if (v == "higher") "standard" else v
        }
        set(v) { sp.edit().putString("level", v).apply() }

    /** 缓存体积上限（MB），按体积淘汰缓存歌曲 */
    var cacheMB: Int
        get() = sp.getInt("cacheMB", 256)
        set(v) { sp.edit().putInt("cacheMB", v).apply() }

    /** 歌词附加显示：0 不显示 / 1 中文翻译 / 2 平假名注音（二选一） */
    const val AUX_NONE = 0
    const val AUX_TRANS = 1
    const val AUX_ROMA = 2

    var auxMode: Int
        get() {
            val saved = sp.getInt("auxMode", -1)
            if (saved in AUX_NONE..AUX_ROMA) return saved
            // 兼容旧版本两个开关同时存在的状态：优先迁移为中文翻译
            val trans = sp.getBoolean("showTrans", true)
            val roma = sp.getBoolean("showRoma", true)
            return when {
                trans -> AUX_TRANS
                roma -> AUX_ROMA
                else -> AUX_NONE
            }
        }
        set(v) {
            sp.edit().putInt("auxMode", v.coerceIn(AUX_NONE, AUX_ROMA))
                .remove("showTrans").remove("showRoma").apply()
        }

    /** 歌词字号（sp） */
    var lyricSize: Int
        get() = sp.getInt("lyricSize", 15)
        set(v) { sp.edit().putInt("lyricSize", v).apply() }

    /** 播放模式记忆：0顺序 1单曲 2随机 */
    var playMode: Int
        get() = sp.getInt("playMode", 0)
        set(v) { sp.edit().putInt("playMode", v).apply() }

    /** 外观模式：0=跟随系统 1=浅色 2=深色 */
    var themeMode: Int
        get() = sp.getInt("themeMode", 0)
        set(v) { sp.edit().putInt("themeMode", v).apply() }

    /** 播放页防熄屏：开启后播放页保持屏幕常亮 */
    var keepScreenOn: Boolean
        get() = sp.getBoolean("keepScreenOn", true)
        set(v) { sp.edit().putBoolean("keepScreenOn", v).apply() }

    /** 播放页全屏：开启后播放页隐藏状态栏 */
    var playerFullscreen: Boolean
        get() = sp.getBoolean("playerFullscreen", false)
        set(v) { sp.edit().putBoolean("playerFullscreen", v).apply() }

    /** 播放会话快照（队列/下标/模式），用于服务被系统回收后恢复播放 */
    var session: String
        get() = sp.getString("session", "") ?: ""
        set(v) { sp.edit().putString("session", v).apply() }

    /** 自定义主题色（#RRGGBB），为空表示使用默认主题色 */
    var themeColorHex: String
        get() = sp.getString("themeColorHex", "") ?: ""
        set(v) { sp.edit().putString("themeColorHex", v).apply() }

    val loggedIn: Boolean get() = musicU.isNotEmpty()

    // ---- 搜索历史：最近 50 个关键词，去重，最新在前 ----

    fun searchHistory(): List<String> {
        val raw = sp.getString("searchHistory", "") ?: ""
        if (raw.isEmpty()) return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val s = arr.optString(i)
                if (s.isNotEmpty()) out.add(s)
            }
            out
        } catch (_: Exception) {
            emptyList()
        }
    }

    fun recordSearch(keyword: String) {
        val kw = keyword.trim()
        if (kw.isEmpty()) return
        val list = searchHistory().toMutableList()
        list.remove(kw)
        list.add(0, kw)
        while (list.size > 50) list.removeAt(list.size - 1)
        val arr = org.json.JSONArray()
        for (s in list) arr.put(s)
        sp.edit().putString("searchHistory", arr.toString()).apply()
    }

    /** 删除单条搜索历史（长按标签删除） */
    fun removeSearch(keyword: String) {
        val list = searchHistory().toMutableList()
        if (!list.remove(keyword)) return
        val arr = org.json.JSONArray()
        for (s in list) arr.put(s)
        sp.edit().putString("searchHistory", arr.toString()).apply()
    }

    // ---- 私人FM 近期播放记录已移除：推荐池由服务端按播放行为滚动，客户端不再本地去重 ----

    fun clearLogin() {
        sp.edit().remove("musicU").remove("csrf").remove("userId")
            .remove("nickname").remove("avatar").remove("vipType")
            .remove("extraCookies").apply()
    }

    // ---- weapi 所需完整 cookie（官方做法：全量保存、全量回传） ----

    private var extraCookies: String
        get() = sp.getString("extraCookies", "") ?: ""
        set(v) { sp.edit().putString("extraCookies", v).apply() }

    @Synchronized
    fun saveCookie(k: String, v: String) {
        if (v.isEmpty() || v == "null") return
        when (k) {
            "MUSIC_U" -> musicU = v
            "MUSIC_A" -> musicA = v
            "__csrf" -> csrf = v
            "__NMTID_0" -> putExtra("NMTID", v)
            // 官方做法：登录/响应下发的全部 cookie 都持久化（result.cookie.join(';')），
            // 只挑几个键会丢失服务器轮换的会话 cookie，导致频繁"登录状态已过期"
            else -> putExtra(k, v)
        }
    }

    private fun putExtra(k: String, v: String) {
        val obj = try { org.json.JSONObject(extraCookies) } catch (e: Exception) { org.json.JSONObject() }
        obj.put(k, v)
        extraCookies = obj.toString()
    }

    /** weapi 请求的 Cookie 头：MUSIC_U + __csrf + 官方 web 会话必备字段（缺省会返回空响应） */
    fun weapiCookieHeader(): String {
        val map = LinkedHashMap<String, String>()
        if (musicU.isNotEmpty()) map["MUSIC_U"] = musicU
        // 匿名会话令牌：登录/关注等风控接口要求携带，缺失会被判 -462
        if (musicA.isNotEmpty()) map["MUSIC_A"] = musicA
        if (csrf.isNotEmpty()) map["__csrf"] = csrf
        // 对照 @neteaseapireborn/api util/request.js processCookieObject 的必备字段
        map["__remember_me"] = "true"
        map["ntes_kaola_ad"] = "1"
        map["_ntes_nuid"] = ntesNuid
        map["_ntes_nnid"] = ntesNnid
        map["WNMCID"] = wnmcid
        map["WEVNSM"] = "1.0.0"
        map["osver"] = "Microsoft-Windows-10-Professional-build-19045-64bit"
        map["deviceId"] = deviceId
        map["os"] = "pc"
        map["channel"] = "netease"
        map["appver"] = "3.1.17.204416"
        map["NMTID"] = nmtidHeader
        // 登录/响应下发的其余 cookie 一并回传（不覆盖上面已计算的必备字段）
        try {
            val obj = org.json.JSONObject(extraCookies)
            for (k in obj.keys()) {
                if (!map.containsKey(k)) map[k] = obj.getString(k)
            }
        } catch (_: Exception) {}
        return map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    /** eapi 头部使用的 NMTID：优先服务端下发值，其次本地随机值 */
    val nmtidHeader: String
        get() {
            val extra = try { org.json.JSONObject(extraCookies) } catch (e: Exception) { null }
            val v = extra?.optString("NMTID").orEmpty()
            return v.ifEmpty { nmtid }
        }

    private fun newNmtid(): String {
        // 官方 NMTID 形如 00O + 19 位随机字符；本地先用该格式，服务端下发后会覆盖
        val chars = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789"
        val rnd = java.util.Random()
        val sb = StringBuilder("00O")
        repeat(19) { sb.append(chars[rnd.nextInt(chars.length)]) }
        return sb.toString()
    }

    private fun newWnmcid(): String {
        val letters = "abcdefghijklmnopqrstuvwxyz"
        val rnd = java.util.Random()
        val sb = StringBuilder(6)
        repeat(6) { sb.append(letters[rnd.nextInt(letters.length)]) }
        return "$sb.${System.currentTimeMillis()}.01.0"
    }
}
