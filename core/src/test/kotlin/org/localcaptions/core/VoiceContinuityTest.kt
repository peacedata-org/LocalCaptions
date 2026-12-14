package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class VoiceContinuityTest {
    private fun sample(ms: Long, version: String = "1") = VoiceProfile(contactId = "slot", modelId = "test", modelVersion = version,
        embedding = floatArrayOf(1f, 0f), quality = ProfileQuality(ms))
    @Test fun weakFragmentsCannotSeedButCanRecogniseAnEarlierVoice() {
        val ids = SpeakerIdRegistry("conversation")
        assertNull(ids.resolveEvidence("full:2", sample(999)))
        val first = ids.resolveEvidence("full:2", sample(1000))
        assertNotNull(first)
        ids.newEpoch()
        assertNull(ids.resolveEvidence("lite:1", sample(800, "other")))
        assertEquals(first, ids.resolveEvidence("lite:1", sample(800)))
    }
}
