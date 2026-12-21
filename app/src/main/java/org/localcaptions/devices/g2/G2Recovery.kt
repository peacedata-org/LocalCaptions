package org.localcaptions.devices.g2

/** Only live conversation PCM arms the fallback. Silence still arrives in frames. */
internal class G2Recovery {
    private var armed = false
    var phone = false
        private set
    fun frame() { armed = true; phone = false }
    fun suspendCapture() { armed = false; phone = false }
    fun takeOver(ageMs: Long?, listening: Boolean, blocked: Boolean): Boolean {
        if (!armed || phone || !listening || blocked || (ageMs != null && ageMs < 1200)) return false
        phone = true
        return true
    }
}
