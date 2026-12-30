package com.doudizhu.game.net

import com.doudizhu.game.model.Card
import com.doudizhu.game.model.createDeck
import org.json.JSONArray
import org.json.JSONObject

/**
 * 联机协议（JSON Lines over TCP，UDP 仅用于时延/丢包探测）
 *
 * 设计要点：
 * - 主机权威：发牌、叫分、出牌、结算全部由主机引擎裁决，客户端只做镜像与展示；
 * - TCP 承载全部游戏事件（可靠、有序），UDP 承载心跳探测（低开销测 RTT/丢包）；
 * - 客户端通过 TCP 的 welcome 消息获知 UDP 端口，完成“传输协商”；
 * - 所有消息一行一条 JSON，便于按行解析与断线重连后的日志回放。
 */
object Proto {

    const val VERSION = 1

    // ===== 消息类型 =====
    const val T_HELLO = "hello"
    const val T_CLAIM = "claim"
    const val T_AVATAR = "avatar"
    const val T_BID = "bid"
    const val T_PLAY = "play"
    const val T_PASS = "pass"
    const val T_BYE = "bye"
    const val T_HB = "hb"
    const val T_PING = "ping"
    const val T_PONG = "pong"

    const val T_WELCOME = "welcome"
    const val T_ROOM = "room"
    const val T_SEAT = "seat"
    const val T_START = "start"
    const val T_BIDDING_START = "biddingStart"
    const val T_BIDDING_DONE = "biddingDone"
    const val T_TURN = "turn"
    const val T_GAME_OVER = "gameOver"
    const val T_RESUME = "resume"
    const val T_RESUME_END = "resumeEnd"
    const val T_QUALITY = "quality"
    const val T_ERROR = "error"
    const val T_END = "end"

    // UDP
    const val U_HELLO = "uhello"
    const val U_PING = "uping"
    const val U_PONG = "upong"

    /** 54 张牌按 id 建索引，网络只传 id 列表 */
    private val deckById: Map<Int, Card> by lazy {
        createDeck().associateBy { it.id }
    }

    fun cardById(id: Int): Card? = deckById[id]

    fun encode(type: String, block: JSONObject.() -> Unit = {}): String {
        val o = JSONObject()
        o.put("t", type)
        o.block()
        return o.toString()
    }

    fun cardIds(cards: List<Card>): JSONArray {
        val arr = JSONArray()
        for (c in cards) arr.put(c.id)
        return arr
    }

    fun parseCards(arr: JSONArray?): List<Card> {
        if (arr == null) return emptyList()
        val out = ArrayList<Card>(arr.length())
        for (i in 0 until arr.length()) {
            val id = arr.optInt(i, -1)
            deckById[id]?.let { out.add(it) }
        }
        return out
    }

    fun parseCards(o: JSONObject, key: String): List<Card> = parseCards(o.optJSONArray(key))

    /** 全局座位默认名：0=房主，其余=玩家2/玩家3；无人时由 UI 显示为电脑A/B */
    fun defaultName(seat: Int): String = if (seat == 0) "房主" else "玩家${seat + 1}"

    /** 网络座位描述（按全局座位号序列化） */
    fun seatsJson(seats: List<SeatState>, includeAvatars: Boolean = true): JSONArray {
        val arr = JSONArray()
        for (s in seats.sortedBy { it.seat }) {
            val o = JSONObject()
            o.put("seat", s.seat)
            o.put("name", s.name)
            o.put("ai", s.isAI)
            o.put("claimed", s.claimed)
            o.put("connected", s.connected)
            if (includeAvatars && s.avatar != null) o.put("avatar", Base64Codec.encode(s.avatar!!))
            arr.put(o)
        }
        return arr
    }

    fun parseSeats(arr: JSONArray?): List<SeatState> {
        val out = ArrayList<SeatState>()
        if (arr == null) return out
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val seat = o.optInt("seat", i)
            val s = SeatState(seat)
            s.name = o.optString("name", defaultName(seat))
            s.isAI = o.optBoolean("ai", true)
            s.claimed = o.optBoolean("claimed", false)
            s.connected = o.optBoolean("connected", false)
            s.avatar = o.optString("avatar", "").takeIf { it.isNotEmpty() }?.let { Base64Codec.decode(it) }
            out.add(s)
        }
        return out.sortedBy { it.seat }
    }
}

/**
 * 房间座位状态（主机侧持有权威副本，客户端通过 room 消息同步）
 */
data class SeatState(
    val seat: Int,
    var name: String = Proto.defaultName(seat),
    var isAI: Boolean = seat != 0,
    var claimed: Boolean = seat == 0,
    var connected: Boolean = seat == 0,
    var avatar: ByteArray? = null
) {
    fun copyState(): SeatState =
        SeatState(seat, name, isAI, claimed, connected, avatar?.copyOf())
}

/** 网络质量（时延 ms / 丢包百分比），rtt<0 表示尚未测出 */
data class NetQuality(val rttMs: Int = -1, val lossPct: Int = 0)

/** 协议中的 Base64（避免依赖 android.util.Base64，便于纯 Kotlin 逻辑编译检查） */
object Base64Codec {
    private val table =
        "ABCDEFGHIJKLMNOPQRSTUVWXYZabcdefghijklmnopqrstuvwxyz0123456789+/".toCharArray()
    private val reverse = IntArray(128) { -1 }.also { r ->
        for (i in table.indices) r[table[i].code] = i
    }

    fun encode(data: ByteArray): String {
        if (data.isEmpty()) return ""
        val sb = StringBuilder((data.size + 2) / 3 * 4)
        var i = 0
        while (i < data.size) {
            val b0 = data[i].toInt() and 0xFF
            val b1 = if (i + 1 < data.size) data[i + 1].toInt() and 0xFF else -1
            val b2 = if (i + 2 < data.size) data[i + 2].toInt() and 0xFF else -1
            sb.append(table[b0 shr 2])
            sb.append(
                when {
                    b1 < 0 -> '='
                    else -> table[((b0 and 0x03) shl 4) or (b1 shr 4)]
                }
            )
            sb.append(
                when {
                    b1 < 0 -> '='
                    b2 < 0 -> '='
                    else -> table[((b1 and 0x0F) shl 2) or (b2 shr 6)]
                }
            )
            sb.append(
                when {
                    b2 < 0 -> '='
                    else -> table[b2 and 0x3F]
                }
            )
            i += 3
        }
        return sb.toString()
    }

    fun decode(text: String): ByteArray? {
        if (text.isEmpty()) return ByteArray(0)
        val clean = text.filter { it != '\n' && it != '\r' && it != ' ' }
        if (clean.length % 4 != 0) return null
        val out = java.io.ByteArrayOutputStream(clean.length / 4 * 3)
        var i = 0
        while (i < clean.length) {
            val c0 = charVal(clean[i])
            val c1 = charVal(clean[i + 1])
            val c2 = if (clean[i + 2] == '=') -2 else charVal(clean[i + 2])
            val c3 = if (clean[i + 3] == '=') -2 else charVal(clean[i + 3])
            if (c0 < 0 || c1 < 0 || c2 == -1 || c3 == -1) return null
            out.write((c0 shl 2) or (c1 shr 4))
            if (c2 >= 0) out.write(((c1 and 0x0F) shl 4) or (c2 shr 2))
            if (c3 >= 0) out.write(((c2 and 0x03) shl 6) or c3)
            i += 4
        }
        return out.toByteArray()
    }

    private fun charVal(c: Char): Int =
        if (c.code < 128) reverse[c.code] else -1
}
