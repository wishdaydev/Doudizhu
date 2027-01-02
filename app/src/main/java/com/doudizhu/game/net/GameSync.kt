package com.doudizhu.game.net

import com.doudizhu.game.logic.GameEngine
import com.doudizhu.game.logic.RemoteSnapshot
import com.doudizhu.game.model.Card
import com.doudizhu.game.model.PlayerRole
import com.doudizhu.game.model.createDeck
import com.doudizhu.game.state.GamePhase
import org.json.JSONArray
import org.json.JSONObject

/** 大厅/对局中一个座位的展示信息 */
data class SeatView(
    val seat: Int,
    val name: String,
    val avatarB64: String = "",
    val isHuman: Boolean,
    val online: Boolean = true,
    val aiTakeover: Boolean = false,
    val isHost: Boolean = false
) {
    val isAI: Boolean get() = !isHuman
}

/** 单个座位的联机网络质量（每 2 秒刷新） */
data class SeatNetStat(
    val seat: Int,
    val rttMs: Int,
    val lossPct: Int,
    val valid: Boolean,
    val isAI: Boolean = false
)

/** 主机或客户端大厅的完整展示状态 */
data class LobbyState(
    val roomId: String = "",
    val seats: List<SeatView> = emptyList(),
    val selfSeat: Int = -1,
    val connected: Boolean = false,
    val started: Boolean = false,
    val ipv4: String = "",
    val ipv6: String = "",
    val port: Int = 0,
    val statusText: String = ""
)

/**
 * 联机协议 JSON 编解码。
 * 所有座位索引在主机端为 0=主机 / 1 / 2；客户端展示前会按 selfSeat 旋转为 0=自己。
 */
object GameSync {
    private val deckById: Map<Int, Card> = createDeck().associateBy { it.id }

    fun cardById(id: Int): Card? = deckById[id]

    fun encodeCards(cards: List<Card>): JSONArray {
        val arr = JSONArray()
        cards.forEach { arr.put(it.id) }
        return arr
    }

    fun decodeCards(arr: JSONArray?): List<Card> {
        if (arr == null) return emptyList()
        val result = ArrayList<Card>(arr.length())
        for (i in 0 until arr.length()) {
            val id = arr.optInt(i, -1)
            deckById[id]?.let { result.add(it) }
        }
        return result
    }

    /** 主机开局消息：包含三家手牌、底牌、首位叫分与座位信息 */
    fun buildGameStart(engine: GameEngine, roundId: Int): JSONObject {
        val root = JSONObject()
        root.put("t", "game_start")
        root.put("roundId", roundId)
        root.put("firstBidder", engine.getPendingFirstBidder())
        val hands = JSONObject()
        val players = JSONArray()
        for (i in 0..2) {
            val p = engine.players[i]
            hands.put(i.toString(), encodeCards(p.handCards.toList()))
            players.put(JSONObject().apply {
                put("seat", i)
                put("name", p.name)
                put("human", p.isHuman)
                put("offline", p.offline)
            })
        }
        root.put("hands", hands)
        root.put("bottom", encodeCards(engine.stateMachine.bottomCards.toList()))
        root.put("players", players)
        return root
    }

