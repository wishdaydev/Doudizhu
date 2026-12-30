package com.doudizhu.game.net

import com.doudizhu.game.logic.GameEngine
import com.doudizhu.game.logic.OnlineAuthoritySink
import com.doudizhu.game.logic.OnlineRole
import com.doudizhu.game.model.Card
import com.doudizhu.game.model.CardGroup
import com.doudizhu.game.model.Difficulty
import com.doudizhu.game.state.GamePhase
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * 联机主机（权威端）：
 * - TCP 服务器承载全部游戏事件与私有手牌下发；
 * - UDP 服务器用于时延/丢包探测（与 TCP 同端口优先，失败则独立端口，并在 welcome 中协商给客户端）；
 * - 断线检测：客户端 2s 心跳，7s 未收到即判定掉线 → 本局内 AI 大师算法临时接管；
 * - 重连：客户端携带 token 重连，主机回放本局事件日志，玩家可重新接手。
 */
class OnlineHost(
    private val engine: GameEngine,
    private val post: (() -> Unit) -> Unit,
    private val listener: Listener,
    private val thinkMsProvider: () -> Long
) : OnlineAuthoritySink {

    interface Listener {
        /** 房间座位/连接状态变化（主线程） */
        fun onRoomChanged()
        /** 主机本地展示的某座位网络质量（主线程；seat 为全局座位号） */
        fun onSeatQuality(seat: Int, quality: NetQuality)
        /** 提示文案（主线程） */
        fun onError(message: String)
    }

    private val seatArr = Array(3) { SeatState(seat = it) }
    private val sessions = CopyOnWriteArrayList<ClientSession>()
    private val sessionSeq = AtomicInteger(1)

    /** 事件日志：本局所有公开事件（JSON 行），用于断线重连回放 */
    private val eventLog = ArrayList<String>()

    private var serverSocket: ServerSocket? = null
    private var udpSocket: DatagramSocket? = null
    private var acceptThread: Thread? = null
    private var udpThread: Thread? = null
    private var scheduler: ScheduledExecutorService? = null

    @Volatile
    var running: Boolean = false
        private set

    @Volatile
    var tcpPort: Int = -1
        private set

    @Volatile
    var udpPort: Int = -1
        private set

    @Volatile
    var ipv4Address: String = ""
        private set

    @Volatile
    var ipv6Address: String = ""
        private set

    /** 本局是否正在进行（含结算展示期） */
    @Volatile
    var gameActive: Boolean = false
        private set

    private var lastQualityAt = 0L

    init {
        seatArr[0].apply {
            name = Proto.defaultName(0)
            isAI = false
            claimed = true
            connected = true
        }
    }

    /** 当前房间快照（主线程使用） */
    fun seatsSnapshot(): List<SeatState> = seatArr.map { it.copyState() }

    /** 开房：绑定 TCP/UDP 端口并启动监听 */
    fun start(hostName: String): Boolean {
        if (running) return true
        seatArr[0].name = hostName.ifBlank { Proto.defaultName(0) }
        return try {
            val ss = ServerSocket(0)
            serverSocket = ss
            tcpPort = ss.localPort
            // UDP 优先复用 TCP 端口（便于用户只记一个端口），失败则改用随机端口
            val udp = try {
                DatagramSocket(tcpPort)
            } catch (_: Exception) {
                DatagramSocket(0)
            }
            udpSocket = udp
            udpPort = udp.localPort
            enumerateAddresses()
            running = true

            acceptThread = thread(name = "online-host-accept", isDaemon = true) { acceptLoop() }
            udpThread = thread(name = "online-host-udp", isDaemon = true) {
                udpReceiveLoop(udp)
            }
            scheduler = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "online-host-tick").apply { isDaemon = true }
            }.also {
                it.scheduleAtFixedRate({ safeTick() }, 1, 1, TimeUnit.SECONDS)
            }
            broadcastRoom()
            listener.onRoomChanged()
            true
        } catch (e: Exception) {
            running = false
            closeAll()
            listener.onError("创建房间失败：${e.message ?: "端口不可用"}")
            false
        }
    }

    /** 关房：通知所有客户端并释放端口 */
    fun stop() {
        if (!running) return
        running = false
        try {
            sessions.forEach {
                it.send(Proto.encode(Proto.T_END) { put("reason", "房主已解散房间") })
                it.close()
            }
        } catch (_: Exception) {
        }
        sessions.clear()
        closeAll()
        scheduler?.shutdownNow()
        scheduler = null
        gameActive = false
        eventLog.clear()
        if (engine.onlineRole == OnlineRole.HOST) {
            engine.onlineSink = null
        }
    }

    private fun closeAll() {
        try {
            serverSocket?.close()
        } catch (_: Exception) {
        }
        serverSocket = null
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null
        acceptThread = null
        udpThread = null
    }

    /** 读取本机可分享的 IPv4 / IPv6 地址（IPv6 跳过链路本地，优先全局地址） */
    private fun enumerateAddresses() {
        var v4 = ""
        var v6Global = ""
        var v6Any = ""
        try {
            val nifs = NetworkInterface.getNetworkInterfaces() ?: return
            for (nif in nifs) {
                if (!nif.isUp || nif.isLoopback) continue
                for (addr in nif.inetAddresses) {
                    if (addr.isLoopbackAddress || addr.isAnyLocalAddress) continue
                    if (addr is Inet4Address) {
                        if (v4.isEmpty()) v4 = addr.hostAddress ?: ""
                    } else if (addr is Inet6Address) {
                        val text = (addr.hostAddress ?: "").substringBefore('%')
                        if (text.isEmpty() || addr.isLinkLocalAddress) continue
                        if (v6Any.isEmpty()) v6Any = text
                        val first = text.firstOrNull()?.lowercaseChar()
                        if (v6Global.isEmpty() && (first == '2' || first == '3')) v6Global = text
                    }
                }
            }
        } catch (_: Exception) {
        }
        ipv4Address = v4
        ipv6Address = if (v6Global.isNotEmpty()) v6Global else v6Any
    }

    /** 主机本地头像（开房者自己座位的头像） */
    fun setHostAvatar(bytes: ByteArray?) {
        seatArr[0].avatar = bytes
        broadcastRoom()
        listener.onRoomChanged()
    }

    /** 设置主机昵称 */
    fun setHostName(name: String) {
        seatArr[0].name = name.ifBlank { Proto.defaultName(0) }
        broadcastRoom()
    }

    /**
     * 开局：至少要有 1 名已连接的玩家（加主机共 2 人），空座由大师 AI 补齐。
     * 配置引擎后由引擎发牌，随后通过 onGameDealt 下发各自手牌。
     */
    fun startGame(): Boolean {
        if (!running) {
            listener.onError("房间未启动")
            return false
        }
        val joined = sessions.count { it.alive && it.seat in 1..2 }
        if (joined < 1) {
            listener.onError("至少需要 1 名玩家加入后才能开局")
            return false
        }
        gameActive = true
        eventLog.clear()

        engine.onlineRole = OnlineRole.HOST
        engine.mySeat = 0
        engine.onlineSink = this
        engine.masterDeadlineMs = thinkMsProvider()

        for (seat in 0..2) {
            val st = seatArr[seat]
            if (!st.claimed) {
                // 空座由 AI 补齐：统一使用电脑A/电脑B 名称（房间与对局展示一致）
                st.name = if (seat == 1) "电脑A" else "电脑B"
                st.isAI = true
                st.connected = false
            }
            val p = engine.players[seat]
            p.name = st.name
            p.isHuman = st.claimed
            p.connected = st.connected
            p.aiControlled = !st.claimed || !st.connected
            p.difficulty = if (p.aiControlled) Difficulty.MASTER else Difficulty.NORMAL
        }
        engine.startNewGame()
        return true
    }

    /** 本局结束、返回房间：允许重新占座与再次开局 */
    fun returnToRoom() {
        gameActive = false
        eventLog.clear()
        broadcastRoom()
        listener.onRoomChanged()
    }

    // ==================== OnlineAuthoritySink（主机引擎事件 → 广播） ====================

    override fun onGameDealt(
        hands: List<List<Card>>, bottom: List<Card>, firstBidder: Int, thinkMs: Long
    ) {
        eventLog.clear()
        val seats = Proto.seatsJson(seatArr.toList())
        for (s in sessions) {
            val seat = s.seat
            if (!s.alive || seat !in 0..2) continue
            val msg = Proto.encode(Proto.T_START) {
                put("mySeat", seat)
                put("seats", seats)
                put("hand", Proto.cardIds(hands.getOrElse(seat) { emptyList() }))
                val counts = JSONArray()
                for (h in hands) counts.put(h.size)
                put("counts", counts)
                put("bottom", Proto.cardIds(bottom))
                put("first", firstBidder)
                put("thinkMs", thinkMs)
            }
            s.send(msg)
        }
        broadcastRoom()
    }

    override fun onBiddingStart(seat: Int) {
        broadcastEvent(Proto.encode(Proto.T_BIDDING_START) { put("seat", seat) })
    }

    override fun onBidApplied(seat: Int, score: Int) {
        broadcastEvent(Proto.encode(Proto.T_BID) { put("seat", seat); put("score", score) })
    }

    override fun onBiddingDone(landlordSeat: Int, bottom: List<Card>) {
        broadcastEvent(Proto.encode(Proto.T_BIDDING_DONE) {
            put("seat", landlordSeat)
            put("bottom", Proto.cardIds(bottom))
        })
    }

    override fun onTurn(seat: Int) {
        broadcastEvent(Proto.encode(Proto.T_TURN) { put("seat", seat) })
    }

    override fun onPlayApplied(seat: Int, cards: List<Card>, group: CardGroup) {
        broadcastEvent(Proto.encode(Proto.T_PLAY) {
            put("seat", seat)
            put("cards", Proto.cardIds(cards))
        })
    }

    override fun onPassApplied(seat: Int) {
        broadcastEvent(Proto.encode(Proto.T_PASS) { put("seat", seat) })
    }

    override fun onGameOver(winnerSeat: Int, landlordWin: Boolean, hands: List<List<Card>>) {
        val all = JSONArray()
        for (h in hands) all.put(Proto.cardIds(h))
        broadcastEvent(Proto.encode(Proto.T_GAME_OVER) {
            put("winner", winnerSeat)
            put("landlordWin", landlordWin)
            put("hands", all)
        })
    }

    private fun broadcastEvent(json: String) {
        eventLog.add(json)
        for (s in sessions) {
            if (s.seat in 0..2) s.send(json)
        }
    }

    // ==================== 网络循环 ====================

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                serverSocket?.accept() ?: break
            } catch (_: Exception) {
                break
            }
            try {
                socket.tcpNoDelay = true
            } catch (_: Exception) {
            }
            val session = ClientSession(socket)
            sessions.add(session)
            thread(name = "online-host-read", isDaemon = true) { session.readLoop() }
        }
    }

    private fun udpReceiveLoop(socket: DatagramSocket) {
        val buf = ByteArray(2048)
        while (running) {
            val packet = DatagramPacket(buf, buf.size)
            try {
                socket.receive(packet)
            } catch (_: Exception) {
                break
            }
            val text = try {
                String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
            } catch (_: Exception) {
                continue
            }
            val obj = try {
                JSONObject(text)
            } catch (_: Exception) {
                continue
            }
            val token = obj.optString("token", "")
            val session = sessions.firstOrNull { it.token == token } ?: continue
            when (obj.optString("t")) {
                Proto.U_HELLO -> {
                    session.udpAddress = packet.address
                    session.udpPort = packet.port
                }
                Proto.U_PONG -> {
                    session.meter.onPong(obj.optInt("seq", -1))
                }
                Proto.U_PING -> {
                    // 客户端 → 主机的探测：原地址回包（客户端据此计算时延/丢包）
                    val reply = Proto.encode(Proto.U_PONG) {
                        put("token", session.token)
                        put("seq", obj.optInt("seq", -1))
                    }.toByteArray(Charsets.UTF_8)
                    try {
                        socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                    } catch (_: Exception) {
                    }
                }
            }
        }
    }

    private fun safeTick() {
        if (!running) return
        post {
            if (!running) return@post
            val now = System.currentTimeMillis()
            var seatChanged = false
            for (s in sessions.toList()) {
                if (s.alive && now - s.lastSeen > 7000L) {
                    // 心跳超时：判定掉线
                    s.markDead()
                    onSessionOffline(s)
                    seatChanged = true
                }
                if (!s.alive && s.seat in 0..2 && !gameActive &&
                    s.offlineAt > 0 && now - s.offlineAt > 30_000L
                ) {
                    // 大厅内离线超过 30s：释放座位
                    releaseSessionSeat(s)
                    seatChanged = true
                }
                if (!s.alive && s.seat < 0 && s.offlineAt > 0 && now - s.offlineAt > 60_000L) {
                    sessions.remove(s)
                }
            }
            // 探测：UDP 优先（1s），TCP 兜底测速（2s）
            for (s in sessions) {
                if (!s.alive || s.seat !in 0..2) continue
                s.meter.checkTimeout()
                if (s.udpAddress != null && now - s.lastUdpProbeAt >= 1000L) {
                    sendUdpProbe(s)
                }
                if (now - s.lastTcpPingAt >= 2000L) {
                    s.lastTcpPingAt = now
                    s.lastTcpPingSentAt = now
                    s.tcpPingPending = true
                    s.send(Proto.encode(Proto.T_PING) { put("ts", now) })
                }
            }
            if (now - lastQualityAt >= 2000L) {
                lastQualityAt = now
                broadcastQuality()
            }
            if (seatChanged) {
                broadcastRoom()
                listener.onRoomChanged()
            }
        }
    }

    private fun sendUdpProbe(s: ClientSession) {
        val addr = s.udpAddress ?: return
        val udp = udpSocket ?: return
        val seq = s.meter.nextProbe()
        s.lastUdpProbeAt = System.currentTimeMillis()
        val bytes = Proto.encode(Proto.U_PING) {
            put("token", s.token)
            put("seq", seq)
        }.toByteArray(Charsets.UTF_8)
        try {
            udp.send(DatagramPacket(bytes, bytes.size, addr, s.udpPort))
        } catch (_: Exception) {
        }
    }

    private fun broadcastQuality() {
        val arr = JSONArray()
        for (seat in 0..2) {
            val pair = JSONArray()
            if (seat == 0) {
                pair.put(0)
                pair.put(0)
            } else {
                val s = sessions.firstOrNull { it.seat == seat && it.alive }
                if (s != null) {
                    // UDP 从未通（如被防火墙拦截）时不把 UDP 探测失败算作丢包，
                    // 仅用 TCP 兜底时延展示，避免误报 100% 丢包
                    pair.put(s.meter.rttMs)
                    pair.put(if (s.meter.udpAlive) s.meter.lossPct else 0)
                } else {
                    pair.put(-1)
                    pair.put(-1)
                }
            }
            arr.put(pair)
            val s = if (seat == 0) null else sessions.firstOrNull { it.seat == seat && it.alive }
            listener.onSeatQuality(
                seat,
                when {
                    seat == 0 -> NetQuality(0, 0)
                    s == null -> NetQuality(-1, -1)
                    else -> NetQuality(s.meter.rttMs, if (s.meter.udpAlive) s.meter.lossPct else 0)
                }
            )
        }
        val msg = Proto.encode(Proto.T_QUALITY) { put("seats", arr) }
        for (s in sessions) {
            if (s.seat in 0..2) s.send(msg)
        }
    }

    private fun broadcastRoom() {
        if (!running) return
        val room = JSONObject()
        room.put("hostSeat", 0)
        room.put("inGame", gameActive)
        room.put("seats", Proto.seatsJson(seatArr.toList()))
        val msg = Proto.encode(Proto.T_ROOM) { put("room", room) }
        for (s in sessions) {
            if (s.alive) s.send(msg)
        }
    }

    // ==================== 消息处理 ====================

    private fun handleMessage(s: ClientSession, o: JSONObject) {
        if (!running) return
        when (o.optString("t")) {
            Proto.T_HELLO -> handleHello(s, o)
            Proto.T_CLAIM -> handleClaim(s, o)
            Proto.T_AVATAR -> handleAvatar(s, o)
            Proto.T_BID -> {
                val seat = s.seat
                if (seat in 0..2 && !engine.submitRemoteBid(seat, o.optInt("score", 0))) {
                    s.send(errorMsg("叫分未被接受"))
                }
            }
            Proto.T_PLAY -> {
                val seat = s.seat
                val ids = intList(o.optJSONArray("cards"))
                if (seat !in 0..2 || !engine.submitRemotePlay(seat, ids)) {
                    s.send(errorMsg("出牌无效"))
                }
            }
            Proto.T_PASS -> {
                val seat = s.seat
                if (seat !in 0..2 || !engine.submitRemotePass(seat)) {
                    s.send(errorMsg("当前不能不出"))
                }
            }
            Proto.T_PING -> {
                s.send(Proto.encode(Proto.T_PONG) { put("ts", o.optLong("ts", 0L)) })
            }
            Proto.T_PONG -> {
                if (s.tcpPingPending) {
                    s.tcpPingPending = false
                    val rtt = (System.currentTimeMillis() - s.lastTcpPingSentAt).toInt()
                    if (rtt in 1..9999) s.meter.onTcpRtt(rtt)
                }
            }
            Proto.T_BYE -> {
                s.send(Proto.encode(Proto.T_END) { put("reason", "已断开连接") })
                s.close()
                s.offlineAt = System.currentTimeMillis()
                if (!gameActive) {
                    // 大厅内主动断开：立即释放座位，方便其他玩家加入
                    releaseSessionSeat(s)
                } else {
                    // 本局内主动断开：保留座位并交给 AI 托管，等待其重连接手
                    onSessionOffline(s)
                }
                broadcastRoom()
                listener.onRoomChanged()
            }
        }
    }

    private fun handleHello(s: ClientSession, o: JSONObject) {
        if (o.optInt("v", 0) != Proto.VERSION) {
            s.send(errorMsg("版本不一致，请使用同一版本游戏"))
            s.close()
            return
        }
        s.lastSeen = System.currentTimeMillis()
        val token = o.optString("token", "")
        val name = o.optString("name", "").take(12)
        val avatar = o.optString("avatar", "").takeIf { it.isNotEmpty() }?.let { Base64Codec.decode(it) }

        if (token.isNotEmpty()) {
            // 重连：复用旧会话的座位
            val old = sessions.firstOrNull { it !== s && it.token == token }
            if (old != null) {
                s.seat = old.seat
                s.name = old.name
                s.avatar = old.avatar
                old.close()
                sessions.remove(old)
            }
        }
        // 若该座位已被其他在线玩家占用（例如离线超时后被别人占座），本次重连不再恢复该座位
        if (s.seat in 1..2 &&
            sessions.any { it !== s && it.alive && it.seat == s.seat }
        ) {
            s.seat = -1
        }
        if (name.isNotEmpty()) s.name = name
        if (avatar != null) s.avatar = avatar
        if (s.seat in 1..2) {
            val st = seatArr[s.seat]
            st.claimed = true
            st.isAI = false
            st.connected = true
            if (s.name.isNotEmpty()) st.name = s.name
            st.avatar = s.avatar
            if (engine.onlineRole == OnlineRole.HOST) engine.setSeatControl(s.seat, false)
        }
        sendWelcome(s)
        broadcastRoom()
        listener.onRoomChanged()
        if (s.seat in 1..2 && gameActive && resumable()) sendResume(s)
    }

    private fun resumable(): Boolean {
        if (engine.onlineRole != OnlineRole.HOST) return false
        val phase = engine.stateMachine.phase
        return phase == GamePhase.DEALING || phase == GamePhase.BIDDING || phase == GamePhase.PLAYING
    }

    private fun sendWelcome(s: ClientSession) {
        val room = JSONObject()
        room.put("hostSeat", 0)
        room.put("inGame", gameActive)
        room.put("seats", Proto.seatsJson(seatArr.toList()))
        s.send(
            Proto.encode(Proto.T_WELCOME) {
                put("playerId", s.playerId)
                put("token", s.token)
                put("seat", s.seat)
                put("udpPort", udpPort)
                put("room", room)
            }
        )
    }

    /** 重连恢复：下发私有手牌 + 当前公开状态，然后回放本局全部事件 */
    private fun sendResume(s: ClientSession) {
        val seat = s.seat
        if (seat !in 0..2) return
        val sm = engine.stateMachine
        val counts = JSONArray()
        engine.players.forEach { counts.put(it.cardCount) }
        val resume = Proto.encode(Proto.T_RESUME) {
            put("mySeat", seat)
            put("seats", Proto.seatsJson(seatArr.toList()))
            put("hand", Proto.cardIds(engine.players[seat].handCards.toList()))
            put("counts", counts)
            put("bottom", Proto.cardIds(sm.bottomCards.toList()))
            put("first", engine.onlineFirstBidder)
            put("thinkMs", engine.masterDeadlineMs)
        }
        s.send(resume)
        for (evt in eventLog) s.send(evt)
        s.send(Proto.encode(Proto.T_RESUME_END))
    }

    private fun handleClaim(s: ClientSession, o: JSONObject) {
        if (gameActive) {
            s.send(errorMsg("游戏进行中不能更换座位"))
            return
        }
        val seat = o.optInt("seat", -1)
        if (seat !in 1..2) return
        s.lastSeen = System.currentTimeMillis()
        if (s.seat == seat) {
            // 再点一次：退出该座位
            releaseSessionSeat(s)
            broadcastRoom()
            listener.onRoomChanged()
            return
        }
        val owner = sessions.firstOrNull { it !== s && it.alive && it.seat == seat }
        if (owner != null) {
            s.send(errorMsg("该座位已被其他玩家占用"))
            return
        }
        // 原玩家短暂离线（等待重连）期间保留座位，避免刚断线就被抢座
        val offlineOwner = sessions.firstOrNull { it !== s && !it.alive && it.seat == seat }
        if (offlineOwner != null) {
            s.send(errorMsg("该座位玩家暂时离线，请稍候"))
            return
        }
        if (s.seat in 1..2) {
            val old = seatArr[s.seat]
            if (old.claimed) {
                old.claimed = false
                old.isAI = true
                old.connected = false
                old.avatar = null
                old.name = Proto.defaultName(s.seat)
            }
        }
        s.seat = seat
        val st = seatArr[seat]
        st.claimed = true
        st.isAI = false
        st.connected = true
        st.name = s.name.ifEmpty { Proto.defaultName(seat) }
        st.avatar = s.avatar
        s.send(Proto.encode(Proto.T_SEAT) { put("seat", seat) })
        broadcastRoom()
        listener.onRoomChanged()
    }

    private fun releaseSessionSeat(s: ClientSession) {
        val seat = s.seat
        s.seat = -1
        if (seat in 1..2) {
            val owner = sessions.firstOrNull { it !== s && it.alive && it.seat == seat }
            if (owner == null) {
                val st = seatArr[seat]
                st.claimed = false
                st.isAI = true
                st.connected = false
                st.avatar = null
                st.name = Proto.defaultName(seat)
            }
        }
        s.send(Proto.encode(Proto.T_SEAT) { put("seat", -1) })
    }

    private fun handleAvatar(s: ClientSession, o: JSONObject) {
        val bytes = o.optString("data", "").takeIf { it.isNotEmpty() }?.let { Base64Codec.decode(it) }
            ?: return
        s.avatar = bytes
        if (s.seat in 0..2) {
            seatArr[s.seat].avatar = bytes
            if (s.seat == 0) seatArr[0].avatar = bytes
        }
        broadcastRoom()
        listener.onRoomChanged()
    }

    private fun onSessionOffline(s: ClientSession) {
        s.close()
        if (s.offlineAt == 0L) s.offlineAt = System.currentTimeMillis()
        val seat = s.seat
        if (seat in 1..2) {
            val st = seatArr[seat]
            st.connected = false
            if (gameActive && (engine.stateMachine.phase == GamePhase.BIDDING ||
                        engine.stateMachine.phase == GamePhase.PLAYING)
            ) {
                // 本局内：AI 临时接管，保留座位等待重连
                engine.setSeatControl(seat, true)
            }
        }
    }

    private fun errorMsg(msg: String): String = Proto.encode(Proto.T_ERROR) { put("msg", msg) }

    private fun intList(arr: JSONArray?): List<Int> {
        if (arr == null) return emptyList()
        val out = ArrayList<Int>(arr.length())
        for (i in 0 until arr.length()) out.add(arr.optInt(i, -1))
        return out
    }

    // ==================== 客户端会话 ====================

    private inner class ClientSession(private val socket: Socket) {
        val playerId: Int = sessionSeq.getAndIncrement()
        val token: String = UUID.randomUUID().toString()
        private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        private val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        val meter = LatencyMeter()

        @Volatile var seat: Int = -1
        @Volatile var alive: Boolean = true
        @Volatile var lastSeen: Long = System.currentTimeMillis()
        @Volatile var offlineAt: Long = 0L
        @Volatile var udpAddress: InetAddress? = null
        @Volatile var udpPort: Int = -1
        @Volatile var lastUdpProbeAt: Long = 0L
        @Volatile var lastTcpPingAt: Long = 0L
        @Volatile var lastTcpPingSentAt: Long = 0L
        @Volatile var tcpPingPending: Boolean = false
        @Volatile var name: String = ""
        @Volatile var avatar: ByteArray? = null

        fun send(json: String): Boolean {
            if (!alive) return false
            return try {
                synchronized(this) {
                    writer.write(json)
                    writer.write("\n")
                    writer.flush()
                }
                true
            } catch (_: Exception) {
                alive = false
                false
            }
        }

        fun readLoop() {
            try {
                while (alive) {
                    val line = reader.readLine() ?: break
                    lastSeen = System.currentTimeMillis()
                    val obj = try {
                        JSONObject(line)
                    } catch (_: Exception) {
                        continue
                    }
                    post { handleMessage(this, obj) }
                }
            } catch (_: Exception) {
            }
            post {
                if (alive) {
                    onSessionOffline(this)
                    broadcastRoom()
                    listener.onRoomChanged()
                }
            }
        }

        fun close() {
            alive = false
            try {
                socket.close()
            } catch (_: Exception) {
            }
        }

        fun markDead() {
            alive = false
        }
    }
}
