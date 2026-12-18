package org.localcaptions.core

/** Only guest-only windows train centroids. Boundary probes vote but never train. */
internal class G2Guests(private val session: String) {
    private class Window(val at: Long, val x: FloatArray, val weight: Int, val train: Boolean)
    private class Vote(val at: Long, val id: Int, val weight: Double)
    private val audio = FloatArray(32000)
    private val speech = FloatArray(4)
    private val owner = FloatArray(4)
    private var filled = 0
    private var lastEnd = -1L
    private val windows = mutableListOf<Window>()
    private val training = mutableListOf<Window>()
    private var centers = emptyList<FloatArray>()
    private var stableIds = IntArray(0)
    @Volatile private var votes = emptyList<Vote>()

    fun accept(end: Long, pcm: FloatArray, vad: Float, self: Float, extract: (FloatArray) -> FloatArray?) {
        if (end != lastEnd + 500) filled = 0
        lastEnd = end
        audio.copyInto(audio, 0, 8000)
        pcm.copyInto(audio, 24000)
        speech.copyInto(speech, 0, 1); speech[3] = vad
        owner.copyInto(owner, 0, 1); owner[3] = self
        filled = minOf(filled + 1, 4)
        if (filled < 2) return
        fun average(data: FloatArray, n: Int) = (4 - n..3).sumOf { data[it].toDouble() } / n
        val clean = (filled downTo 2).firstOrNull { average(owner, it) == 0.0 && average(speech, it) >= .4 }
        val n = clean ?: filled
        if (average(owner, n) > .5 || average(speech, n) < .1) return
        val x = extract(audio.copyOfRange((4 - n) * 8000, audio.size)) ?: return
        val window = Window(end - n * 250L, normalizeEmbedding(x), n, clean != null)
        windows.add(window)
        if (window.train) {
            training.add(window)
            if (training.size >= 40) cluster()
        } else if (centers.isNotEmpty()) votes = votes + vote(window)
    }

    // Accessed only under G2Owner.split's lock. Keep frozen decisions, not audio.
    private class Display(val position: Int, var id: String?, var changes: Int = 0)
    private val shown = mutableMapOf<String, Display>()

    fun label(card: Caption, self: Boolean): String? {
        val old = shown[card.id]
        if (old != null && (old.changes >= 2 || shown.size - old.position > 48)) return old.id
        val id = if (self) G2Owner.SELF else speaker(card.startMs, card.endMs, old?.id)
        if (old == null) shown[card.id] = Display(shown.size, id)
        else if (old.id != id) {
            old.id = id
            old.changes++
        }
        return id
    }

    fun speaker(start: Long, end: Long, current: String? = null): String? {
        val snapshot = votes
        if (snapshot.isEmpty()) return null
        val scores = DoubleArray(3)
        val index = snapshot.binarySearchBy(start - 501) { it.at }.let { if (it < 0) -it - 1 else it + 1 }
        for (i in index until snapshot.size) {
            val vote = snapshot[i]
            if (vote.at >= end + 500) break
            scores[vote.id] += vote.weight
        }
        val best = if (scores.any { it > 0 }) scores.indices.maxBy { scores[it] } else {
            val mid = (start + end) / 2
            listOfNotNull(snapshot.getOrNull(index - 1), snapshot.getOrNull(index)).minBy { kotlin.math.abs(mid - it.at) }.id
        }
        val id = "$session:g2:${best + 1}"
        // A nearest-window fallback can seed a label, never overturn one.
        if (current != null && current != id && scores[best] <= .60 * scores.sum()) return current
        return id
    }

    private fun vote(window: Window): Vote {
        if (centers.size == 1) return Vote(window.at, stableIds[0], window.weight.toDouble())
        val similarities = DoubleArray(centers.size) { cosine(window.x, centers[it]) }
        val best = similarities.indices.maxBy { similarities[it] }
        val margin = similarities[best] - similarities.indices.filter { it != best }.maxOf { similarities[it] }
        return Vote(window.at, stableIds[best], margin * window.weight)
    }

