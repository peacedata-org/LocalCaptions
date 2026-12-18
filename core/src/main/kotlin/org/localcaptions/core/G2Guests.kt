package org.localcaptions.core

/** Single speaker-worker writer; readers only see complete, immutable assignments. */
internal class G2Guests(private val session: String) {
    private val audio = FloatArray(32000)
    private var filled = 0
    private var lastEnd = -1L
    private val vectors = mutableListOf<FloatArray>()
    private val times = mutableListOf<Long>()
    @Volatile private var labels = java.util.TreeMap<Long, Int>()

    fun accept(end: Long, pcm: FloatArray, extract: (FloatArray) -> FloatArray?) {
        if (end != lastEnd + 500) filled = 0
        lastEnd = end
        pcm.copyInto(audio, filled)
        filled += pcm.size
        if (filled < audio.size) return
        audio.copyOf().let { window ->
            audio.copyInto(audio, 0, 16000)
            filled = 16000
            val vector = extract(window) ?: return
            vectors.add(normalizeEmbedding(vector))
        }
        times.add(end - 1000)
        if (vectors.size >= 6 && vectors.size % 3 == 0) cluster()
    }

    fun speaker(ms: Long): String? {
        val snapshot = labels
        val nearest = listOfNotNull(snapshot.floorEntry(ms), snapshot.ceilingEntry(ms)).minByOrNull { kotlin.math.abs(ms - it.key) }
        return nearest?.takeIf { kotlin.math.abs(ms - it.key) <= 3000 }?.let { "$session:g2:${it.value + 1}" }
    }

    private fun cluster() {
        val mean = FloatArray(vectors.first().size)
        for (x in vectors) for (j in x.indices) mean[j] += x[j]
        if (mean.all { kotlin.math.abs(it) < 1e-8f }) return
        val centers = mutableListOf(normalizeEmbedding(mean))
        val assignment = IntArray(vectors.size)
        var chosen: IntArray? = null
        candidates@ for (k in 2..3) {
            centers.add(vectors.minBy { x -> centers.maxOf { cosine(it, x) } })
            for (iteration in 0 until 10) {
                var changed = false
                val sums = List(k) { FloatArray(mean.size) }
                for ((i, x) in vectors.withIndex()) {
                    val best = centers.indices.maxBy { cosine(centers[it], x) }
                    if (assignment[i] != best) changed = true
                    assignment[i] = best
                    for (j in x.indices) sums[best][j] += x[j]
                }
                if (!changed && iteration > 0) break
                for (i in centers.indices) {
                    if (assignment.none { it == i }) break@candidates
                    centers[i] = normalizeEmbedding(sums[i])
                }
            }
            // Do not turn isolated outliers into guests. A third voice needs sustained support.
            val minimum = if (k == 2) 2 else maxOf(3, vectors.size / 10)
            if (centers.indices.any { c -> assignment.count { it == c } < minimum }) break
            val separation = centers.indices.maxOf { i -> (0 until i).maxOfOrNull { cosine(centers[i], centers[it]) } ?: -1.0 }
            if (separation > (if (k == 2) .78 else .55)) break
            chosen = assignment.copyOf()
        }
        val best = chosen ?: return
        val overlap = Array(3) { IntArray(3) }
        for (i in times.indices) labels[times[i]]?.let { overlap[best[i]][it]++ }
        val ids = match(overlap)
        labels = java.util.TreeMap<Long, Int>().apply {
            for (i in times.indices) put(times[i], ids[best[i]])
        }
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
