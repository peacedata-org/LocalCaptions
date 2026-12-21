package org.localcaptions.core

import kotlin.math.exp

/** Optional one-time wearer calibration anchor (frozen embedding + close-talk RMS baseline). */
data class WearerCalibration(val embedding: FloatArray, val rmsDb: Double) {
    override fun equals(other: Any?): Boolean = other is WearerCalibration &&
        rmsDb == other.rmsDb && embedding.contentEquals(other.embedding)
    override fun hashCode(): Int = 31 * embedding.contentHashCode() + rmsDb.hashCode()
}

/** [floor]: a stranger's expected similarity. [sure]: posterior needed to show a name. */
data class NameTracking(
    val floor: Float = .45f,
    val sure: Float = .99f,
    val guardMs: Long = 0,
    val useHybrid: Boolean = false,
    val glassesMode: Boolean = false,
    val hideWearer: Boolean = false,
    val emissionLagMs: Long = 0,
    val uncertainHoldMs: Long = 0,
    val wearerCalibration: WearerCalibration? = null,
    val verifyPoolTh: Double = 0.68,
    val verifySegTh: Double = 0.48,
    val directVeto: Float = 0.35f,
    val trackJoin: Double = 0.48,
    val trackNewMax: Double = 0.34,
) {
    companion object {
        const val REDIMNET_MODEL = "redimnet2-b3"

        /** Model-specific thresholds: ReDimNet2-B3 produces lower raw cosines than CAM++. */
        fun forModel(
            modelId: String,
            useHybrid: Boolean = true,
            glassesMode: Boolean = false,
            hideWearer: Boolean = false,
            emissionLagMs: Long = 0,
            uncertainHoldMs: Long = 0,
            wearerCalibration: WearerCalibration? = null,
        ): NameTracking = if (modelId == REDIMNET_MODEL) {
            NameTracking(
                floor = 0.40f,
                useHybrid = useHybrid,
                glassesMode = glassesMode,
                hideWearer = hideWearer,
                emissionLagMs = emissionLagMs,
                uncertainHoldMs = uncertainHoldMs,
                wearerCalibration = wearerCalibration,
                verifyPoolTh = 0.65,
                verifySegTh = 0.45,
                directVeto = 0.30f,
                trackJoin = 0.45,
                trackNewMax = 0.34,
            )
        } else {
            NameTracking(
                useHybrid = useHybrid,
                glassesMode = glassesMode,
                hideWearer = hideWearer,
                emissionLagMs = emissionLagMs,
                uncertainHoldMs = uncertainHoldMs,
                wearerCalibration = wearerCalibration,
            )
        }
    }
}

/**
 * Who is speaking, per 100 ms: one short voice reading every 500 ms, smoothed by a small HMM over
 * the contacts and "stranger". A step is decided once, [LAG] steps later, and never changes.
 */
internal class VoiceTrack(private val tuning: NameTracking) : VoiceTracker {
    override val settleMs: Long get() = SETTLE_MS
    private class Step(val filtered: DoubleArray, val evidence: DoubleArray)
    /** [name] is safe to show; [leaning] is only the likelier explanation. */
    private class Label(val name: String?, val leaning: String?)

    private val audio = FloatArray(WINDOW)
    private var filled = 0
    private var sinceReading = 0
    private var people = emptyList<String>()
    private val open = ArrayDeque<Step>()
    private val labels = ArrayDeque<Label>()
    private var firstLabel = 0L
    private var endMs = 0L

    @Synchronized override fun clear() {
        audio.fill(0f); filled = 0; sinceReading = 0; people = emptyList(); open.clear(); labels.clear(); last = null
    }

    override fun accept(
        chunk: AudioChunk,
        contacts: List<String>,
        profiles: Map<String, List<FloatArray>>,
        ownerId: String?,
        extract: (FloatArray) -> FloatArray?,
    ): Boolean = accept(chunk, contacts) { pcm ->
        extract(pcm)?.let { v -> FloatArray(contacts.size) { i -> profiles.getValue(contacts[i]).maxOf { cosine(it, v) }.toFloat() } }
    }

    /** Returns true when new steps were decided. [score] gives the best similarity per contact. */
    fun accept(chunk: AudioChunk, contacts: List<String>, score: (FloatArray) -> FloatArray?): Boolean {
        if (chunk.startMs != endMs || contacts != people) { clear(); people = contacts }
        endMs = chunk.endMs
        if (contacts.isEmpty()) return false
        var changed = false
        var offset = 0
        while (offset < chunk.pcm.size) {
            val n = minOf(chunk.pcm.size - offset, HOP - sinceReading)
            audio.copyInto(audio, 0, n, WINDOW)
            chunk.pcm.copyInto(audio, WINDOW - n, offset, offset + n)
            offset += n; filled += n; sinceReading += n
            if (sinceReading < HOP) continue
            sinceReading = 0
            if (filled < WINDOW) continue
            val audible = audio.sumOf { (it * it).toDouble() } >= WINDOW * .003 * .003
            val centre = (chunk.startMs + offset / 16 - WINDOW / 32) / STEP_MS
            // The slow part runs unlocked: captions must never wait for the voice model.
            advance(centre, if (audible) score(audio.copyOf()) else null)
            changed = true
        }
        return changed
    }

