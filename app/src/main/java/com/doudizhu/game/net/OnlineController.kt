package com.doudizhu.game.net

import android.os.Handler
import android.os.Looper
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
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.net.SocketAddress
import java.net.SocketTimeoutException
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 联机网络控制器（主机 + 客户端共用）：
 * - TCP：房间大厅协议 + 权威对局事件同步（换行分隔 JSON，可靠有序）；
 * - UDP：双向 PING/PONG，每 500ms 探针、每 2s 汇总一次时延/丢包（低开销实时网络质量）；
 * - 主机检测 10s 无心跳/无消息判定掉线并通知上层由大师 AI 临时接管；
 * - 客户端对局中掉线自动携带 roomId+seat+token 重连，主机下发完整快照恢复。
 */
class OnlineController(context: android.content.Context) {

    interface Listener {
        fun onLobbyChanged(state: LobbyState)
        fun onNetStatsChanged(stats: List<SeatNetStat>)
        fun onConnectionChanged(connected: Boolean, message: String)
        fun onHostClientAction(seat: Int, msg: JSONObject)
        fun onClientGameEvent(type: String, msg: JSONObject)
        fun onSeatTimeout(seat: Int)
        /** 玩家主动离开/退出房间（对局中由 AI 接管至本局结束） */
        fun onSeatLeft(seat: Int) {}
        fun onSeatRejoined(seat: Int)
        fun onRoomClosed(reason: String)
        fun onError(message: String)
    }

    enum class Role { NONE, HOST, CLIENT }

    var listener: Listener? = null

    var role: Role = Role.NONE
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val writeExecutor = Executors.newSingleThreadExecutor()
    private val ioExecutor = Executors.newCachedThreadPool()

    @Volatile private var sessionGen = 0

    // ============ 主机端状态 ============
    private var serverSocket: ServerSocket? = null
    private var hostUdpSocket: DatagramSocket? = null
    private val hostSeats = Array(3) { i ->
        SeatData(i, if (i == 0) "主机" else if (i == 1) "电脑A" else "电脑B", "", i == 0, i == 0)
    }
    private val connections = java.util.concurrent.CopyOnWriteArrayList<ClientConn>()
    @Volatile private var hostPort = 0
    @Volatile private var hostIpv4 = ""
    @Volatile private var hostIpv6 = ""
    @Volatile private var hostRoomId = ""
    @Volatile private var hostStarted = false
    @Volatile private var hostNetStats: List<SeatNetStat> = listOf(
        SeatNetStat(0, 0, 0, true, false),
        SeatNetStat(1, -1, 100, false, true),
        SeatNetStat(2, -1, 100, false, true)
    )

    // ============ 客户端状态 ============
    @Volatile private var clientConn: ClientConn? = null
    @Volatile private var clientUdpSocket: DatagramSocket? = null
    @Volatile private var clientHost = ""
    @Volatile private var clientPort = 0
    @Volatile private var clientRoomId = ""
    @Volatile private var clientSeat = -1
    @Volatile private var clientToken = ""
    @Volatile private var clientConnected = false
    @Volatile private var clientInGame = false
    @Volatile private var clientIntentionalClose = false
    @Volatile private var clientLobby: LobbyState = LobbyState()
    @Volatile private var clientUdpRunning = false
    @Volatile private var clientUdpGen = -1
    @Volatile private var clientPingerRunning = false
    @Volatile private var clientLocalName = ""
    @Volatile private var clientLocalAvatar = ""
    private val reconnecting = AtomicBoolean(false)
    @Volatile private var clientWriteConn: ClientConn? = null

    private class SeatData(
        val seat: Int,
        var name: String,
        var avatar: String,
        var isHuman: Boolean,
        val isHost: Boolean
    ) {
        var token: String = ""
        var conn: ClientConn? = null
        var offline: Boolean = false
        var lastSeen: Long = 0L
        var udpAddr: SocketAddress? = null
        var statSent: Int = 0
        var statRecv: Int = 0
        var statRttSum: Long = 0L
        var statRttCount: Int = 0
        var lastStat: SeatNetStat = SeatNetStat(seat, -1, 100, false, !isHuman)
        val pendingPings = HashMap<Int, Long>()
        var pingSeq: Int = 0
    }

    private inner class ClientConn(val socket: Socket) {
        private val reader = BufferedReader(InputStreamReader(socket.getInputStream(), Charsets.UTF_8))
        private val writer = BufferedWriter(OutputStreamWriter(socket.getOutputStream(), Charsets.UTF_8))
        private val writeLock = Any()

        @Volatile var closed = false
        var handshaked = false
        var name: String = ""
        var avatar: String = ""
        var seat: Int = -1
        var token: String = ""
        var lastSeen: Long = System.currentTimeMillis()

        fun sendString(line: String) {
            if (closed) return
            writeExecutor.execute {
                synchronized(writeLock) {
                    if (closed) return@synchronized
                    try {
                        writer.write(line)
                        writer.newLine()
                        writer.flush()
                    } catch (_: Throwable) {
                        close()
                    }
                }
            }
        }

        fun send(obj: JSONObject) = sendString(obj.toString())

        /** 同步写出并刷新（用于关闭房间等需要确保送达的最后一条消息） */
        fun sendNow(obj: JSONObject) {
            if (closed) return
            synchronized(writeLock) {
                if (closed) return
                try {
                    writer.write(obj.toString())
                    writer.newLine()
                    writer.flush()
                } catch (_: Throwable) {}
            }
        }

        fun readLoop() {
            try {
                while (!closed) {
                    val line = reader.readLine() ?: break
                    if (line.isBlank()) continue
                    val msg = try { JSONObject(line) } catch (_: Throwable) { continue }
                    lastSeen = System.currentTimeMillis()
                    if (role == Role.HOST) onHostMessage(this, msg) else onClientMessage(this, msg)
                }
            } catch (_: Throwable) {
            } finally {
                close()
                if (role == Role.HOST) onHostConnClosed(this) else onClientConnClosed(this)
            }
        }

        fun close() {
            if (closed) return
            closed = true
            try { socket.close() } catch (_: Throwable) {}
        }
    }

