package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class LiteVoiceMemoryTest {
    private val memory = LiteVoiceMemory()
    private fun evidence(vector: FloatArray, start: Long = 0, clean: Boolean = true, strict: Boolean = true) =
        LiteWindow.Decision.Evidence(SpeechSpan(start, start + 2000), vector, if (clean) 1800 else 1200, null, strict, clean)
    private fun resolve(vector: FloatArray, name: String = "new", start: Long = 0, clean: Boolean = true) =
        memory.resolve(evidence(vector, start, clean), { false }) { name }

    @Test fun returningVoiceReusesLabelAfterAnotherTurnAndPause() {
        assertEquals("A", resolve(floatArrayOf(1f, 0f), "A"))
        assertEquals("B", resolve(floatArrayOf(0f, 1f), "B", 3000))
        memory.deactivate()
        assertEquals("A", resolve(floatArrayOf(.8f, .6f), start = 20_000))
        memory.clear()
        assertEquals("new", resolve(floatArrayOf(1f, 0f)))
    }

    @Test fun ambiguityAndWeakNewVoiceAbstain() {
        assertNull(resolve(floatArrayOf(1f, 0f), clean = false))
        val clean = evidence(floatArrayOf(1f, 0f))
        assertNull(memory.resolve(clean.copy(span = SpeechSpan(0, 2000, overlap = true)), { false }) { "new" })
        assertNull(memory.resolve(clean.copy(speechMs = 1200), { false }) { "new" })
        resolve(floatArrayOf(1f, 0f), "A")
        resolve(floatArrayOf(0f, 1f), "B")
        assertNull(resolve(floatArrayOf(.7071f, .7071f)))
    }

    @Test fun onlyCleanDisjointEvidenceUpdatesExemplars() {
        val a = floatArrayOf(1f, 0f)
        val b = floatArrayOf(.8f, .6f)
        val c = floatArrayOf(.3f, .95394f)
        resolve(a, "A")
        assertEquals("A", resolve(b, start = 1000)) // overlaps the original observation
        assertEquals("A", resolve(b, start = 3000, clean = false))
        assertNull(resolve(c, start = 6000, clean = false))
        assertEquals("A", resolve(b, start = 3000))
        assertEquals("A", resolve(c, start = 6000, clean = false))
    }

    @Test fun compactEvidenceCannotSeedOrUpdateVoiceMemory() {
        val compact = evidence(floatArrayOf(.8f, .6f), start = 3000, strict = false).copy(compact = true)
        assertNull(memory.resolve(compact, { false }) { "new" })
        resolve(floatArrayOf(1f, 0f), "A")
        assertEquals("A", memory.resolve(compact, { false }) { "new" })
        assertNull(resolve(floatArrayOf(.3f, .95394f), start = 6000, clean = false))
        assertNull(memory.resolve(compact, { true }) { "new" })
    }

    @Test fun confirmedOrdinaryVoiceWithChangedTimbreKeepsTheOriginalSlot() {
        resolve(floatArrayOf(1f, 0f), "A")
        val changed = evidence(floatArrayOf(.54f, .84166f), strict = false).copy(verifiedContact="p")
        assertNull(memory.resolve(changed.copy(verifiedContact=null), { true }, { "p" }) { "duplicate" })
        assertEquals("A", memory.resolve(changed, { true }, { "p" }) { "duplicate" })
    }

    @Test fun boundVoiceNeedsStrictEvidenceAndSimilarity() {
        resolve(floatArrayOf(1f, 0f), "A")
        assertNull(memory.resolve(evidence(floatArrayOf(1f, 0f), strict = false), { true }) { "new" })
        assertNull(memory.resolve(evidence(floatArrayOf(.8f, .6f)), { true }) { "new" })
        assertEquals("A", memory.resolve(evidence(floatArrayOf(1f, 0f)), { true }) { "new" })
        val verified = evidence(floatArrayOf(.8f,.6f)).copy(verifiedContact="p")
        assertNull(memory.resolve(verified, { true }, { "another" }) { "new" })
        assertEquals("A", memory.resolve(verified, { true }, { "p" }) { "new" })
    }
}