    @Synchronized private fun advance(centre: Long, similarity: FloatArray?) {
        if (similarity != null && similarity.size != people.size) return // Cleared meanwhile.
        // The first reading also covers the half window before its centre.
        val gap = if (labels.isEmpty() && open.isEmpty()) WINDOW / 32 / STEP_MS.toInt() else HOP / 16 / STEP_MS.toInt() - 1
        if (labels.isEmpty() && open.isEmpty()) firstLabel = centre - gap
        repeat(gap) { push(null) }
        push(similarity)
        while (open.size > LAG) decide()
    }

    /** End of audio: decide the rest with the evidence there is. */
    @Synchronized override fun flush() { while (open.isNotEmpty()) decide() }

    override fun name(start: Long, end: Long) = over(start - tuning.guardMs, end + tuning.guardMs) { it.name }
    override fun leaning(start: Long, end: Long) = over(start, end) { it.leaning }

    /** A single Nemotron turn may include pauses. Require a majority of settled, high-confidence
     * steps and reject even a weak preference for a different contact anywhere in the turn. */
    @Synchronized override fun fullName(start: Long, end: Long): String? {
        val first = (start / STEP_MS - firstLabel).toInt()
        val last = ((end - 1) / STEP_MS - firstLabel).toInt()
        if (first < 0 || last >= labels.size || last < first) return null
        var candidate: String? = null
        var votes = 0
        for (i in first..last) {
            val step = labels[i]
            val person = step.leaning ?: continue
            if (candidate != null && candidate != person) return null
            candidate = person
            if (step.name != null) votes++
        }
        return candidate?.takeIf { votes * STEP_MS >= 500 && votes * 2 > last - first + 1 }
    }

    @Synchronized private fun over(start: Long, end: Long, value: (Label) -> String?): String? {
        val first = (start / STEP_MS - firstLabel).toInt()
        val last = ((end - 1) / STEP_MS - firstLabel).toInt()
        if (first < 0 || last >= labels.size || last < first) return null
        val id = value(labels[first]) ?: return null
        return id.takeIf { (first..last).all { i -> value(labels[i]) == id } }
    }

    private fun push(similarity: FloatArray?) {
        val n = people.size + 1 // The last state is "stranger".
        val evidence = DoubleArray(n) { i ->
            if (similarity == null || i == people.size) 1.0 else exp(SHARPNESS * (similarity[i] - tuning.floor).toDouble())
        }
        val before = open.lastOrNull()?.filtered ?: last ?: DoubleArray(n) { 1.0 / n }
        open.addLast(Step(normalized(DoubleArray(n) { i -> moved(before, i) * evidence[i] }), evidence))
    }

    private var last: DoubleArray? = null

    private fun decide() {
        var back = DoubleArray(people.size + 1) { 1.0 }
        for (i in minOf(LAG, open.size - 1) downTo 1) {
            val ahead = DoubleArray(back.size) { open[i].evidence[it] * back[it] }
            back = normalized(DoubleArray(back.size) { moved(ahead, it) })
        }
        val step = open.removeFirst()
        last = step.filtered
        val p = normalized(DoubleArray(back.size) { step.filtered[it] * back[it] })
        val best = p.indices.maxBy { p[it] }
        val id = people.getOrNull(best)
        labels.addLast(Label(id.takeIf { p[best] >= tuning.sure }, id))
        if (labels.size > 600) { labels.removeFirst(); firstLabel++ }
    }

    // The transition matrix is symmetric, so this serves both directions.
    private fun moved(p: DoubleArray, to: Int): Double {
        val other = (1 - STAY) / people.size
        return p[to] * STAY + (p.sum() - p[to]) * other
    }

    private fun normalized(p: DoubleArray): DoubleArray { val s = p.sum(); return DoubleArray(p.size) { p[it] / s } }

    companion object {
        /** A word this far behind the live edge has its final label. */
        const val SETTLE_MS = 2000L
        private const val WINDOW = 16_000
        private const val HOP = 8_000
        private const val STEP_MS = 100L
        private const val LAG = 10
        private const val STAY = .995
        private const val SHARPNESS = 20.0
    }
}