    // =====================================================================
    // 生命周期
    // =====================================================================

    fun shutdown() {
        sessionGen++
        stopHostInternal()
        stopClientInternal()
        role = Role.NONE
    }

    private fun post(block: () -> Unit) {
        mainHandler.post(block)
    }

    private fun notifyLobby(state: LobbyState) {
        post { listener?.onLobbyChanged(state) }
    }

    private fun notifyStats(stats: List<SeatNetStat>) {
        post { listener?.onNetStatsChanged(stats) }
    }

    private fun notifyError(msg: String) {
        post { listener?.onError(msg) }
    }

    // =====================================================================
    // 主机端
    // =====================================================================

    fun startHost(selfName: String, selfAvatarB64: String) {
        shutdown()
        val gen = ++sessionGen
        role = Role.HOST
        hostRoomId = UUID.randomUUID().toString().take(8)
        hostStarted = false
        hostSeats[0].name = selfName.ifBlank { "主机" }
        hostSeats[0].avatar = selfAvatarB64
        hostSeats[0].isHuman = true
        hostSeats[0].offline = false
        hostSeats[0].token = ""
        resetSeatToAI(1)
        resetSeatToAI(2)
        hostNetStats = defaultHostStats()
        hostIpv4 = ""
        hostIpv6 = ""

        ioExecutor.execute {
            try {
                var bound: Pair<ServerSocket, DatagramSocket>? = null
                var port = 0
                for (p in 28888..28940) {
                    try {
                        val server = createServerSocket(p)
                        val udp = try {
                            createUdpSocket(p)
                        } catch (e: Throwable) {
                            try { server.close() } catch (_: Throwable) {}
                            throw e
                        }
                        bound = server to udp
                        port = p
                        break
                    } catch (_: Throwable) {
                        // 尝试下一个端口
                    }
                }
                if (bound == null) {
                    notifyError("创建房间失败：无法监听端口")
                    post { listener?.onConnectionChanged(false, "创建房间失败") }
                    return@execute
                }
                if (gen != sessionGen || role != Role.HOST) {
                    bound.first.close(); bound.second.close(); return@execute
                }
                serverSocket = bound.first
                hostUdpSocket = bound.second
                hostPort = port
                val addrs = collectLocalAddresses()
                hostIpv4 = addrs.first
                hostIpv6 = addrs.second
                notifyLobby(hostLobbyState())
                startHostAcceptLoop(gen, bound.first)
                startHostUdpLoop(gen, bound.second)
                startHostTimers(gen)
            } catch (e: Throwable) {
                notifyError("创建房间失败：${e.message ?: "未知错误"}")
            }
        }
    }

    private fun createServerSocket(port: Int): ServerSocket {
        // 优先绑定 IPv6 通配地址（Linux/Android 默认双栈，同时接受 IPv4 映射连接）；
        // 设备无 IPv6 时回退到 IPv4 通配地址。
        try {
            val ss = ServerSocket()
            ss.reuseAddress = true
            ss.bind(InetSocketAddress(InetAddress.getByName("::"), port), 50)
            return ss
        } catch (_: Throwable) {
        }
        val ss = ServerSocket()
        ss.reuseAddress = true
        ss.bind(InetSocketAddress(port), 50)
        return ss
    }

    private fun createUdpSocket(port: Int): DatagramSocket {
        try {
            val ds = DatagramSocket(null)
            ds.reuseAddress = true
            ds.bind(InetSocketAddress(InetAddress.getByName("::"), port))
            return ds
        } catch (_: Throwable) {
        }
        val ds = DatagramSocket(null)
        ds.reuseAddress = true
        ds.bind(InetSocketAddress(port))
        return ds
    }

    private fun resetSeatToAI(seat: Int) {
        val old = hostSeats[seat]
        old.conn?.seat = -1
        old.conn?.token = ""
        hostSeats[seat] = SeatData(seat, if (seat == 1) "电脑A" else "电脑B", "", false, false)
        hostSeats[seat].lastStat = SeatNetStat(seat, -1, 100, false, true)
    }

    private fun defaultHostStats(): List<SeatNetStat> = listOf(
        SeatNetStat(0, 0, 0, true, false),
        SeatNetStat(1, -1, 100, false, !hostSeats[1].isHuman),
        SeatNetStat(2, -1, 100, false, !hostSeats[2].isHuman)
    )

    private fun hostLobbyState(): LobbyState {
        val seats = (0..2).map { i ->
            val s = hostSeats[i]
            val online = when {
                !s.isHuman -> true
                i == 0 -> true
                else -> s.conn != null && !s.offline
            }
            SeatView(
                seat = i,
                name = s.name,
                avatarB64 = s.avatar,
                isHuman = s.isHuman,
                online = online,
                aiTakeover = s.isHuman && !s.isHost && s.offline,
                isHost = s.isHost
            )
        }
        return LobbyState(
            roomId = hostRoomId,
            seats = seats,
            selfSeat = 0,
            connected = true,
            started = hostStarted,
            ipv4 = hostIpv4,
            ipv6 = hostIpv6,
            port = hostPort,
            statusText = if (hostSeats[1].isHuman || hostSeats[2].isHuman) "等待玩家加入" else "等待玩家加入（2/3号为AI）"
        )
    }