    /** 主机完整对局快照：用于客户端断线重连恢复（所有座位仍为主机视角索引） */
    fun buildSnapshot(engine: GameEngine, roundId: Int, winner: Int = -1, landlordWin: Boolean = false): JSONObject {
        val sm = engine.stateMachine
        val root = JSONObject()
        root.put("t", "snapshot")
        root.put("roundId", roundId)
        root.put("phase", sm.phase.name)
        // 发牌阶段 firstBidderIndex 仍为初始值 0，真正首位叫分在 engine.pendingFirstBidder 中
        root.put("firstBidder", if (sm.phase == GamePhase.DEALING) engine.getPendingFirstBidder() else sm.firstBidderIndex)
        root.put("currentPlayer", sm.currentPlayerIndex)
        root.put("currentMaxBid", sm.currentMaxBid)
        root.put("maxBidPlayerIndex", sm.maxBidPlayerIndex)
        root.put("bidRoundCount", sm.bidRoundCount)
        root.put("biddingEndedByThreeBid", sm.biddingEndedByThreeBid)
        val acted = JSONArray()
        sm.actedBidPlayers.forEach { acted.put(it) }
        root.put("actedBidPlayers", acted)
        root.put("landlordIndex", sm.landlordIndex)
        root.put("hasLandlord", sm.hasLandlord)
        root.put("currentBidScore", sm.currentBidScore)
        root.put("bombCount", sm.bombCount)
        root.put("landlordPlayCount", sm.landlordPlayCount)
        root.put("farmerPlayCount", sm.farmerPlayCount)
        root.put("bottom", encodeCards(sm.bottomCards.toList()))
        val lastGroup = sm.lastPlayedGroup
        if (lastGroup != null) {
            root.put("lastPlayed", JSONObject().apply {
                put("seat", sm.lastPlayedPlayerIndex)
                put("cards", encodeCards(lastGroup.cards))
            })
        }
        root.put("lastPlayedPlayerIndex", sm.lastPlayedPlayerIndex)
        root.put("passCount", sm.passCount)
        val hands = JSONObject()
        val players = JSONArray()
        val roles = JSONArray()
        val bids = JSONArray()
        for (i in 0..2) {
            val p = engine.players[i]
            hands.put(i.toString(), encodeCards(p.handCards.toList()))
            players.put(JSONObject().apply {
                put("seat", i)
                put("name", p.name)
                put("human", p.isHuman)
                put("offline", p.offline)
            })
            roles.put(p.role.name)
            bids.put(p.bidScore)
        }
        root.put("hands", hands)
        root.put("players", players)
        root.put("roles", roles)
        root.put("bidScores", bids)
        val history = JSONArray()
        sm.playHistory.forEach { (seat, cards) ->
            history.put(JSONObject().apply {
                put("seat", seat)
                put("cards", encodeCards(cards))
            })
        }
        root.put("playHistory", history)
        root.put("winner", winner)
        root.put("landlordWin", landlordWin)
        return root
    }

