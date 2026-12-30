package com.doudizhu.game.net

/**
 * 时延/丢包统计器（UDP 探测窗口）：
 * - 每秒发起一次探测；未在规定时间内收到回包记为丢包；
 * - 保留最近 10 次结果计算丢包率；
 * - UDP 长期不可用时由调用方改用 TCP 往返时延兜底（仅更新 rtt，不计丢包）。
 */
class LatencyMeter {

    private val lock = Any()
    private var seqCounter = 0
    private var pendingSeq = -1
    private var pendingAt = 0L
    private val window = ArrayDeque<Boolean>()

    @Volatile
    var rttMs: Int = -1
        private set

    @Volatile
    var lossPct: Int = 0
        private set

    /** UDP 是否至少成功过一次（用于决定是否退化为 TCP 测速） */
    @Volatile
    var udpAlive: Boolean = false
        private set

    fun nextProbe(): Int = synchronized(lock) {
        if (pendingSeq >= 0) pushResult(false)
        seqCounter = (seqCounter + 1) and 0x7FFFFFFF
        pendingSeq = seqCounter
        pendingAt = System.currentTimeMillis()
        seqCounter
    }

    fun onPong(seq: Int) {
        synchronized(lock) {
            if (seq != pendingSeq) return
            val rtt = (System.currentTimeMillis() - pendingAt).toInt().coerceIn(1, 9999)
            rttMs = rtt
            udpAlive = true
            pushResult(true)
            pendingSeq = -1
        }
    }

    /** 探测超时（由周期任务调用）：记为丢包 */
    fun checkTimeout() {
        synchronized(lock) {
            if (pendingSeq >= 0 && System.currentTimeMillis() - pendingAt > 2500L) {
                pushResult(false)
                pendingSeq = -1
            }
        }
    }

    /** TCP 兜底时延：仅在 UDP 从未成功时使用 */
    fun onTcpRtt(rtt: Int) {
        if (!udpAlive) rttMs = rtt.coerceIn(1, 9999)
    }

    /** 断线时清空窗口，避免重连后丢包率仍显示历史值 */
    fun reset() {
        synchronized(lock) {
            window.clear()
            pendingSeq = -1
            rttMs = -1
            lossPct = 0
            udpAlive = false
        }
    }

    private fun pushResult(ok: Boolean) {
        window.addLast(ok)
        while (window.size > 10) window.removeFirst()
        var lost = 0
        for (b in window) if (!b) lost++
        lossPct = lost * 10
    }
}
