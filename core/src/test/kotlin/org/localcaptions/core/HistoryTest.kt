package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class HistoryTest {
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
