package org.localcaptions.core

/** Returns this contact's retained profiles. Fresh IDs ensure a history rebind never moves an aggregate. */
fun retainedProfiles(existing: List<VoiceProfile>, sample: VoiceProfile, cap: Int = 8): List<VoiceProfile> {
    require(sample.quality.usable && existing.none { it.id == sample.id })
    val own = existing.filter { it.contactId == sample.contactId }
    fun score(p: VoiceProfile) = p.takeIf { it.quality.usable }?.similarity(sample) ?: Double.NEGATIVE_INFINITY
    val nearest = own.maxByOrNull(::score)
    if (own.count { score(it).isFinite() } >= 2 && existing.any { it.contactId != sample.contactId && score(it) > score(nearest!!) }) return own
    val kept = own.toMutableList()
    fun merge(a: VoiceProfile, b: VoiceProfile) {
        val x = a.embedding; val y = b.embedding
        val duration = a.quality.cleanSpeechMs + b.quality.cleanSpeechMs
        val weight = a.quality.cleanSpeechMs.toDouble() / duration
        for (i in x.indices) x[i] = (weight*x[i] + (1-weight)*y[i]).toFloat()
        kept.remove(a); kept.remove(b)
        try { kept += VoiceProfile(contactId = sample.contactId, modelId = a.modelId, modelVersion = a.modelVersion,
            embedding = x, quality = ProfileQuality(duration), createdAt = maxOf(a.createdAt, b.createdAt)) }
        finally { x.fill(0f); y.fill(0f) }
    }
    kept += sample
    if (nearest != null && score(nearest) > .93) merge(nearest, sample)
    while (kept.size > cap) {
        val pair = kept.flatMapIndexed { i, a -> kept.drop(i+1).mapNotNull { b ->
            a.similarity(b)?.takeIf { it > -.999999 }?.let { Triple(a, b, it) }
        } }.maxByOrNull { it.third } ?: return own // No compatible pair: never average different models.
        merge(pair.first, pair.second)
    }
    return kept
}