    private fun hostConfigureRoomJson(): JSONObject {
        val state = hostLobbyState()
        val seatsArr = JSONArray()
        state.seats.forEach { s ->
            seatsArr.put(JSONObject().apply {
                put("seat", s.seat)
                put("name", s.name)
                put("avatar", s.avatarB64)
                put("human", s.isHuman)
                put("online", s.online)
                put("aiTakeover", s.aiTakeover)
                put("isHost", s.isHost)
            })
        }
        return JSONObject().apply {
            put("t", "room")
            put("roomId", hostRoomId)
            put("started", hostStarted)
            put("seats", seatsArr)
            put("stats", GameSync.encodeNetStats(hostNetStats))
            put("status", state.statusText)
        }
    }

    private fun hostBroadcastRoom() {
        val json = hostConfigureRoomJson()
        val line = json.toString()
        for (c in connections) {
            if (!c.closed && c.handshaked) c.sendString(line)
        }
        notifyLobby(hostLobbyState())
    }

    fun hostBroadcastGameEvent(msg: JSONObject) {
        if (role != Role.HOST) return
        val line = msg.toString()
        for (c in connections) {
            if (!c.closed && c.handshaked && c.seat in 1..2 && hostSeats[c.seat].isHuman && !hostSeats[c.seat].offline) {
                c.sendString(line)
            }
        }
    }

    /** 主机：向某个重连成功的座位发送完整对局快照 */
    fun hostSendToSeat(seat: Int, msg: JSONObject) {
        if (role != Role.HOST || seat !in 1..2) return
        val conn = hostSeats[seat].conn ?: return
        if (!conn.closed) conn.send(msg)
    }

    fun hostSendErrorToSeat(seat: Int, reason: String) {
        if (role != Role.HOST || seat !in 1..2) return
        hostSeats[seat].conn?.send(JSONObject().apply { put("t", "reject"); put("reason", reason) })
    }

    fun hostMarkStarted(started: Boolean) {
        if (role != Role.HOST) return
        hostStarted = started
        if (!started) {
            // 回到大厅/结算后房间状态：释放已离线或已离开的远程玩家座位，允许新玩家入座
            for (i in 1..2) {
                val s = hostSeats[i]
                if (s.isHuman && (s.offline || s.conn == null)) {
                    resetSeatToAI(i)
                }
            }
            hostNetStats = defaultHostStats()
        }
        hostBroadcastRoom()
    }

    /** 主机更新自己的名字/头像 */
    fun hostUpdateProfile(name: String, avatarB64: String) {
        if (role != Role.HOST) return
        hostSeats[0].name = name
        hostSeats[0].avatar = avatarB64
        hostBroadcastRoom()
    }

    private fun startHostAcceptLoop(gen: Int, server: ServerSocket) {
        ioExecutor.execute {
            while (gen == sessionGen && role == Role.HOST && !server.isClosed) {
                try {
                    val sock = server.accept()
                    sock.tcpNoDelay = true
                    val conn = ClientConn(sock)
                    connections.add(conn)
                    ioExecutor.execute { conn.readLoop() }
                } catch (_: Throwable) {
                    if (gen != sessionGen || role != Role.HOST) break
                }
            }
        }
    }

    @Synchronized
    private fun onHostConnClosed(conn: ClientConn) {
        if (role != Role.HOST) return
        connections.remove(conn)
        val seat = conn.seat
        if (seat in 1..2 && hostSeats[seat].conn === conn) {
            hostSeats[seat].conn = null
            if (!hostStarted) {
                // 大厅阶段直接断开：座位恢复为 AI
                resetSeatToAI(seat)
                hostBroadcastRoom()
            } else {
                // 对局阶段：保留座位与 token 等待重连，自断开起 10s 超时后触发 AI 接管
                val s = hostSeats[seat]
                s.udpAddr = null
                s.lastSeen = System.currentTimeMillis()
            }
        }
    }

