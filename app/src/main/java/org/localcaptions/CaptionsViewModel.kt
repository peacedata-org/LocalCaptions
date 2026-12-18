package org.localcaptions

import android.app.Application
import androidx.lifecycle.AndroidViewModel

// Main thread only. Activity and foreground service release their leases independently.
internal class SharedRuntime<T : Any>(private val close: (T) -> Unit) {
    private var current: T? = null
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

internal val captions = SharedRuntime(CaptionRuntime::close)

class CaptionsViewModel(app: Application) : AndroidViewModel(app) {
    private val runtime = captions.acquire { CaptionRuntime(app) }
    val state = runtime.state
    var debugInputWav by runtime::debugInputWav
    fun actions(requestMicrophone: (() -> Unit) -> Unit) = runtime.actions(requestMicrophone)
    fun showError(message: String) = runtime.showError(message)
    fun autoStart() = runtime.autoStart()
    fun onForeground() = runtime.onForeground()
    fun onBackground() = runtime.onBackground()
    override fun onCleared() = captions.release()
}
