package org.localcaptions.audio

/** Owned by one pipeline worker. G2 streams share weights, never session state. */
internal class SessionEngine<T : AutoCloseable> {
    private var model = ""
    var value: T? = null
        private set

    fun start(key: String, factory: () -> T): T {
        if (key != model) stop()
        return value ?: factory().also { model = key; value = it }
    }

    fun stop(keep: Boolean = false) {
        if (keep) return
        val old = value
        value = null
        old?.close()
    }
}
