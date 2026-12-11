package com.litemusic

import org.json.JSONArray
import org.json.JSONObject

data class Song(
    val id: Long,
    val name: String,
    val artists: String,
    val artistId: Long,       // 首位歌手 id（歌手主页入口）
    val artistList: List<Pair<Long, String>> = emptyList(),  // 全部歌手 (id, 名称)
    val album: String,
    val albumId: Long,
    val duration: Long,      // 毫秒
    val cover: String?,
    val fee: Int,            // 0免费 1VIP 2付费 3低音质免费
    val offline: Boolean,    // 已下架
) {
    val needVip: Boolean get() = fee == 1 || fee == 4
    val playable: Boolean get() = !offline
}

data class Playlist(
    val id: Long,
    val name: String,
    val cover: String?,
    val playCount: Long,
    val trackCount: Int,
    val subtitle: String? = null,
    var subscribed: Boolean = false,
    val albumCount: Int = 0,
    /** 本地封面资源；0 表示使用网络封面 */
    val localCover: Int = 0,
    /** 是否为本地历史记录歌单 */
    val history: Boolean = false,
    /** 创建者用户 id（用于区分自建/收藏歌单） */
    val creatorId: Long = 0L,
    /** 专辑类型（专辑 / 精选集 / EP/Single / EP / Single），由歌手专辑接口返回 */
    val albumType: String = "",
)

data class LyricLine(val time: Long, val text: String, val trans: String? = null, val roma: String? = null)

/** 听歌排行条目：歌曲 + 该时间范围内的播放次数 */
data class PlayRecordItem(val song: Song, val playCount: Int)

object Parser {
    fun song(o: JSONObject): Song {
        val ar = o.optJSONArray("ar") ?: o.optJSONArray("artists")
        var arNames = ""
        var arId = 0L
        val arList = ArrayList<Pair<Long, String>>()
        if (ar != null) {
            for (i in 0 until ar.length()) {
                if (i > 0) arNames += "/"
                val a = ar.optJSONObject(i)
                val aName = a?.optString("name") ?: ""
                val aId = a?.optLong("id") ?: 0L
                arNames += aName
                if (i == 0) arId = aId
                if (aId > 0 && aName.isNotEmpty()) arList.add(aId to aName)
            }
        }
        val al = o.optJSONObject("al") ?: o.optJSONObject("album")
        val priv = o.optJSONObject("privilege")
        val st = priv?.optInt("st", 0) ?: o.optInt("st", 0)
        return Song(
            id = o.optLong("id"),
            name = o.optString("name"),
            artists = arNames,
            artistId = arId,
            artistList = arList,
            album = al?.optString("name") ?: "",
            albumId = al?.optLong("id") ?: 0,
            duration = if (o.has("dt")) o.optLong("dt") else o.optLong("duration"),
            cover = al?.optString("picUrl")?.takeIf { it.isNotEmpty() },
            fee = priv?.optInt("fee", -1)?.takeIf { it >= 0 } ?: o.optInt("fee", 0),
            offline = st == -200 || st == -101,
        )
    }

    fun songs(arr: JSONArray?): List<Song> {
        if (arr == null) return emptyList()
        val out = ArrayList<Song>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val s = song(o)
            if (s.id > 0) out.add(s)
        }
        return out
    }

    /**
     * 解析播放会话快照里的歌曲（PlayerService.saveSession 写入的结构）。
     * 快照里 artists / album 是字符串、cover 在顶层，与接口的 ar/al 结构不同，
     * 直接走 [song] 会丢掉歌手与封面（表现为恢复播放后小组件/播放页没有封面）。
     */
    fun songSnapshot(o: JSONObject): Song {
        val list = ArrayList<Pair<Long, String>>()
        o.optJSONArray("artistList")?.let { arr ->
            for (i in 0 until arr.length()) {
                val pair = arr.optJSONArray(i) ?: continue
                val id = pair.optLong(0)
                val name = pair.optString(1)
                if (id > 0 && name.isNotEmpty()) list.add(id to name)
            }
        }
        return Song(
            id = o.optLong("id"),
            name = o.optString("name"),
            artists = o.optString("artists"),
            artistId = o.optLong("artistId"),
            artistList = list,
            album = o.optString("album"),
            albumId = o.optLong("albumId"),
            duration = o.optLong("duration"),
            cover = o.optString("cover").takeIf { it.isNotEmpty() },
            fee = o.optInt("fee"),
            offline = o.optBoolean("offline"),
        )
    }

    fun playlist(o: JSONObject): Playlist {
        return Playlist(
            id = o.optLong("id"),
            name = o.optString("name"),
            cover = o.optString("picUrl").takeIf { it.isNotEmpty() }
                ?: o.optString("coverImgUrl").takeIf { it.isNotEmpty() },
            playCount = o.optLong("playCount"),
            trackCount = o.optInt("trackCount", o.optInt("trackNumber", 0)),
            subscribed = o.optBoolean("subscribed", o.optBoolean("sub", false)),
            creatorId = o.optJSONObject("creator")?.optLong("userId", 0) ?: 0L,
        )
    }

    fun playlists(arr: JSONArray?): List<Playlist> {
        if (arr == null) return emptyList()
        val out = ArrayList<Playlist>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val p = playlist(o)
            if (p.id > 0 && p.name.isNotEmpty()) out.add(p)
        }
        return out
    }
}
