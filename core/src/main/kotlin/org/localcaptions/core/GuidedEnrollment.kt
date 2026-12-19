package org.localcaptions.core

val enrollmentPhrases = listOf(
    "Утром я люблю пить чай у окна.",
    "Ты возьмёшь на рынок сумку и кошелёк?",
    "Давай купим сыр, хлеб и два лимона.",
    "На улице свежо, а солнце уже греет!",
    "К ужину я сварю щи и накрою на стол.",
    "Это наш дом, мы живём на третьем этаже рядом с лифтом.",
    "Послушай, как тихо сегодня во дворе, даже птиц почти не слышно.",
    "Как здорово, что мы успели на трамвай и не промокли!",
    "Ты не помнишь, где лежат ключи от входной двери?",
    "После дождя на дорожке блестят лужи, а воздух пахнет листвой.",
    "Заходи вечером на чай, вместе посмотрим наши старые фотографии.",
    "Ну что, прогуляемся ещё немного перед сном?",
)

/** Only phrases read in a different manner get a hint; ordinary ones stay uncluttered. */
fun deliveryHint(index: Int) = when (index) {
    6 -> "Тише, но не шёпотом"
    7 -> "Громче, с радостью"
    else -> null
}

private val words = Regex("""[\p{L}\p{N}]+""")
private fun tokens(s: String) = words.findAll(s.lowercase().replace('ё', 'е')).map { it.value }.toList()
private fun soundsLike(a: String, b: String): Boolean {
    if (a == b) return true
    if (minOf(a.length, b.length) < 4 || kotlin.math.abs(a.length - b.length) > 1) return false
    var i = 0; var j = 0; var edits = 0
    while (i < a.length && j < b.length) {
        if (a[i] == b[j]) { i++; j++; continue }
        if (++edits > 1) return false
        if (a.length >= b.length) i++
        if (b.length >= a.length) j++
    }
    return edits + a.length - i + b.length - j <= 1
}

/** Longest ordered match; a repeated word can explain only one word of the prompt. */
fun matchedWords(prompt: String, heard: String): Set<Int> {
    val a = tokens(prompt); val b = tokens(heard)
    val n = Array(a.size + 1) { IntArray(b.size + 1) }
    for (i in a.indices.reversed()) for (j in b.indices.reversed()) n[i][j] =
        if (soundsLike(a[i], b[j])) 1 + n[i+1][j+1] else maxOf(n[i+1][j], n[i][j+1])
    return buildSet {
        var i = 0; var j = 0
        while (i < a.size && j < b.size) when {
            soundsLike(a[i], b[j]) -> { add(i++); j++ }
            n[i][j+1] == n[i][j] -> j++
            else -> i++
        }
    }
}

fun phraseRead(prompt: String, matches: Set<Int>) = matches.size * 4 >= tokens(prompt).size * 3
fun acceptsEnrollmentPhrase(report: EnrollmentReport) = report.usableForProfile && report.cleanSpeechMs >= 1500

/** Minimum pairwise cosine for enrollment consistency; ReDimNet2-B3 sits ~0.10 below CAM++. */
fun consistentTakesMinimum(modelId: String): Double = if (modelId == NameTracking.REDIMNET_MODEL) 0.42 else 0.55

/** Largest mutually consistent majority, then longest clean duration. Cache pair scores once. */
fun consistentTakes(samples: List<VoiceProfile>, minimum: Double = .55): List<Int> {
    require(samples.size <= enrollmentPhrases.size)
    val compatible = IntArray(samples.size) { i -> samples.indices.fold(0) { mask, j ->
        val a = samples[i]; val b = samples[j]
        if (a.quality.usable && a.contactId == b.contactId && (a.similarity(b) ?: -1.0) >= minimum) mask or (1 shl j) else mask
    } }
    var best = 0; var duration = 0L
    for (mask in 1 until (1 shl samples.size)) {
        val size = Integer.bitCount(mask)
        if (size <= samples.size / 2 || size < Integer.bitCount(best)) continue
        var ms = 0L
        for (i in samples.indices) if (mask and (1 shl i) != 0) {
            if ((compatible[i] and mask) != mask) { ms = 0; break }; ms += samples[i].quality.cleanSpeechMs
        }
        if (ms > 0 && (size > Integer.bitCount(best) || ms > duration)) { best = mask; duration = ms }
    }
    return samples.indices.filter { best and (1 shl it) != 0 }
}

fun averageTake(samples: List<VoiceProfile>): VoiceProfile {
    val first = samples.first(); val sum = first.embedding.also { it.fill(0f) }
    return try {
        for (profile in samples) {
            val vector = profile.embedding
            try { for (i in sum.indices) sum[i] += vector[i] } finally { vector.fill(0f) }
        }
        VoiceProfile(contactId = first.contactId, modelId = first.modelId, modelVersion = first.modelVersion,
            embedding = sum, quality = ProfileQuality(samples.sumOf { it.quality.cleanSpeechMs }))
    } finally { sum.fill(0f) }
}
