package org.localcaptions

import org.junit.Assert.*
import org.junit.Test

class SharedRuntimeTest {
    @Test fun clearingViewModelKeepsServiceAndReusesModels() {
        var closed = 0
        val shared = SharedRuntime<Any> { closed++ }
        val activity = shared.acquire { Any() }
        val service = shared.acquire { error("loaded twice") }
        shared.release() // ViewModel.onCleared
        assertEquals(0, closed)
        assertSame(activity, service)
        assertSame(service, shared.acquire { error("reloaded on recreation") })
        shared.release() // service stopped
        assertEquals(0, closed)
        shared.release()
        assertEquals(1, closed)
    }
}
