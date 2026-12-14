package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class HistoryTest {
    @Test fun ordinaryLiteSeedSurvivesHistoryHandoffAndLongestCleanWins() {
        val window = LiteWindow()
        fun feed(i: Int) = window.accept(AudioChunk("session", i * 1600L, 16000, FloatArray(1600) { .04f }),
            { .68f }, { floatArrayOf(1f, 0f) }, { _, _ -> null })
        val seed = (0..19).map(::feed).last() as LiteWindow.Decision.Evidence
        val registry = SpeakerIdRegistry("session").apply { newEpoch() }
        val id = checkNotNull(LiteVoiceMemory().resolve(seed, { false }) { registry.resolve("lite:1") })
        assertEquals("session:1:1", id)
        assertFalse(seed.strict)
        val samples = HistorySamples()
        samples.offerLite(id, seed, "fixture", "1")
        assertEquals(1360L, samples.take()[id]?.quality?.cleanSpeechMs)
        val longer = (20..23).map(::feed).last() as LiteWindow.Decision.Evidence
        for (e in listOf(seed, longer, seed, longer.copy(speechMs = 9000, span = SpeechSpan(0, 9000, overlap = true))))
            samples.offerLite(id, e, "fixture", "1")
        assertEquals(longer.speechMs, samples.take()[id]?.quality?.cleanSpeechMs)
        assertTrue(samples.take().isEmpty())
    }

    @Test fun expiryBeforeOldestFirstCap() {
        val now = 40 * 86_400_000L
        fun row(id: String, age: Int) = HistorySize(id, now - age * 86_400_000L, 10, 40)
        val rows = listOf(row("new", 0), row("week", 7), row("old", 14), row("month", 30))
        assertEquals(HistoryPurge(listOf("month", "old"), listOf("week")),
            historyPurge(rows, now, Retention.MONTH, Retention.WEEK, 60))
        assertEquals(HistoryPurge(emptyList(), emptyList()), historyPurge(rows, now, Retention.ALWAYS, Retention.ALWAYS))
    }
    @Test fun labelsEveryOccurrenceOnlyForChosenVoice() {
        fun line(id: String, voice: String?) = SummaryUtterance(id, 0, 100, "…", "Голос", speakerId = voice)
        val lines = listOf(line("1", "a"), line("2", "b"), line("3", "a"), line("4", null))
        assertEquals(listOf("Анна", "Голос", "Анна", "Голос"), lines.withHistoryLabels(mapOf("a" to "Анна")).map { it.speakerName })
    }
}
