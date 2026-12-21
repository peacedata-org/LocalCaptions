package org.localcaptions.core

import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SignalDetectorTest {
    private val detector = SignalDetector()
    private var offset = 0L

    private fun feed(pcm: FloatArray, session: String = "a", rate: Int = 16_000): Boolean {
        val chunk = AudioChunk(session, offset, rate, pcm)
        offset += pcm.size
        return detector.accept(chunk)
    }

    private fun wave(i: Long, hz: Int) = sin(2 * PI * hz * i / 16_000)
    private fun tone(size: Int, hz: Int = 1373) =
        FloatArray(size) { (0.12 * wave(offset + it, hz)).toFloat() }

    @Test fun triggersOnceAcrossUnevenChunksAndRearmsAfterQuiet() {
        repeat(15) { assertFalse(feed(tone(103))) }
        assertTrue(feed(tone(55)))
        repeat(100) { assertFalse(feed(tone(320))) }
        assertFalse(feed(FloatArray(640)))
        assertTrue(feed(tone(1920, 2500)))
        assertFalse(feed(FloatArray(640)))
        assertFalse(feed(tone(1920, 1000)))
    }

    @Test fun rejectsSilenceDcNoiseVoicedHarmonicsAndChangingPitch() {
        val random = Random(42)
        assertFalse(feed(FloatArray(8000)))
        assertFalse(feed(FloatArray(8000) { 0.3f }))
        assertFalse(feed(FloatArray(8000) { random.nextFloat() - 0.5f }))
        assertFalse(feed(FloatArray(8000) {
            val i = it.toLong()
            (0.2 * wave(i, 160) + 0.1 * wave(i, 480) + 0.08 * wave(i, 1440)).toFloat()
        }))
        repeat(20) { assertFalse(feed(tone(320, 1000 + it * 100))) }
    }

    @Test fun doesNotJoinEvidenceAcrossDiscontinuities() {
        assertFalse(feed(tone(1280)))
        offset += 1
        assertFalse(feed(tone(1280)))
        assertFalse(feed(tone(1280), session = "b"))
        detector.reset()
        assertFalse(feed(tone(1280), session = "b"))
        assertFalse(feed(tone(3200), session = "b", rate = 8000))
        assertFalse(feed(tone(1280), session = "b"))
        assertTrue(feed(tone(320), session = "b"))
    }
}