    @Synchronized
    private fun onHostMessage(conn: ClientConn, msg: JSONObject) {
        if (role != Role.HOST) return
        conn.lastSeen = System.currentTimeMillis()
        val type = msg.optString("t")
        if (!conn.handshaked) {
            if (type != "hello") return
            conn.name = msg.optString("name", "玩家").take(16).ifBlank { "玩家" }
            conn.avatar = msg.optString("avatar", "")
            conn.handshaked = true
            val reqRoom = msg.optString("roomId", "")
            val reqSeat = msg.optInt("seat", -1)
            val reqToken = msg.optString("token", "")
            val canRejoin = reqSeat in 1..2 && hostSeats[reqSeat].isHuman &&
                hostSeats[reqSeat].token.isNotEmpty() && hostSeats[reqSeat].token == reqToken &&
                (reqRoom == hostRoomId || reqRoom.isEmpty())
            if (canRejoin) {
                val seat = reqSeat
                val s = hostSeats[seat]
                // 关闭可能残留的旧连接，替换为新连接
                val old = s.conn
                if (old != null && old !== conn) {
                    old.seat = -1
                    old.close()
                    connections.remove(old)
                }
                s.conn = conn
                s.offline = false
                s.lastSeen = System.currentTimeMillis()
                s.name = conn.name
                s.avatar = conn.avatar
                conn.seat = seat
                conn.token = s.token
                conn.send(JSONObject().apply {
                    put("t", "welcome")
                    put("roomId", hostRoomId)
                    put("rejoined", true)
                })
                conn.send(JSONObject().apply {
                    put("t", "you")
                    put("seat", seat)
                    put("token", s.token)
                    put("rejoined", true)
                })
                conn.send(hostConfigureRoomJson())
                post { listener?.onSeatRejoined(seat) }
                hostBroadcastRoom()
            } else if (msg.optBoolean("rejoin", false) || reqRoom.isNotEmpty() || reqToken.isNotEmpty()) {
                // 携带旧房间凭证但无法重连（房主已重建房间/房间已关闭）：明确告知并断开，避免客户端卡在旧对局
                conn.seat = -1
                conn.sendNow(JSONObject().apply {
                    put("t", "room_closed")
                    put("reason", "房间已关闭或已失效")
                })
                conn.close()
                connections.remove(conn)
            } else {
                conn.seat = -1
                conn.send(JSONObject().apply {
                    put("t", "welcome")
                    put("roomId", hostRoomId)
                })
                conn.send(hostConfigureRoomJson())
            }
            return
        }

        // 已握手：若该座位此前被判超时掉线，收到任何消息都视为恢复
        val seat = conn.seat
        if (seat in 1..2 && hostSeats[seat].isHuman && hostSeats[seat].offline) {
            hostSeats[seat].offline = false
            hostSeats[seat].lastSeen = System.currentTimeMillis()
            post { listener?.onSeatRejoined(seat) }
            hostBroadcastRoom()
        }
        if (seat in 1..2 && hostSeats[seat].isHuman) {
            hostSeats[seat].lastSeen = System.currentTimeMillis()
            hostSeats[seat].conn?.lastSeen = System.currentTimeMillis()
        }

        when (type) {
            "hello" -> { /* 重复 hello 忽略 */ }
            "hb" -> {
                conn.send(JSONObject().apply { put("t", "hb_ack") })
            }
            "profile" -> {
                conn.name = msg.optString("name", conn.name).take(16).ifBlank { conn.name }
                conn.avatar = msg.optString("avatar", conn.avatar)
                if (conn.seat in 1..2 && hostSeats[conn.seat].conn === conn) {
                    hostSeats[conn.seat].name = conn.name
                    hostSeats[conn.seat].avatar = conn.avatar
                    hostBroadcastRoom()
                }
            }
            "take_seat" -> {
                if (hostStarted) {
                    conn.send(JSONObject().apply { put("t", "reject"); put("reason", "游戏已开始，无法入座") })
                    return
                }
                val target = msg.optInt("seat", -1)
                if (target !in 1..2) return
                if (conn.seat == target) {
                    // 再次点击自己座位 = 退出占位
                    leaveSeatOfConn(conn)
                } else {
                    if (hostSeats[target].isHuman) {
                        conn.send(JSONObject().apply { put("t", "reject"); put("reason", "该座位已被占用") })
                        return
                    }
                    if (conn.seat in 1..2) leaveSeatOfConnInternal(conn)
                    val token = UUID.randomUUID().toString().replace("-", "").take(16)
                    val s = hostSeats[target]
                    val newSeat = SeatData(target, conn.name, conn.avatar, true, false)
                    newSeat.token = token
                    newSeat.conn = conn
                    newSeat.lastSeen = System.currentTimeMillis()
                    hostSeats[target] = newSeat
                    conn.seat = target
                    conn.token = token
                    conn.send(JSONObject().apply {
                        put("t", "you")
                        put("seat", target)
                        put("token", token)
                    })
                    // 座位刚被占用，之前可能残留 AI 统计
                    val stats = (0..2).map { i ->
                        if (i == target) SeatNetStat(i, -1, 100, false, false)
                        else if (i == 0) SeatNetStat(0, 0, 0, true, false)
                        else SeatNetStat(i, -1, 100, false, !hostSeats[i].isHuman)
                    }
                    hostNetStats = stats
                    hostBroadcastRoom()
                }
            }
            "leave_seat" -> {
                if (hostStarted) {
                    conn.send(JSONObject().apply { put("t", "reject"); put("reason", "游戏已开始，无法离开座位") })
                    return
                }
                leaveSeatOfConn(conn)
            }
            "leave" -> {
                if (conn.seat in 1..2) {
                    val s = hostSeats[conn.seat]
                    val seatId = conn.seat
                    s.conn = null
                    s.offline = true
                    if (!hostStarted) {
                        resetSeatToAI(seatId)
                    } else {
                        post { listener?.onSeatLeft(seatId) }
                    }
                    conn.seat = -1
                    conn.close()
                    connections.remove(conn)
                    hostBroadcastRoom()
                }
            }
            "bid", "play", "pass", "rematch_req" -> {
                if (conn.seat !in 1..2 || !hostSeats[conn.seat].isHuman) return
                val seatId = conn.seat
                post { listener?.onHostClientAction(seatId, msg) }
            }
        }
    }

    private fun leaveSeatOfConn(conn: ClientConn) {
        if (conn.seat !in 1..2) return
        leaveSeatOfConnInternal(conn)
        conn.seat = -1
        conn.token = ""
        conn.send(JSONObject().apply { put("t", "you"); put("seat", -1); put("token", "") })
        hostBroadcastRoom()
    }

    private fun leaveSeatOfConnInternal(conn: ClientConn) {
        val seat = conn.seat
        if (seat in 1..2 && hostSeats[seat].conn === conn) {
            resetSeatToAI(seat)
            updateHostNetStatsForAi(seat)
        }
    }

    private fun updateHostNetStatsForAi(seat: Int) {
        hostNetStats = hostNetStats.map {
            if (it.seat == seat) SeatNetStat(seat, -1, 100, false, true) else it
        }
    }

    private fun startHostUdpLoop(gen: Int, socket: DatagramSocket) {
        ioExecutor.execute {
            val buf = ByteArray(1024)
            while (gen == sessionGen && role == Role.HOST && !socket.isClosed) {
                try {
                    val packet = DatagramPacket(buf, buf.size)
                    socket.receive(packet)
                    val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    handleHostUdpPacket(gen, socket, packet, text)
                } catch (_: Throwable) {
                    if (gen != sessionGen || role != Role.HOST) break
                }
            }
        }
    }

