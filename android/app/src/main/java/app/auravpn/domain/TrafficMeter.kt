package app.auravpn.domain

/** Turns cumulative byte counters from the tunnel into smoothed speeds. Never invents numbers: first sample yields null. */
class TrafficMeter(private val alpha: Double = 0.5) {
    private var lastRx = -1L; private var lastTx = -1L; private var lastT = -1L
    private var down = 0.0; private var up = 0.0; private var warm = false

    fun reset() { lastRx = -1; lastTx = -1; lastT = -1; warm = false; down = 0.0; up = 0.0 }

    fun update(rx: Long, tx: Long, nowMs: Long): Speed? {
        if (lastT < 0 || rx < lastRx || tx < lastTx || nowMs <= lastT) {   // first sample, counter reset, or clock oddity
            lastRx = rx; lastTx = tx; lastT = nowMs; warm = false; return null
        }
        val dt = (nowMs - lastT) / 1000.0
        val d = (rx - lastRx) / dt; val u = (tx - lastTx) / dt
        down = if (warm) alpha * d + (1 - alpha) * down else d
        up = if (warm) alpha * u + (1 - alpha) * up else u
        warm = true; lastRx = rx; lastTx = tx; lastT = nowMs
        return Speed(down.toLong(), up.toLong())
    }
}

object Format {
    fun bytes(b: Long): String = when {
        b < 1024 -> "$b B"
        b < 1024 * 1024 -> "%.1f KB".format(b / 1024.0)
        b < 1024L * 1024 * 1024 -> "%.1f MB".format(b / 1048576.0)
        else -> "%.2f GB".format(b / 1073741824.0)
    }
    fun rate(bps: Long): String = bytes(bps) + "/s"
    fun duration(sec: Long): String { val h = sec / 3600; val m = (sec % 3600) / 60; val s = sec % 60; return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%02d:%02d".format(m, s) }
}
