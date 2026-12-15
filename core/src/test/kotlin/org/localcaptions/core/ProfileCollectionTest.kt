package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class ProfileCollectionTest {
    private fun profile(vararg vector: Float, owner: String = "a", ms: Long = 1000) = VoiceProfile(contactId = owner,
        modelId = "test", modelVersion = "1", embedding = vector, quality = ProfileQuality(ms))
    @Test fun mergeOrAddAndRejectCloserOtherContact() {
        val a = profile(1f, 0f)
        val b = profile(0f, 1f)
        assertEquals(2, retainedProfiles(listOf(a), b).size)
        val merged = retainedProfiles(listOf(a), profile(1f, .1f, ms = 3000)).single()
        assertEquals(4000L, merged.quality.cleanSpeechMs)
        assertEquals(.075, merged.embedding[1].toDouble(), .002)
        assertEquals(listOf(a,b), retainedProfiles(listOf(a,b,profile(-1f,0f,owner="b")), profile(-1f,0f)))
    }
    @Test fun ownerCanRetainSixteenDistinctViews() {
        val samples = List(17) { n -> profile(*FloatArray(17) { if (it == n) 1f else 0f }) }
        val kept = samples.fold(emptyList<VoiceProfile>()) { acc, p -> retainedProfiles(acc,p,16) }; assertEquals(16,kept.size)
    }
    @Test fun capMergesTheClosestPairInsteadOfEvictingOldest() {
        val rows = (0..7).map { j -> profile(*FloatArray(8) { if (it == j) 1f else 0f }) }
        val ninth = profile(.9f,.435f,0f,0f,0f,0f,0f,0f)
        val kept = retainedProfiles(rows, ninth)
        assertEquals(8, kept.size)
        assertTrue(rows.drop(1).all { it in kept })
        assertEquals(2000L, kept.single { it !in rows }.quality.cleanSpeechMs)
    }
}