    @Synchronized
    private fun handleHostUdpPacket(gen: Int, socket: DatagramSocket, packet: DatagramPacket, text: String) {
        val parts = text.split("|")
        if (parts.isEmpty()) return
        when (parts[0]) {
            "PING" -> {
                if (parts.size < 5) return
                val seat = parts[1].toIntOrNull() ?: return
                val token = parts[2]
                val seq = parts[3]
                val ts = parts[4]
                if (seat !in 1..2) return
                val s = hostSeats[seat]
                if (!s.isHuman || s.token.isEmpty() || s.token != token) return
                s.udpAddr = packet.socketAddress
                val reply = "PONG|$seq|$ts".toByteArray(Charsets.UTF_8)
                try {
                    socket.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                } catch (_: Throwable) {}
            }
            "HPONG" -> {
                if (parts.size < 3) return
                val seq = parts[1].toIntOrNull() ?: return
                val ts = parts[2].toLongOrNull() ?: return
                // 按最近 UDP 来源地址匹配座位
                val addr = packet.socketAddress
                val seat = (1..2).firstOrNull { hostSeats[it].udpAddr == addr } ?: return
                val s = hostSeats[seat]
                if (s.pendingPings.remove(seq) != null) {
                    val rtt = (System.currentTimeMillis() - ts).coerceAtLeast(0L)
                    s.statRecv++
                    s.statRttSum += rtt
                    s.statRttCount++
                }
            }
        }
    }

