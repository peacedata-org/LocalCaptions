package org.localcaptions.core

/** Session-local 50 ms hints, consumed in 250 ms hops with 500 ms lookahead. */
class G2Owner(session: String? = null) {
    private val liteGuests = session?.let { G2Guests(it) }
    // FULL supplies its own speaker IDs. Keep the glasses' wearer timeline across live mode switches.
    @Volatile var clusterGuests = true
    private val guests get() = if (clusterGuests) liteGuests else null

    fun speech(endSample: Long, fraction: Float, pcm: FloatArray, extract: (FloatArray) -> FloatArray?) {
        val end = endSample / 16
        val self = synchronized(this) {
            val batch = frames.subMap(end - 500, end).values
            if (batch.size == 10 && end - 500 > lastGap && end - 500 > lastUnknown)
                batch.count { it.first } / 10f else null
        }
        vad(endSample, fraction)
        if (self != null) guests?.accept(end, pcm, fraction, self, extract)
    }

    companion object { const val SELF = "g2:self" }
    private var lastGap = -1L
    private var lastUnknown = -1L
    private val frames = sortedMapOf<Long, Pair<Boolean, Boolean>>()
    private val turns = java.util.TreeMap<Long, Boolean>()
    private val missingRole = java.util.TreeMap<Long, Boolean>()
    private var next = 0L
    private var state: Boolean? = null
    private var pending = false
    private var lastSpeech = -1000L

    @Synchronized fun add(frame: ExternalFrame) {
        val at = frame.startSample / 16
        if (frame.gapBefore) lastGap = at
        if (frame.role == null) lastUnknown = at
        if (missingRole.lastEntry()?.value != (frame.role == null)) missingRole[at] = frame.role == null
        if (frame.gapBefore || turns.isEmpty()) {
            frames.clear()
            next = at
            state = null
            pending = false
            turns[at] = false
        }
        frames[at] = (frame.role == SpeakerRole.SELF) to ((frame.direction ?: 0) > 0)
    }

    @Synchronized fun vad(endSample: Long, fraction: Float) {
        val end = endSample / 16
        if (fraction < .25f) frames.subMap(end - 500, end).clear()
        while (next + 500 <= end) {
            val window = frames.subMap(next - 500, next + 500).values
            if (window.isNotEmpty()) {
                val role = window.count { it.first } * 2 - window.size
                val side = window.count { it.second } * 2 - window.size
                val owner = .4 * role >= .06 * kotlin.math.abs(side)
                if (state == null || (owner != state && pending)) {
                    turns[(next - if (pending) 350 else 100).coerceAtLeast(0)] = owner
                    state = owner
                }
                pending = owner != state
                lastSpeech = next
            } else if (next - lastSpeech > 500) {
                turns[next] = false
                state = null
                pending = false
            }
            next += 250
        }
        frames.headMap(next - 500).clear()
    }

    @Synchronized fun split(c: Caption, selfContact: String?, conversation: Boolean = false, wearer: Boolean = false): List<Caption> {
        val guests = this.guests
        fun owner(ms: Long) = if (missingRole.floorEntry(ms)?.value == true) wearer else turns.floorEntry(ms)?.value == true
        fun label(part: Caption, self: Boolean): Caption {
            if (conversation && part.overlap) return part.copy(speakerId = null, contactId = null, uncertain = true)
            if (conversation && !part.uncertain && part.contactId != null) {
                val mine = part.contactId == selfContact
                val missing = missingRole.floorEntry((part.startMs + part.endMs) / 2)?.value == true
                if (mine && missing) return part.copy(speakerId = SELF)
                if (mine != self) return part.copy(speakerId = null, contactId = null, uncertain = true)
            }
            val id = guests?.label(part, self)
            return when {
                id == SELF || (guests == null && self) -> part.copy(speakerId = SELF, contactId = part.contactId?.takeIf { it == selfContact && !part.uncertain && !part.overlap },
                    uncertain = false)
                guests != null -> {
                    val contact = part.contactId?.takeIf { it != selfContact && !part.uncertain && !part.overlap }
                    part.copy(speakerId = id ?: part.speakerId?.takeIf { contact != null }, contactId = contact,
                        uncertain = id == null && contact == null, overlap = false)
                }
                part.uncertain || part.overlap || part.speakerId == null || (selfContact != null && part.contactId == selfContact) ->
                    part.copy(speakerId = null, contactId = null, uncertain = true)
                else -> part
            }
        }
        val words = c.roleWords
        if (words.isEmpty()) return listOf(label(c, owner((c.startMs + c.endMs) / 2)))
        val parts = mutableListOf<Caption>()
        var first = 0
        var start = c.startMs
        var self = owner((words.first().startMs + words.first().endMs) / 2)
        for (i in 1..words.size) {
            val word = words.getOrNull(i)
            if (word != null && owner((word.startMs + word.endMs) / 2) == self) continue
            val end = if (word == null) c.endMs else (words[i - 1].endMs + word.startMs) / 2
            val part = if (first == 0 && word == null) c else c.copy(id = "${c.id}:role:$start", startMs = start, endMs = end,
                text = words.subList(first, i).joinToString(" ") { it.text }, roleWords = emptyList())
            parts.add(label(part, self))
            first = i
            start = end
            self = !self
        }
        return parts
    }
}
