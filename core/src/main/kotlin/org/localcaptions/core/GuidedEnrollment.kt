package org.localcaptions.core

// Everyday stressed vowels (including ы in сыр, э in это) and reduced unstressed syllables;
// ш/щ/ж/ч/ц/с, р/л/м/н and voiced/voiceless stops. Numbers, question and exclamation vary pitch.
val enrollmentPhrases = listOf(
    "Утром я люблю пить чай у окна.",
    "Ты возьмёшь на рынок сумку и кошелёк?",
    "Давай купим сыр, хлеб и два лимона.",
    "На улице свежо, а солнце уже греет!",
    "К ужину я сварю щи и накрою на стол.",
    "Это наш дом, мы живём на третьем этаже.",
)

fun acceptsEnrollmentPhrase(report: EnrollmentReport) = report.usableForProfile &&
    report.cleanSpeechMs >= 2000 && report.clippingFraction == 0f

/** At most six samples: find the largest mutually agreeing set, not just neighbours of a centroid. */
fun enrollmentConsensus(samples: List<VoiceProfile>): VoiceProfile? {
    require(samples.size <= enrollmentPhrases.size)
    var best = emptyList<VoiceProfile>()
    for (mask in 1 until (1 shl samples.size)) {
        val group = samples.filterIndexed { i, _ -> mask and (1 shl i) != 0 }
        if (group.size <= samples.size / 2 || group.size < best.size ||
            group.sumOf { it.quality.cleanSpeechMs } < 10_000) continue
        if (group.any { !it.quality.usable || it.contactId != group.first().contactId } ||
            group.any { a -> group.any { b -> (a.similarity(b) ?: -1.0) < .55 } }) continue
        if (group.size > best.size || group.sumOf { it.quality.cleanSpeechMs } > best.sumOf { it.quality.cleanSpeechMs }) best = group
    }
    val first = best.firstOrNull() ?: return null
    val sum = first.embedding.also { it.fill(0f) }
    return try {
        for (profile in best) {
            val vector = profile.embedding
            try { for (i in sum.indices) sum[i] += vector[i] } finally { vector.fill(0f) }
        }
        VoiceProfile(contactId = first.contactId, modelId = first.modelId, modelVersion = first.modelVersion,
            embedding = sum, quality = ProfileQuality(best.sumOf { it.quality.cleanSpeechMs }))
    } finally { sum.fill(0f) }
}
