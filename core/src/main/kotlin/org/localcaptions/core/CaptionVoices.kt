package org.localcaptions.core

/** Speaker-worker state. Never join PCM across a queue gap or a speaker-mode change. */
internal class CaptionVoices(private val scoring: CaptionScoring = CaptionScoring()) {
    private val audio = PcmRingBuffer()
    private var previous: Pair<FloatArray, Caption>? = null
    // Online Viterbi: only the last strictly confirmed contact can compete with
    // stranger. Keep the path-score lead, not a growing history of embeddings.
    private var anchor: String? = null
    private var lead = 0f
    private var anchorEnd = 0L
    var endMs = 0L
        private set

    fun clear() {
        audio.clear()
        previous?.first?.fill(0f)
        previous = null
        anchor = null
        endMs = 0
    }

    fun append(chunk: AudioChunk) {
        if (chunk.startMs != endMs) clear()
        audio.append(chunk)
        endMs = chunk.endMs
    }

    fun attribute(result: AsrResult, extract: (FloatArray) -> FloatArray?,
        match: (FloatArray) -> ContactMatch?, candidate: (Long, String) -> Unit = { _, _ -> },
        resolve: (LiteWindow.Decision.Evidence) -> String?): List<Caption>? {
        val pcm = audio.latest(endMs - result.startMs + 1) ?: return null
        if (pcm.startSample > result.startMs * 16 || result.endMs > endMs) return null
        fun vector(a: Long, b: Long): FloatArray? {
            val start = (a * 16 - pcm.startSample).toInt()
            val end = (b * 16 - pcm.startSample).toInt()
            return extract(pcm.pcm.copyOfRange(start, end))
        }
        val words = result.words
        fun boundary(i: Int) = if (i == 0) result.startMs else words[i].startMs
        val cuts = mutableListOf(0)
        var group = 0
        var prior: FloatArray? = null
        for (i in 1..words.size) {
            val end = words.getOrNull(i)?.startMs ?: result.endMs
            if (end - boundary(group) < 1200 || i < words.size && result.endMs - end < 1200) continue
            if (group == 0 && i == words.size) break
            val v = vector(boundary(group), end) ?: return null
            if (prior != null && cosine(prior, v) < .42) cuts.add(group)
            prior = v
            group = i
        }
        cuts.add(words.size)
        return cuts.zipWithNext { i, j ->
            val a = boundary(i)
            val b = if (j == words.size) result.endMs else boundary(j)
            val text = if (cuts.size == 2) result.text else words.subList(i, j).joinToString(" ") { it.text }
            val caption = Caption("${result.segmentId}:$i", a, b, text, isFinal = true)
            if (b - a < 700) return@zipWithNext caption
            val v = vector(a, b) ?: return@zipWithNext caption
            if (b - a < 1200) {
                val id = previous?.takeIf { (u, p) ->
                    p.contactId == null && a - p.endMs in 0..400 && cosine(u, v) >= .65
                }?.second?.speakerId
                return@zipWithNext caption.copy(speakerId = id)
            }
            val threshold = scoring.threshold(b - a)
            val name = if (b - a < 1500) null else match(v)?.takeIf { whole ->
                val mid = (a + b) / 2
                val continuing = anchor == whole.contactId && a - anchorEnd in 0..800
                val cost = scoring.switchCost / 100f
                val allowance = if (continuing) minOf(lead, cost) else 0f
                if (whole.acceptanceScore < threshold - allowance || whole.margin < .16f) return@takeIf false
                val weakest = listOf(vector(a, mid), vector(mid, b)).minOf { half ->
                    half?.let(match)?.takeIf { it.contactId == whole.contactId }?.acceptanceScore ?: -1f
                }
                if (scoring.edge > 0) {
                    val width = minOf(scoring.edgeMs, (b - a) / 2)
                    fun consistent(start: Long): Boolean {
                        val m = vector(start, start + width)?.let(match) ?: return false
                        return m.contactId == whole.contactId && m.cosineSimilarity >= scoring.edge / 100f
                    }
                    if (!consistent(a) || !consistent(b - width)) return@takeIf false
                }
                if (whole.acceptanceScore >= threshold + .02f && weakest >= threshold - .10f) candidate(a, whole.contactId)
                val emission = minOf(whole.acceptanceScore - threshold, weakest - (threshold - .08f))
                // Difference of the two max-plus recurrences, stranger emission = 0.
                lead = if (continuing) lead.coerceIn(-cost, cost) + emission else cost + emission
                emission >= 0f || continuing && lead >= 0f
            }?.contactId
            if (scoring.switchCost > 0) {
                anchor = name
                if (name == null) lead = 0f
                anchorEnd = b
            }
            val id = resolve(LiteWindow.Decision.Evidence(SpeechSpan(a, b), v, b - a, name, true, true))
            caption.copy(speakerId = id, contactId = name).also { previous = v to it }
        }
    }
}
