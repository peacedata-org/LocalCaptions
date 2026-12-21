package org.localcaptions

import android.app.Application
import androidx.lifecycle.AndroidViewModel

// Main thread only. Activity and foreground service release their leases independently.
internal class SharedRuntime<T : Any>(private val close: (T) -> Unit) {
    var current: T? = null
        private set
    private var owners = 0

    fun acquire(create: () -> T): T {
        val runtime = current ?: create().also { current = it }
        owners++
        return runtime
    }

    fun release() {
        check(owners > 0)
        if (--owners == 0) {
            val runtime = checkNotNull(current)
            current = null
            close(runtime)
        }
    }
}

// A replacement Activity can resume before the previous one's onStop reaches the shared runtime.
internal class ForegroundOwner {
    @Volatile private var current: Any? = null
    val visible get() = current != null
    fun resume(owner: Any) { current = owner }
    fun stop(owner: Any): Boolean {
        if (owner !== current) return false
        current = null
        return true
    }
}

internal val captions = SharedRuntime(CaptionRuntime::close)

class CaptionsViewModel(app: Application) : AndroidViewModel(app) {
    private val runtime = captions.acquire { CaptionRuntime(app) }
    val state = runtime.state
    suspend fun report(minutes: Int, parts: Set<org.localcaptions.data.ReportPart>) = runtime.report(minutes, parts)
    var debugInputWav by runtime::debugInputWav
    fun actions(requestMicrophone: (() -> Unit) -> Unit) = runtime.actions(requestMicrophone)
    fun showError(message: String) = runtime.showError(message)
    val blockAutoMic get() = runtime.blockAutoMic
    private var awaitingPlayback = false
    fun requestPlayback(): Boolean {
        if (awaitingPlayback || !runtime.preparePlayback()) return false
        awaitingPlayback = true
        return true
    }
    fun consumePlaybackRequest() = awaitingPlayback.also { awaitingPlayback = false }
    fun enableBackgroundReport() = runtime.enableBackgroundReport()
    fun autoStart() = runtime.autoStart()
    fun disablePhoneBackground() = runtime.releasePhoneService()
    fun startPhone(activity: MainActivity) = runtime.startPhone(activity)
    private val owner = Any()
    fun onForeground() = runtime.onForeground(owner)
    fun onBackground() = runtime.onBackground(owner)
    override fun onCleared() = captions.release()
}