    // Seed on the dominant direction of variation, not the most extreme outlier.
    private fun cluster() {
        val size = training.first().x.size
        val mean = FloatArray(size)
        var total = 0
        for (w in training) {
            total += w.weight
            for (j in mean.indices) mean[j] += w.weight * w.x[j]
        }
        for (j in mean.indices) mean[j] = mean[j] / total
        var axis = FloatArray(size) { training.first().x[it] - mean[it] }
        repeat(10) {
            val next = FloatArray(size)
            val offset = cosine(mean, axis)
            for (w in training) {
                val scale = ((cosine(w.x, axis) - offset) * w.weight).toFloat()
                for (j in next.indices) next[j] += scale * (w.x[j] - mean[j])
            }
            if (cosine(next, next) < 1e-14) return
            axis = normalizeEmbedding(next)
        }
        val offset = cosine(mean, axis)
        var groups = IntArray(training.size) { if (cosine(training[it].x, axis) > offset) 1 else 0 }
        // A two-way fit also divides a monologue. Keep its dominant ID until
        // the split is acoustically distinct, and keep admitting new speech.
        var chosen = listOf(normalizeEmbedding(mean))
        for (k in 2..3) {
            var candidate = emptyList<FloatArray>()
            for (iteration in 0 until 20) {
                val sums = List(k) { FloatArray(size) }
                for ((i, w) in training.withIndex()) {
                    val sum = sums[groups[i]]
                    for (j in sum.indices) sum[j] += w.weight * w.x[j]
                }
                if (sums.any { cosine(it, it) < 1e-14 }) break
                candidate = sums.map(::normalizeEmbedding)
                var changed = false
                for ((i, w) in training.withIndex()) {
                    val best = candidate.indices.maxBy { cosine(w.x, candidate[it]) }
                    if (best != groups[i]) { groups[i] = best; changed = true }
                }
                if (!changed) break
            }
            if (candidate.isEmpty()) break
            val separation = candidate.indices.maxOf { i -> (0 until i).maxOfOrNull { cosine(candidate[i], candidate[it]) } ?: -1.0 }
            if (separation > (if (k == 2) .78 else .52)) break
            if (candidate.indices.any { c -> groups.count { it == c } < (if (k == 2) 3 else training.size / 8) }) break
            chosen = candidate
            if (k == 2) {
                // Split a coherent residual group, never promote a lone outlier.
                val seed = training.indices.minBy { cosine(training[it].x, candidate[groups[it]]) }
                val third = training.indices.filter {
                    cosine(training[it].x, training[seed].x) > cosine(training[it].x, candidate[groups[it]])
                }
                if (third.size < training.size / 8) break
                for (i in third) groups[i] = 2
            }
        }
        val overlap = Array(3) { IntArray(3) }
        for ((i, old) in votes.withIndex()) if (windows[i].train) {
            val group = chosen.indices.maxBy { cosine(windows[i].x, chosen[it]) }
            overlap[group][old.id]++
        }
        stableIds = match(overlap)
        centers = chosen
        votes = windows.map(::vote)
    }

    // Hungarian shortest augmenting paths, minimizing negative shared-window counts.
    private fun match(weights: Array<IntArray>): IntArray {
        val u = IntArray(4)
        val v = IntArray(4)
        val row = IntArray(4)
        val from = IntArray(4)
        for (i in 1..3) {
            row[0] = i
            var j = 0
            val used = BooleanArray(4)
            val costs = IntArray(4) { Int.MAX_VALUE }
            do {
                used[j] = true
                val r = row[j]
                var next = 0
                for (c in 1..3) if (!used[c]) {
                    val cost = -weights[r - 1][c - 1] - u[r] - v[c]
                    if (cost < costs[c]) { costs[c] = cost; from[c] = j }
                    if (costs[c] < costs[next]) next = c
                }
                val delta = costs[next]
                for (c in 0..3) if (used[c]) { u[row[c]] += delta; v[c] -= delta } else costs[c] -= delta
                j = next
            } while (row[j] != 0)
            do {
                val prev = from[j]
                row[j] = row[prev]
                j = prev
            } while (j != 0)
        }
        return IntArray(3) { i -> (1..3).first { row[it] == i + 1 } - 1 }
    }
}
