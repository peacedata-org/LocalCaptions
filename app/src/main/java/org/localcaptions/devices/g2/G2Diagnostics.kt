package org.localcaptions.devices.g2

/** Per socket, guarded by G2Bridge.lock. No caption or audio storage. */
internal class G2Diagnostics(val conn: Long) {
    private var rx = 0L
    private var tx = 0L
    var dropped = 0L
    var gaps = 0L
    private var lastRx: Long? = null
    private var lastTx: Long? = null
    private var lastAck: Long? = null
    private var report: G2Ack? = null
    private var sentId = 0

    fun received(now: Long) {
        rx++
        lastRx = now
    }

    fun wire(snapshot: String): String = "{\"diagId\":${nextId()}," + snapshot.substring(1)

    private fun nextId() = if (sentId == Int.MAX_VALUE) sentId else sentId + 1

    fun sent(now: Long) {
        sentId = nextId()
        tx++
        lastTx = now
    }

    fun acknowledge(value: G2Ack, now: Long) {
        if (value.ack !in (report?.ack ?: 1)..sentId) return
        report = value
        lastAck = now
    }

    fun stats(now: Long): String {
        fun age(time: Long?) = time?.let { (now - it) / 1_000_000 } ?: -1L
        val r = report
        return "G2 stats conn=$conn rx=$rx tx=$tx dropped=$dropped gap=$gaps" +
            " lastRxMs=${age(lastRx)} lastTxMs=${age(lastTx)} sentId=$sentId" +
            " ack=${r?.ack ?: -1} ackAgeMs=${age(lastAck)} frames=${r?.frames ?: -1}" +
            " retries=${r?.retries ?: -1} displayErrors=${r?.displayErrors ?: -1} visible=${r?.visible ?: "unknown"}"
    }
}