    /** 客户端解析快照：把主机座位索引旋转为本地视角（0=自己） */
    fun parseSnapshot(msg: JSONObject, selfSeat: Int): RemoteSnapshot {
        fun map(hostSeat: Int): Int {
            if (hostSeat !in 0..2) return hostSeat
            return (hostSeat - selfSeat + 3) % 3
        }
        val phase = try {
            GamePhase.valueOf(msg.optString("phase", GamePhase.MENU.name))
        } catch (_: Exception) {
            GamePhase.MENU
        }
        val handsMsg = msg.optJSONObject("hands")
        val hands = List(3) { view ->
            val host = (view + selfSeat) % 3
            decodeCards(handsMsg?.optJSONArray(host.toString()))
        }
        val playersArr = msg.optJSONArray("players")
        val names = arrayListOf("玩家1", "玩家2", "玩家3")
        val humans = arrayListOf(false, false, false)
        val offline = arrayListOf(false, false, false)
        if (playersArr != null) {
            for (i in 0 until playersArr.length()) {
                val o = playersArr.optJSONObject(i) ?: continue
                val host = o.optInt("seat", i)
                if (host in 0..2) {
                    val view = map(host)
                    names[view] = o.optString("name", names[view])
                    humans[view] = o.optBoolean("human", false)
                    offline[view] = o.optBoolean("offline", false)
                }
            }
        }
        val rolesArr = msg.optJSONArray("roles")
        val roles = List(3) { view ->
            val host = (view + selfSeat) % 3
            val name = rolesArr?.optString(host, PlayerRole.FARMER.name) ?: PlayerRole.FARMER.name
            try { PlayerRole.valueOf(name) } catch (_: Exception) { PlayerRole.FARMER }
        }
        val bidsArr = msg.optJSONArray("bidScores")
        val bids = List(3) { view ->
            val host = (view + selfSeat) % 3
            bidsArr?.optInt(host, 0) ?: 0
        }
        val acted = mutableListOf<Int>()
        msg.optJSONArray("actedBidPlayers")?.let { arr ->
            for (i in 0 until arr.length()) {
                val host = arr.optInt(i, -1)
                if (host in 0..2) acted.add(map(host))
            }
        }
        val history = mutableListOf<Pair<Int, List<Card>>>()
        msg.optJSONArray("playHistory")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val host = o.optInt("seat", -1)
                if (host in 0..2) history.add(map(host) to decodeCards(o.optJSONArray("cards")))
            }
        }
        val lastObj = msg.optJSONObject("lastPlayed")
        val lastCards = lastObj?.let { decodeCards(it.optJSONArray("cards")) }
        val lastSeatHost = lastObj?.optInt("seat", -1) ?: -1
        val landlordHost = msg.optInt("landlordIndex", -1)
        val maxBidHost = msg.optInt("maxBidPlayerIndex", -1)
        val winnerHost = msg.optInt("winner", -1)
        return RemoteSnapshot(
            phase = phase,
            firstBidder = map(msg.optInt("firstBidder", 0)),
            currentPlayer = map(msg.optInt("currentPlayer", 0)),
            currentMaxBid = msg.optInt("currentMaxBid", 0),
            maxBidPlayerIndex = map(maxBidHost),
            bidRoundCount = msg.optInt("bidRoundCount", 0),
            biddingEndedByThreeBid = msg.optBoolean("biddingEndedByThreeBid", false),
            actedBidPlayers = acted,
            landlordIndex = map(landlordHost),
            hasLandlord = msg.optBoolean("hasLandlord", false),
            currentBidScore = msg.optInt("currentBidScore", 0),
            bombCount = msg.optInt("bombCount", 0),
            landlordPlayCount = msg.optInt("landlordPlayCount", 0),
            farmerPlayCount = msg.optInt("farmerPlayCount", 0),
            bottomCards = decodeCards(msg.optJSONArray("bottom")),
            lastPlayedCards = if (lastCards != null && lastCards.isNotEmpty()) lastCards else null,
            lastPlayedSeat = map(lastSeatHost),
            passCount = msg.optInt("passCount", 0),
            playHistory = history,
            hands = hands,
            names = names,
            humans = humans,
            offline = offline,
            roles = roles,
            bidScores = bids,
            winner = map(winnerHost),
            landlordWin = msg.optBoolean("landlordWin", false)
        )
    }

    /** 解析房间广播里的座位与网络统计 */
    fun parseRoomMessage(msg: JSONObject, fallbackSelfSeat: Int, connected: Boolean): LobbyState {
        val seats = mutableListOf<SeatView>()
        msg.optJSONArray("seats")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                seats.add(
                    SeatView(
                        seat = o.optInt("seat", i),
                        name = o.optString("name", ""),
                        avatarB64 = o.optString("avatar", ""),
                        isHuman = o.optBoolean("human", false),
                        online = o.optBoolean("online", true),
                        aiTakeover = o.optBoolean("aiTakeover", false),
                        isHost = o.optBoolean("isHost", false)
                    )
                )
            }
        }
        seats.sortBy { it.seat }
        return LobbyState(
            roomId = msg.optString("roomId", ""),
            seats = seats,
            selfSeat = msg.optInt("selfSeat", fallbackSelfSeat),
            connected = connected,
            started = msg.optBoolean("started", false),
            ipv4 = msg.optString("ipv4", ""),
            ipv6 = msg.optString("ipv6", ""),
            port = msg.optInt("port", 0),
            statusText = msg.optString("status", "")
        )
    }

    fun parseNetStats(msg: JSONObject): List<SeatNetStat> {
        val result = mutableListOf<SeatNetStat>()
        msg.optJSONArray("stats")?.let { arr ->
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                result.add(
                    SeatNetStat(
                        seat = o.optInt("seat", i),
                        rttMs = o.optInt("rtt", -1),
                        lossPct = o.optInt("loss", 0),
                        valid = o.optBoolean("valid", false),
                        isAI = o.optBoolean("ai", false)
                    )
                )
            }
        }
        return result
    }

    fun encodeNetStats(stats: List<SeatNetStat>): JSONArray {
        val arr = JSONArray()
        stats.forEach { s ->
            arr.put(JSONObject().apply {
                put("seat", s.seat)
                put("rtt", s.rttMs)
                put("loss", s.lossPct)
                put("valid", s.valid)
                put("ai", s.isAI)
            })
        }
        return arr
    }
}
