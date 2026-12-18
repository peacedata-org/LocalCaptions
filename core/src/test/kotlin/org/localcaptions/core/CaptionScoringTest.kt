package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class CaptionScoringTest {
    private val a = floatArrayOf(1f, 0f)
    private val b = floatArrayOf(0f, 1f)
    private val profile = VoiceProfile(contactId = "a", embedding = a, modelId = "campplus",
        modelVersion = "zh-en-16k-advanced-2023", quality = ProfileQuality(3000))
    private val match = ContactMatch("a", 1f, .5f, false)

    @Test fun normalizationUsesPopulationDeviationOfTopCohort() {
        val cohort = listOf(a, b, floatArrayOf(-1f, 0f))
        val adaptive = CaptionScoring(top = 2, cohort = cohort)
        val symmetric = CaptionScoring(top = 3, cohort = cohort)
        assertEquals(.64f, adaptive.score(a, match, listOf(profile)), .00001f)
        assertEquals(.64899f, symmetric.score(a, match, listOf(profile)), .00001f)
        assertEquals(1f, CaptionScoring().score(a, match, listOf(profile)), 0f)
    }

    @Test fun degenerateCohortCannotGrantAName() {
        val scoring = CaptionScoring(top = 2, cohort = listOf(b, b))
        assertTrue(scoring.score(a, match, listOf(profile)) < scoring.threshold(3000))
    }

    @Test fun qualityPenaltyAppliesOnlyBelowBoundary() {
        val scoring = CaptionScoring(80, 4)
        assertEquals(.84f, scoring.threshold(2499), .00001f)
        assertEquals(.80f, scoring.threshold(2500), .00001f)
    }
}
