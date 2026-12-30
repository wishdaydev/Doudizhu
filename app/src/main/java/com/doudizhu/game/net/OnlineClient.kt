package com.doudizhu.game.net

import com.doudizhu.game.logic.GameEngine
import com.doudizhu.game.logic.LocalActionSink
import com.doudizhu.game.model.Card
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.BufferedWriter
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStreamWriter
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * 联机客户端：
 * - 通过 TCP 与主机握手（携带 token 可续用上局座位），所有游戏操作转发主机；
 * - 收到主机事件后在本地镜像引擎上重放，UI 直接复用单机绘制逻辑；
 * - UDP 每秒探测时延/丢包，UDP 不通时自动退化为 TCP 测速；
 * - 断线后自动重连（2s 间隔），本局内主机已用 AI 托管，重连成功由 resume 事件回放接手。
 */
class OnlineClient(
    private val engine: GameEngine,
    private val post: (() -> Unit) -> Unit,
    private val listener: Listener
) : LocalActionSink {

    enum class State { IDLE, CONNECTING, CONNECTED, RECONNECTING, FAILED }

    interface Listener {
        fun onConnectionChanged(state: State, message: String)
        fun onRoomChanged(seats: List<SeatState>, hostSeat: Int, inGame: Boolean)
        fun onSeatChanged(seat: Int)
        fun onGameStarted()
        fun onResumed()
        fun onQuality(seats: List<NetQuality>)
        fun onToast(message: String)
        fun onHostClosed(message: String)
    }

    @Volatile
    var state: State = State.IDLE
        private set

    @Volatile
    var mySeat: Int = -1
        private set

    @Volatile
    var hostAddress: String = ""
        private set

    @Volatile
    var hostPort: Int = 0
        private set

    @Volatile
    var myName: String = ""
        private set

    /** 当前房间座位快照（全局座位顺序） */
    @Volatile
    private var seats: List<SeatState> = emptyList()

    @Volatile
    private var hostSeat: Int = 0

    @Volatile
    private var inGame: Boolean = false

    @Volatile
    private var token: String? = null

    private var udpPort: Int = -1
    private var socket: Socket? = null
    private var writer: BufferedWriter? = null
    private var reader: BufferedReader? = null
    private var udpSocket: DatagramSocket? = null
    private var udpThread: Thread? = null
    private var udpAddress: InetAddress? = null
    private var scheduler: ScheduledExecutorService? = null
    private var connectThread: Thread? = null
    private var reconnectThread: Thread? = null

    @Volatile
    private var manualClose = false

    @Volatile
    private var lastHostSeen: Long = 0L

    @Volatile
    private var applyingResume = false

    @Volatile
    private var lossNotified = false

    @Volatile
    private var localAvatar: ByteArray? = null

    private val meter = LatencyMeter()
    private val remoteQuality = Array(3) { NetQuality(-1, -1) }

    // ==================== 对外操作 ====================

    fun seatsSnapshot(): List<SeatState> = seats

    fun start(host: String, port: Int, name: String, avatar: ByteArray?) {
        closeInternal(sendBye = false)
        hostAddress = host
        hostPort = port
        myName = name
        localAvatar = avatar
        // 保留 token：断线/手动断开后再次连接可向主机申请恢复原座位（主机不认识则按新玩家处理）
        mySeat = -1
        remoteQuality.fill(NetQuality(-1, -1))
        meter.reset()
        manualClose = false
        lossNotified = false
        setState(State.CONNECTING, "正在连接 $host:$port …")
        connectThread = thread(name = "online-client-connect", isDaemon = true) {
            try {
                openSocket()
                ui {
                    setState(State.CONNECTED, "")
                    notifyRoom()
                    listener.onSeatChanged(mySeat)
                }
            } catch (e: Exception) {
                closeInternal(sendBye = false)
                ui {
                    setState(State.FAILED, e.message ?: "连接失败")
                }
            }
        }
    }

    /** 断开连接（用户点「断开」或退出房间） */
    fun disconnect() {
        manualClose = true
        val t = token
        if (t != null && socket != null) {
            send(Proto.encode(Proto.T_BYE))
        }
        closeInternal(sendBye = false)
        ui { setState(State.IDLE, "已断开") }
    }

    fun claimSeat(seat: Int) {
        if (state != State.CONNECTED) {
            ui { listener.onToast("尚未连接主机") }
            return
        }
        send(Proto.encode(Proto.T_CLAIM) { put("seat", seat) })
    }

    fun updateAvatar(bytes: ByteArray?) {
        localAvatar = bytes
        if (state == State.CONNECTED) {
            send(Proto.encode(Proto.T_AVATAR) { put("data", Base64Codec.encode(bytes ?: ByteArray(0))) })
        }
    }

    fun hostUdpPort(): Int = udpPort

    // ==================== LocalActionSink ====================

    override fun onLocalBid(score: Int) {
        send(Proto.encode(Proto.T_BID) { put("score", score) })
    }

    override fun onLocalPlay(cards: List<Card>) {
        send(Proto.encode(Proto.T_PLAY) { put("cards", Proto.cardIds(cards)) })
    }

    override fun onLocalPass() {
        send(Proto.encode(Proto.T_PASS))
    }

    // ==================== 连接建立 ====================

    private fun openSocket() {
        val s = Socket()
        s.tcpNoDelay = true
        s.connect(InetSocketAddress(hostAddress, hostPort), 6000)
        s.soTimeout = 8000
        val w = BufferedWriter(OutputStreamWriter(s.getOutputStream(), Charsets.UTF_8))
        val r = BufferedReader(InputStreamReader(s.getInputStream(), Charsets.UTF_8))
        val hello = Proto.encode(Proto.T_HELLO) {
            put("v", Proto.VERSION)
            put("name", myName)
            val t = token
            if (!t.isNullOrEmpty()) put("token", t)
            localAvatar?.let { put("avatar", Base64Codec.encode(it)) }
        }
        w.write(hello)
        w.write("\n")
        w.flush()
        val line = r.readLine() ?: throw IOException("主机无响应")
        val o = try {
            JSONObject(line)
        } catch (_: Exception) {
            throw IOException("主机返回异常数据")
        }
        if (o.optString("t") != Proto.T_WELCOME) {
            throw IOException(o.optString("msg", "握手失败"))
        }
        socket = s
        writer = w
        reader = r
        token = o.optString("token", token ?: "")
        mySeat = o.optInt("seat", -1)
        udpPort = o.optInt("udpPort", -1)
        o.optJSONObject("room")?.let { applyRoom(it) }
        s.soTimeout = 0
        lastHostSeen = System.currentTimeMillis()
        lossNotified = false
        startReader(r)
        startUdp()
        startScheduler()
        ui { emitQuality() }
    }

    private fun startReader(r: BufferedReader) {
        thread(name = "online-client-read", isDaemon = true) {
            try {
                while (true) {
                    val line = r.readLine() ?: break
                    lastHostSeen = System.currentTimeMillis()
                    val o = try {
                        JSONObject(line)
                    } catch (_: Exception) {
                        continue
                    }
                    ui { handleMessage(o) }
                }
            } catch (_: Exception) {
            }
            ui {
                // 只处理「当前这条连接」的断开；重连成功后旧读线程的异常直接忽略
                if (reader === r) onConnectionLost("与主机的连接已断开")
            }
        }
    }

    private fun startUdp() {
        closeUdp()
        try {
            val udp = DatagramSocket()
            udpSocket = udp
            udpAddress = InetAddress.getByName(hostAddress)
            sendUdpHello()
            udpThread = thread(name = "online-client-udp", isDaemon = true) {
                val buf = ByteArray(1024)
                while (true) {
                    val packet = DatagramPacket(buf, buf.size)
                    try {
                        udp.receive(packet)
                    } catch (_: Exception) {
                        break
                    }
                    val text = try {
                        String(packet.data, packet.offset, packet.length, Charsets.UTF_8)
                    } catch (_: Exception) {
                        continue
                    }
                    val o = try {
                        JSONObject(text)
                    } catch (_: Exception) {
                        continue
                    }
                    when (o.optString("t")) {
                        Proto.U_PONG -> meter.onPong(o.optInt("seq", -1))
                        Proto.U_PING -> {
                            // 主机 → 客户端探测：原样回包
                            val seq = o.optInt("seq", -1)
                            val reply = Proto.encode(Proto.U_PONG) {
                                put("token", token ?: "")
                                put("seq", seq)
                            }.toByteArray(Charsets.UTF_8)
                            try {
                                udp.send(DatagramPacket(reply, reply.size, packet.address, packet.port))
                            } catch (_: Exception) {
                            }
                        }
                    }
                }
            }
        } catch (_: Exception) {
            udpSocket = null
        }
    }

    private fun startScheduler() {
        scheduler?.shutdownNow()
        scheduler = Executors.newSingleThreadScheduledExecutor { r ->
            Thread(r, "online-client-tick").apply { isDaemon = true }
        }.also {
            it.scheduleAtFixedRate({ safeTick() }, 1, 1, TimeUnit.SECONDS)
        }
    }

    private fun safeTick() {
        if (manualClose) return
        val now = System.currentTimeMillis()
        if (state == State.CONNECTED && now - lastHostSeen > 8000L) {
            ui { onConnectionLost("网络超时，正在重连…") }
            return
        }
        if (state != State.CONNECTED) return
        // UDP 探测 + 定期重发 UDP 握手（丢包/主机重启 UDP 时自愈）
        val udp = udpSocket
        val addr = udpAddress
        val port = udpPort
        if (udp != null && addr != null && port > 0) {
            meter.checkTimeout()
            val seq = meter.nextProbe()
            val bytes = Proto.encode(Proto.U_PING) {
                put("token", token ?: "")
                put("seq", seq)
            }.toByteArray(Charsets.UTF_8)
            try {
                udp.send(DatagramPacket(bytes, bytes.size, addr, port))
            } catch (_: Exception) {
            }
            if ((now / 1000L) % 5L == 0L) sendUdpHello()
        }
        // TCP 心跳 + 每 2 秒一次 TCP 兜底测速
        send(Proto.encode(Proto.T_HB))
        if ((now / 1000L) % 2L == 0L) {
            send(Proto.encode(Proto.T_PING) { put("ts", now) })
        }
        ui { emitQuality() }
    }

    private fun sendUdpHello() {
        val udp = udpSocket ?: return
        val addr = udpAddress ?: return
        if (udpPort <= 0) return
        val bytes = Proto.encode(Proto.U_HELLO) {
            put("token", token ?: "")
        }.toByteArray(Charsets.UTF_8)
        try {
            udp.send(DatagramPacket(bytes, bytes.size, addr, udpPort))
        } catch (_: Exception) {
        }
    }

    private fun onConnectionLost(message: String) {
        if (manualClose || lossNotified) return
        lossNotified = true
        closeSocketOnly()
        if (token.isNullOrEmpty()) {
            setState(State.FAILED, message)
            return
        }
        setState(State.RECONNECTING, message)
        startReconnect()
    }

    /** 自动重连：2 秒一次，最多 30 次（约 1 分钟）；成功后由主机 resume 回放本局 */
    private fun startReconnect() {
        if (reconnectThread?.isAlive == true) return
        reconnectThread = thread(name = "online-client-reconnect", isDaemon = true) {
            var attempt = 0
            while (!manualClose && attempt < 30) {
                attempt++
                try {
                    Thread.sleep(2000L)
                } catch (_: InterruptedException) {
                    break
                }
                if (manualClose) break
                ui { setState(State.RECONNECTING, "第 $attempt 次重连…") }
                try {
                    openSocket()
                    ui {
                        setState(State.CONNECTED, "")
                        notifyRoom()
                        listener.onSeatChanged(mySeat)
                    }
                    return@thread
                } catch (_: Exception) {
                    // 继续重试
                }
            }
            if (!manualClose) ui { setState(State.FAILED, "重连失败，请检查网络后手动连接") }
        }
    }

    // ==================== 消息处理 ====================

    private fun handleMessage(o: JSONObject) {
        when (o.optString("t")) {
            Proto.T_ROOM -> {
                o.optJSONObject("room")?.let { applyRoom(it) }
                notifyRoom()
            }
            Proto.T_SEAT -> {
                mySeat = o.optInt("seat", -1)
                listener.onSeatChanged(mySeat)
                notifyRoom()
            }
            Proto.T_START -> handleStart(o)
            Proto.T_RESUME -> handleResume(o)
            Proto.T_RESUME_END -> {
                applyingResume = false
                inGame = true
                engine.callback?.onRequestRefresh()
                listener.onResumed()
                notifyRoom()
            }
            Proto.T_BIDDING_START -> {
                engine.applyOnlineBiddingStart(o.optInt("seat", 0), silent = applyingResume)
            }
            Proto.T_BID -> {
                engine.applyOnlineBid(o.optInt("seat", 0), o.optInt("score", 0), silent = applyingResume)
            }
            Proto.T_BIDDING_DONE -> {
                engine.applyOnlineBiddingDone(
                    o.optInt("seat", 0),
                    Proto.parseCards(o, "bottom"),
                    silent = applyingResume
                )
            }
            Proto.T_TURN -> {
                engine.applyOnlineTurn(o.optInt("seat", 0), silent = applyingResume)
            }
            Proto.T_PLAY -> {
                engine.applyOnlinePlay(
                    o.optInt("seat", 0),
                    Proto.parseCards(o, "cards"),
                    silent = applyingResume
                )
            }
            Proto.T_PASS -> {
                engine.applyOnlinePass(o.optInt("seat", 0), silent = applyingResume)
            }
            Proto.T_GAME_OVER -> {
                val winner = o.optInt("winner", 0)
                val landlordWin = o.optBoolean("landlordWin", false)
                val all = o.optJSONArray("hands")
                val handsByLocal = MutableList(3) { emptyList<Card>() }
                if (all != null) {
                    for (seat in 0..2) {
                        val arr = all.optJSONArray(seat)
                        val local = if (mySeat >= 0) (seat - mySeat + 3) % 3 else seat
                        handsByLocal[local] = Proto.parseCards(arr)
                    }
                }
                engine.applyOnlineGameOver(winner, landlordWin, handsByLocal, silent = applyingResume)
            }
            Proto.T_QUALITY -> handleQuality(o)
            Proto.T_PING -> send(Proto.encode(Proto.T_PONG) { put("ts", o.optLong("ts", 0L)) })
            Proto.T_PONG -> {
                val sentAt = o.optLong("ts", 0L)
                if (sentAt > 0L) {
                    val rtt = (System.currentTimeMillis() - sentAt).toInt()
                    if (rtt in 1..9999) meter.onTcpRtt(rtt)
                }
            }
            Proto.T_ERROR -> listener.onToast(o.optString("msg", "操作失败"))
            Proto.T_END -> {
                manualClose = true
                val reason = o.optString("reason", "房间已关闭")
                closeInternal(sendBye = false)
                setState(State.IDLE, reason)
                listener.onHostClosed(reason)
            }
        }
    }

    private fun handleStart(o: JSONObject) {
        val startSeat = o.optInt("mySeat", mySeat)
        if (startSeat in 0..2) mySeat = startSeat
        o.optJSONArray("seats")?.let { applySeats(Proto.parseSeats(it)) }
        val hand = Proto.parseCards(o, "hand")
        val counts = IntArray(3) { 17 }
        o.optJSONArray("counts")?.let { arr ->
            for (i in 0 until minOf(3, arr.length())) counts[i] = arr.optInt(i, 17)
        }
        val bottom = Proto.parseCards(o, "bottom")
        val first = o.optInt("first", 0)
        val thinkMs = o.optLong("thinkMs", 5000L)
        inGame = true
        applyingResume = false
        engine.localActionSink = this
        engine.applyOnlineGameStart(
            mySeat, seatNames(), seatAi(), seatConnected(),
            hand, counts, bottom, first, thinkMs, silent = false
        )
        listener.onGameStarted()
        notifyRoom()
    }

    private fun handleResume(o: JSONObject) {
        applyingResume = true
        val seat = o.optInt("mySeat", mySeat)
        if (seat in 0..2) mySeat = seat
        o.optJSONArray("seats")?.let { applySeats(Proto.parseSeats(it)) }
        val hand = Proto.parseCards(o, "hand")
        val counts = IntArray(3) { 17 }
        o.optJSONArray("counts")?.let { arr ->
            for (i in 0 until minOf(3, arr.length())) counts[i] = arr.optInt(i, 17)
        }
        val bottom = Proto.parseCards(o, "bottom")
        val first = o.optInt("first", 0)
        val thinkMs = o.optLong("thinkMs", 5000L)
        inGame = true
        engine.localActionSink = this
        engine.applyOnlineGameStart(
            mySeat, seatNames(), seatAi(), seatConnected(),
            hand, counts, bottom, first, thinkMs, silent = true
        )
        listener.onToast("已重新连接，正在恢复对局…")
    }

    private fun applyRoom(room: JSONObject) {
        hostSeat = room.optInt("hostSeat", 0)
        inGame = room.optBoolean("inGame", false)
        room.optJSONArray("seats")?.let { applySeats(Proto.parseSeats(it)) }
    }

    private fun applySeats(list: List<SeatState>) {
        if (list.isEmpty()) return
        seats = list
    }

    private fun seatNames(): List<String> {
        val out = ArrayList<String>()
        for (i in 0..2) out.add(seats.firstOrNull { it.seat == i }?.name ?: Proto.defaultName(i))
        return out
    }

    private fun seatAi(): List<Boolean> {
        val out = ArrayList<Boolean>()
        for (i in 0..2) out.add(seats.firstOrNull { it.seat == i }?.isAI ?: (i != 0))
        return out
    }

    private fun seatConnected(): List<Boolean> {
        val out = ArrayList<Boolean>()
        for (i in 0..2) out.add(seats.firstOrNull { it.seat == i }?.connected ?: false)
        return out
    }

    private fun handleQuality(o: JSONObject) {
        val arr = o.optJSONArray("seats") ?: return
        for (seat in 0..2) {
            val p = arr.optJSONArray(seat) ?: continue
            remoteQuality[seat] = NetQuality(p.optInt(0, -1), p.optInt(1, -1))
        }
        emitQuality()
    }

    private fun emitQuality() {
        if (mySeat < 0) return
        val out = MutableList(3) { NetQuality(-1, -1) }
        // UDP 从未通时不把探测失败计为丢包（TCP 兜底测速仍可显示时延）
        val own = NetQuality(meter.rttMs, if (meter.udpAlive) meter.lossPct else 0)
        for (seat in 0..2) {
            val local = (seat - mySeat + 3) % 3
            val q = when (seat) {
                mySeat -> own
                0 -> own // 与主机同一条链路
                else -> remoteQuality[seat]
            }
            out[local] = q
        }
        listener.onQuality(out)
    }

    private fun notifyRoom() {
        listener.onRoomChanged(seats, hostSeat, inGame)
    }

    // ==================== 底层工具 ====================

    private fun send(json: String): Boolean {
        val w = writer ?: return false
        return try {
            synchronized(w) {
                w.write(json)
                w.write("\n")
                w.flush()
            }
            true
        } catch (_: Exception) {
            ui { onConnectionLost("发送失败，正在重连…") }
            false
        }
    }

    private fun setState(newState: State, message: String) {
        state = newState
        listener.onConnectionChanged(newState, message)
    }

    private fun ui(block: () -> Unit) = post(block)

    private fun closeSocketOnly() {
        try {
            reader?.close()
        } catch (_: Exception) {
        }
        try {
            writer?.close()
        } catch (_: Exception) {
        }
        try {
            socket?.close()
        } catch (_: Exception) {
        }
        reader = null
        writer = null
        socket = null
        scheduler?.shutdownNow()
        scheduler = null
        closeUdp()
    }

    private fun closeUdp() {
        try {
            udpSocket?.close()
        } catch (_: Exception) {
        }
        udpSocket = null
        udpThread = null
    }

    private fun closeInternal(sendBye: Boolean) {
        if (sendBye) send(Proto.encode(Proto.T_BYE))
        closeSocketOnly()
    }

    companion object {
        /**
         * 解析用户输入的房间地址：
         * - IPv4: 192.168.1.5:8866
         * - IPv6: [2408:xxxx::1]:8866（IPv6 必须加方括号，避免与端口分隔符冲突）
         * @return host to port，格式不合法返回 null
         */
        fun parseAddress(text: String): Pair<String, Int>? {
            val t = text.trim()
            if (t.isEmpty()) return null
            if (t.startsWith("[")) {
                val end = t.indexOf(']')
                if (end <= 1) return null
                val host = t.substring(1, end)
                val rest = t.substring(end + 1)
                if (!rest.startsWith(":")) return null
                val port = rest.substring(1).toIntOrNull() ?: return null
                if (port !in 1..65535) return null
                return host to port
            }
            val colon = t.lastIndexOf(':')
            if (colon <= 0) return null
            // 裸 IPv6（多个冒号）无法区分端口，提示用户使用 [地址]:端口
            if (t.count { it == ':' } > 1) return null
            val host = t.substring(0, colon).trim()
            val port = t.substring(colon + 1).trim().toIntOrNull() ?: return null
            if (host.isEmpty() || port !in 1..65535) return null
            return host to port
        }
    }
}