    private fun startHostTimers(gen: Int) {
        // 2 秒统计 + UDP 探针（每 500ms 发一次 HPING，4 次后汇总）
        ioExecutor.execute {
            var tick = 0
            while (gen == sessionGen && role == Role.HOST) {
                try {
                    Thread.sleep(500L)
                } catch (_: InterruptedException) {
                    break
                }
                if (gen != sessionGen || role != Role.HOST) break
                tick++
                val now = System.currentTimeMillis()
                for (i in 1..2) {
                    val s = hostSeats[i]
                    if (!s.isHuman) continue
                    val addr = s.udpAddr
                    if (addr != null && s.conn != null && !s.offline) {
                        val seq = ++s.pingSeq
                        s.pendingPings[seq] = now
                        s.statSent++
                        // 清理过期未回包记录
                        if (s.pendingPings.size > 32) {
                            val iter = s.pendingPings.entries.iterator()
                            while (iter.hasNext()) {
                                val e = iter.next()
                                if (now - e.value > 5000L) iter.remove()
                            }
                        }
                        val ping = "HPING|$seq|$now".toByteArray(Charsets.UTF_8)
                        try {
                            hostUdpSocket?.send(DatagramPacket(ping, ping.size, addr))
                        } catch (_: Throwable) {}
                    }
                }
                if (tick % 4 == 0) {
                    val stats = (0..2).map { i ->
                        if (i == 0) {
                            SeatNetStat(0, 0, 0, true, false)
                        } else {
                            val s = hostSeats[i]
                            if (!s.isHuman) {
                                SeatNetStat(i, -1, 100, false, true)
                            } else {
                                val sent = s.statSent
                                val recv = s.statRecv
                                val loss = if (sent > 0) ((sent - recv).coerceAtLeast(0) * 100 / sent) else 100
                                val rtt = if (s.statRttCount > 0) (s.statRttSum / s.statRttCount).toInt() else -1
                                val valid = recv > 0 && s.conn != null && !s.offline
                                SeatNetStat(i, if (valid) rtt else -1, loss, valid, false)
                            }
                        }
                    }
                    for (i in 1..2) {
                        val s = hostSeats[i]
                        s.lastStat = stats[i]
                        s.statSent = 0
                        s.statRecv = 0
                        s.statRttSum = 0
                        s.statRttCount = 0
                    }
                    hostNetStats = stats
                    hostBroadcastGameEvent(JSONObject().apply {
                        put("t", "netstats")
                        put("stats", GameSync.encodeNetStats(stats))
                    })
                    notifyStats(stats)
                }
            }
        }
        // 10 秒超时检测
        ioExecutor.execute {
            while (gen == sessionGen && role == Role.HOST) {
                try {
                    Thread.sleep(1000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (gen != sessionGen || role != Role.HOST) break
                if (!hostStarted) continue
                val now = System.currentTimeMillis()
                var changed = false
                for (i in 1..2) {
                    val s = hostSeats[i]
                    if (!s.isHuman || s.offline) continue
                    val conn = s.conn
                    val last = maxOf(s.lastSeen, if (conn != null && !conn.closed) conn.lastSeen else 0L)
                    if (now - last > 10_000L) {
                        s.offline = true
                        s.udpAddr = null
                        changed = true
                        val seatId = i
                        post { listener?.onSeatTimeout(seatId) }
                    }
                }
                if (changed) hostBroadcastRoom()
            }
        }
    }

    private fun stopHostInternal() {
        try { serverSocket?.close() } catch (_: Throwable) {}
        try { hostUdpSocket?.close() } catch (_: Throwable) {}
        serverSocket = null
        hostUdpSocket = null
        val closedMsg = JSONObject().apply {
            put("t", "room_closed")
            put("reason", "房主已关闭房间")
        }
        for (c in connections) {
            try { if (c.handshaked) c.sendNow(closedMsg) } catch (_: Throwable) {}
            c.close()
        }
        connections.clear()
        for (i in 1..2) {
            if (hostSeats[i].isHuman) resetSeatToAI(i)
        }
        hostStarted = false
        hostPort = 0
        hostRoomId = ""
    }

    // =====================================================================
    // 客户端
    // =====================================================================

    fun connectClient(host: String, port: Int, selfName: String, selfAvatarB64: String) {
        shutdown()
        val gen = ++sessionGen
        role = Role.CLIENT
        clientHost = host
        clientPort = port
        clientLocalName = selfName
        clientLocalAvatar = selfAvatarB64
        clientRoomId = ""
        clientSeat = -1
        clientToken = ""
        clientConnected = false
        clientInGame = false
        clientIntentionalClose = false
        clientLobby = LobbyState(connected = false, statusText = "正在连接...")
        notifyLobby(clientLobby)
        ioExecutor.execute { connectAttempt(gen, reconnect = false) }
    }

    private fun connectAttempt(gen: Int, reconnect: Boolean) {
        if (gen != sessionGen || role != Role.CLIENT || clientIntentionalClose) return
        try {
            val addr = InetAddress.getByName(clientHost)
            val sock = Socket()
            sock.tcpNoDelay = true
            sock.connect(InetSocketAddress(addr, clientPort), 5000)
            if (gen != sessionGen || role != Role.CLIENT || clientIntentionalClose) {
                sock.close(); return
            }
            val conn = ClientConn(sock)
            clientConn = conn
            clientWriteConn = conn
            val hello = JSONObject().apply {
                put("t", "hello")
                put("name", clientLocalName)
                put("avatar", clientLocalAvatar)
                if (reconnect && clientRoomId.isNotEmpty() && clientSeat in 1..2 && clientToken.isNotEmpty()) {
                    put("roomId", clientRoomId)
                    put("seat", clientSeat)
                    put("token", clientToken)
                    put("rejoin", true)
                }
            }
            conn.send(hello)
            ioExecutor.execute { conn.readLoop() }
            startClientHeartbeat(gen, conn)
            startClientUdp(gen)
            if (!reconnect) {
                clientConnected = true
                post { listener?.onConnectionChanged(true, "已连接") }
            }
            reconnecting.set(false)
        } catch (e: Throwable) {
            if (gen != sessionGen || role != Role.CLIENT || clientIntentionalClose) return
            if (reconnect && clientInGame) {
                // 对局中断线：保持重连循环
                scheduleReconnect(gen)
            } else {
                clientConnected = false
                val reason = when (e) {
                    is SocketTimeoutException -> "连接超时"
                    else -> e.message ?: "连接失败"
                }
                clientLobby = LobbyState(connected = false, statusText = "连接失败：$reason")
                post {
                    listener?.onConnectionChanged(false, "连接失败：$reason")
                    listener?.onLobbyChanged(clientLobby)
                }
                stopClientNetwork()
                if (role == Role.CLIENT) role = Role.NONE
            }
        }
    }

    private fun scheduleReconnect(gen: Int) {
        if (!reconnecting.compareAndSet(false, true)) return
        if (gen != sessionGen || role != Role.CLIENT || clientIntentionalClose) {
            reconnecting.set(false); return
        }
        post { listener?.onConnectionChanged(false, "连接断开，正在重连...") }
        ioExecutor.execute {
            var attempt = 0
            while (gen == sessionGen && role == Role.CLIENT && !clientIntentionalClose && clientInGame) {
                attempt++
                if (attempt > 40) {
                    // 约 60 秒仍无法重连（房主已退出/网络长期不可达）：停止重试并回到大厅
                    if (gen == sessionGen && role == Role.CLIENT) {
                        clientInGame = false
                        reconnecting.set(false)
                        post {
                            listener?.onConnectionChanged(false, "重连失败，已离开房间")
                            listener?.onRoomClosed("重连失败，已离开房间")
                        }
                    }
                    reconnecting.set(false)
                    return@execute
                }
                try { Thread.sleep(1500L) } catch (_: InterruptedException) { break }
                if (gen != sessionGen || role != Role.CLIENT || clientIntentionalClose || !clientInGame) break
                try {
                    val addr = InetAddress.getByName(clientHost)
                    val sock = Socket()
                    sock.tcpNoDelay = true
                    sock.connect(InetSocketAddress(addr, clientPort), 4000)
                    if (gen != sessionGen || role != Role.CLIENT || clientIntentionalClose) { sock.close(); break }
                    val conn = ClientConn(sock)
                    clientConn = conn
                    clientWriteConn = conn
                    clientConnected = true
                    conn.send(JSONObject().apply {
                        put("t", "hello")
                        put("name", clientLocalName)
                        put("avatar", clientLocalAvatar)
                        put("roomId", clientRoomId)
                        put("seat", clientSeat)
                        put("token", clientToken)
                        put("rejoin", true)
                    })
                    ioExecutor.execute { conn.readLoop() }
                    startClientHeartbeat(gen, conn)
                    reconnecting.set(false)
                    clientIntentionalClose = false
                    return@execute
                } catch (_: Throwable) {
                    // 继续重试
                }
            }
            reconnecting.set(false)
        }
    }

    private fun startClientHeartbeat(gen: Int, conn: ClientConn) {
        ioExecutor.execute {
            while (gen == sessionGen && role == Role.CLIENT && !conn.closed) {
                try { Thread.sleep(1000L) } catch (_: InterruptedException) { break }
                if (gen != sessionGen || role != Role.CLIENT || conn.closed) break
                conn.send(JSONObject().apply { put("t", "hb") })
            }
        }
    }

    private fun startClientUdp(gen: Int) {
        if (clientUdpRunning && clientUdpGen == gen) return
        // 新连接代次：关闭旧代次仍存活的 UDP 套接字并重新启动，避免旧循环退出时误清新代次运行标记
        try { clientUdpSocket?.close() } catch (_: Throwable) {}
        clientUdpSocket = null
        clientUdpRunning = true
        clientUdpGen = gen
        ioExecutor.execute {
            var ds: DatagramSocket? = null
            try {
                ds = DatagramSocket()
                if (gen != sessionGen || role != Role.CLIENT) {
                    try { ds.close() } catch (_: Throwable) {}
                    return@execute
                }
                clientUdpSocket = ds
                val buf = ByteArray(1024)
                while (gen == sessionGen && role == Role.CLIENT && !ds.isClosed) {
                    try {
                        val packet = DatagramPacket(buf, buf.size)
                        ds.receive(packet)
                        val text = String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                        val parts = text.split("|")
                        if (parts.isEmpty()) continue
                        when (parts[0]) {
                            "HPING" -> {
                                if (parts.size >= 3) {
                                    val reply = "HPONG|${parts[1]}|${parts[2]}".toByteArray(Charsets.UTF_8)
                                    try { ds.send(DatagramPacket(reply, reply.size, packet.address, packet.port)) } catch (_: Throwable) {}
                                }
                            }
                            "PONG" -> {
                                // 本地时延探针回复：仅用于本地统计备用
                            }
                        }
                    } catch (_: Throwable) {
                        if (gen != sessionGen || role != Role.CLIENT || ds.isClosed) break
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (ds != null) {
                    try { ds.close() } catch (_: Throwable) {}
                    if (clientUdpSocket === ds) clientUdpSocket = null
                }
                if (clientUdpGen == gen) {
                    clientUdpRunning = false
                    clientUdpGen = -1
                }
            }
        }
        // 客户端每 500ms 向主机发 PING，保持主机侧地址学习与双向探活
        ioExecutor.execute {
            var seq = 0
            while (gen == sessionGen && role == Role.CLIENT) {
                try { Thread.sleep(500L) } catch (_: InterruptedException) { break }
                if (gen != sessionGen || role != Role.CLIENT) break
                if (clientSeat !in 1..2 || clientToken.isEmpty()) continue
                val ds = clientUdpSocket ?: continue
                try {
                    val addr = InetAddress.getByName(clientHost)
                    seq++
                    val msg = "PING|${clientSeat}|${clientToken}|$seq|${System.currentTimeMillis()}"
                    val data = msg.toByteArray(Charsets.UTF_8)
                    ds.send(DatagramPacket(data, data.size, InetSocketAddress(addr, clientPort)))
                } catch (_: Throwable) {
                }
            }
        }
    }

    private fun onClientMessage(conn: ClientConn, msg: JSONObject) {
        if (role != Role.CLIENT) return
        val type = msg.optString("t")
        when (type) {
            "welcome" -> {
                if (msg.optString("roomId").isNotEmpty()) clientRoomId = msg.optString("roomId")
                clientConnected = true
            }
            "you" -> {
                val seat = msg.optInt("seat", -1)
                clientSeat = seat
                clientToken = msg.optString("token", "")
                if (seat in 1..2 && msg.optBoolean("rejoined", false)) {
                    // 重连成功
                    clientConnected = true
                    post { listener?.onConnectionChanged(true, "已重连") }
                }
            }
            "room" -> {
                val state = GameSync.parseRoomMessage(msg, clientSeat, true)
                if (msg.has("roomId")) clientRoomId = state.roomId
                if (state.selfSeat in 1..2) {
                    clientSeat = state.selfSeat
                    if (clientToken.isEmpty()) {
                        // selfSeat 来自房间广播但本地 token 由 you 消息另发
                    }
                }
                clientLobby = state
                clientConnected = true
                notifyLobby(state)
                msg.optJSONArray("stats")?.let { arr ->
                    val statsMsg = JSONObject().put("stats", arr)
                    notifyStats(GameSync.parseNetStats(statsMsg))
                }
            }
            "netstats" -> {
                notifyStats(GameSync.parseNetStats(msg))
            }
            "reject" -> {
                notifyError(msg.optString("reason", "操作被拒绝"))
            }
            "room_closed" -> {
                val reason = msg.optString("reason", "房间已关闭")
                clientInGame = false
                post { listener?.onRoomClosed(reason) }
            }
            "game_start", "snapshot", "bid", "landlord", "playing", "play", "pass", "gameover" -> {
                if (type == "game_start" || type == "snapshot") {
                    clientInGame = true
                    if (msg.has("roundId")) {}
                }
                post { listener?.onClientGameEvent(type, msg) }
            }
        }
    }

    private fun onClientConnClosed(conn: ClientConn) {
        if (role != Role.CLIENT) return
        if (clientWriteConn !== conn) return
        if (clientIntentionalClose) return
        clientConnected = false
        if (clientInGame && clientSeat in 1..2 && clientToken.isNotEmpty()) {
            // 对局中断线：自动重连
            val gen = sessionGen
            post { listener?.onConnectionChanged(false, "连接断开，正在重连...") }
            ioExecutor.execute { scheduleReconnect(gen) }
        } else {
            clientLobby = clientLobby.copy(connected = false, statusText = "连接已断开")
            post {
                listener?.onConnectionChanged(false, "连接已断开")
                listener?.onLobbyChanged(clientLobby)
            }
            stopClientNetwork()
            if (role == Role.CLIENT) role = Role.NONE
        }
    }

    fun clientSendAction(type: String, build: (JSONObject) -> Unit = {}) {
        if (role != Role.CLIENT) return
        val conn = clientWriteConn ?: return
        val msg = JSONObject()
        msg.put("t", type)
        build(msg)
        conn.send(msg)
    }

    fun clientToggleSeat(seat: Int) {
        clientSendAction("take_seat") { it.put("seat", seat) }
    }

    fun clientUpdateProfile(name: String, avatarB64: String) {
        clientLocalName = name
        clientLocalAvatar = avatarB64
        if (role == Role.CLIENT && clientConn != null && !clientConn!!.closed) {
            clientSendAction("profile") {
                it.put("name", name)
                it.put("avatar", avatarB64)
            }
        }
    }

    fun clientSendRematchRequest() {
        clientSendAction("rematch_req")
    }

    fun disconnectClient() {
        clientIntentionalClose = true
        sessionGen++
        val conn = clientWriteConn
        if (role == Role.CLIENT && conn != null && !conn.closed) {
            // 先排队发送 leave，再延迟关闭连接，确保主机立即收到离开通知
            conn.send(JSONObject().put("t", "leave"))
        }
        // 重置本地状态（不立即关闭 TCP 连接，留给 leave 刷出）
        try { clientUdpSocket?.close() } catch (_: Throwable) {}
        clientConn = null
        clientWriteConn = null
        clientUdpSocket = null
        clientUdpRunning = false
        clientUdpGen = -1
        clientConnected = false
        clientInGame = false
        clientSeat = -1
        clientToken = ""
        clientRoomId = ""
        clientLobby = LobbyState()
        reconnecting.set(false)
        role = Role.NONE
        if (conn != null) {
            ioExecutor.execute {
                try { Thread.sleep(200L) } catch (_: InterruptedException) {}
                try { conn.close() } catch (_: Throwable) {}
            }
        }
    }

    private fun stopClientNetwork() {
        try { clientConn?.close() } catch (_: Throwable) {}
        clientConn = null
        clientWriteConn = null
        try { clientUdpSocket?.close() } catch (_: Throwable) {}
        clientUdpSocket = null
        clientUdpRunning = false
        clientUdpGen = -1
    }

    private fun stopClientInternal() {
        try { clientConn?.close() } catch (_: Throwable) {}
        try { clientWriteConn?.close() } catch (_: Throwable) {}
        try { clientUdpSocket?.close() } catch (_: Throwable) {}
        clientConn = null
        clientWriteConn = null
        clientUdpSocket = null
        clientUdpRunning = false
        clientUdpGen = -1
        clientConnected = false
        clientInGame = false
        clientSeat = -1
        clientToken = ""
        clientRoomId = ""
        clientLobby = LobbyState()
        reconnecting.set(false)
    }

    // =====================================================================
    // 工具
    // =====================================================================

    fun hostAddressLine(ipv6: Boolean): String {
        if (role != Role.HOST) return ""
        val ip = if (ipv6) hostIpv6 else hostIpv4
        if (ip.isEmpty() || hostPort == 0) return ""
        return if (ipv6) "[$ip]:$hostPort" else "$ip:$hostPort"
    }

    private fun collectLocalAddresses(): Pair<String, String> {
        var bestV4 = ""
        var bestV4Score = Int.MAX_VALUE
        var bestV6 = ""
        var bestV6Score = Int.MAX_VALUE
        var bestLinkLocalV6 = ""
        var bestLinkLocalScore = Int.MAX_VALUE
        try {
            val ifaces = NetworkInterface.getNetworkInterfaces() ?: return "" to ""
            val list = java.util.Collections.list(ifaces)
            for (nif in list) {
                try {
                    if (!nif.isUp || nif.isLoopback) continue
                    val name = nif.name.lowercase()
                    val ifScore = when {
                        name.startsWith("wlan") || name.startsWith("wifi") || name.startsWith("eth") -> 0
                        name.startsWith("rmnet") || name.startsWith("ccmni") ||
                            name.startsWith("pdp") || name.startsWith("tun") ||
                            name.startsWith("ppp") -> 3
                        else -> 1
                    }
                    for (addr in java.util.Collections.list(nif.inetAddresses)) {
                        if (addr.isLoopbackAddress) continue
                        if (addr is Inet4Address) {
                            val host = addr.hostAddress ?: continue
                            if (host.isNotEmpty() && ifScore < bestV4Score) {
                                bestV4 = host
                                bestV4Score = ifScore
                            }
                        } else if (addr is Inet6Address) {
                            val host = addr.hostAddress ?: continue
                            val scopeIdx = host.indexOf('%')
                            if (scopeIdx >= 0 || addr.isLinkLocalAddress) {
                                if (ifScore < bestLinkLocalScore) {
                                    bestLinkLocalScore = ifScore
                                    bestLinkLocalV6 = host.substringBefore('%')
                                }
                            } else if (ifScore < bestV6Score) {
                                bestV6Score = ifScore
                                bestV6 = host
                            }
                        }
                    }
                } catch (_: Throwable) {}
            }
        } catch (_: Throwable) {}
        if (bestV6.isEmpty()) bestV6 = bestLinkLocalV6
        return bestV4 to bestV6.substringBefore('%')
    }

    companion object {
        const val DEFAULT_PORT = 28888

        /** 解析 "ip:port" / "[ipv6]:port" / "ipv6:port"（无端口默认 28888） */
        fun parseAddress(input: String): Pair<String, Int>? {
            val s = input.trim()
            if (s.isEmpty()) return null
            if (s.startsWith("[")) {
                val end = s.indexOf(']')
                if (end <= 1) return null
                val host = s.substring(1, end)
                val rest = s.substring(end + 1)
                if (rest.startsWith(":")) {
                    val p = rest.substring(1).toIntOrNull() ?: return null
                    if (p !in 1..65535) return null
                    return host to p
                }
                return host to DEFAULT_PORT
            }
            val colonCount = s.count { it == ':' }
            if (colonCount == 0) {
                return s to DEFAULT_PORT
            }
            if (colonCount == 1) {
                val idx = s.lastIndexOf(':')
                val host = s.substring(0, idx)
                val p = s.substring(idx + 1).toIntOrNull() ?: return null
                if (host.isEmpty() || p !in 1..65535) return null
                return host to p
            }
            // 不带方括号的裸 IPv6 地址（如 ::1、2001:db8::1）：默认端口，避免把最后一段误当端口
            return s to DEFAULT_PORT
        }
    }
}
