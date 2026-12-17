package org.localcaptions.core

/** Session-only evidence. A slot can contain multiple people, so never bind it unconditionally. */
internal class SlotPromotion {
    private class Track(size: Int) {
        val sum = FloatArray(size)
        val candidates = linkedMapOf<String, String>()
        var count = 0
        var until = 0L
        var name: String? = null
        var disagreements = 0
    }
    private val tracks = mutableMapOf<String, Track>()

    fun clear() {
        tracks.values.forEach { it.sum.fill(0f) }
        tracks.clear()
    }

    fun observe(card: Caption, vector: FloatArray, candidate: String?, store: SessionCaptionStore, match: (FloatArray) -> ContactMatch?) {
        val slot = card.speakerId ?: return
        if (store.binding(slot) != null) return
        val track = tracks.getOrPut(slot) { Track(vector.size) }
        if (card.startMs < track.until || track.sum.size != vector.size || track.disagreements >= 2) return
        track.until = card.endMs
        val weight = minOf(card.endMs - card.startMs, 4000).toFloat()
        val unit = normalizeEmbedding(vector)
        for (i in unit.indices) track.sum[i] += unit[i] * weight
        track.count++
        val name = track.name
        if (name != null) {
            val segment = match(vector)
            track.disagreements = if (segment?.contactId == name && segment.cosineSimilarity >= .60f) 0
                else track.disagreements + 1
            if (track.disagreements >= 2) {
                store.relabel(slot, track.candidates.filterValues { it == name }.keys, name, null)
                track.candidates.clear()
                return
            }
        }
        if (card.contactId == null && candidate != null) {
            track.candidates[card.id] = candidate
            if (track.candidates.size > 600) track.candidates.remove(track.candidates.keys.first())
        }
        if (track.count < 3) return
        val promoted = name ?: match(track.sum)?.takeIf { it.cosineSimilarity >= .88f && it.margin >= .16f }
            ?.contactId ?: return
        track.name = promoted
        if (name == null) store.relabel(slot, track.candidates.filterValues { it == promoted }.keys, null, promoted)
        else if (candidate == name && card.contactId == null) store.relabel(slot, setOf(card.id), null, name)
    }
}
