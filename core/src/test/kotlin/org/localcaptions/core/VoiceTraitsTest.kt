package org.localcaptions.core

import org.junit.Test
import org.junit.Assert.*
import kotlin.math.PI
import kotlin.math.sin
import kotlin.random.Random

class VoiceTraitsTest {
    private fun tone(hz: Int, ms: Int) = FloatArray(ms * 16) { (.2 * sin(2 * PI * hz * it / 16000)).toFloat() }

    @Test fun waitsForSpeechAndKeepsUniqueStableLabels() {
        val traits = VoiceTraits()
        traits.observe("a", 0, 1500, tone(110, 1500), "один два три")
        traits.observe("a", 0, 1500, tone(110, 1500), "один два три")
        assertNull(traits.label("a"))
        traits.observe("a", 2000, 3500, tone(110, 1500), "четыре пять шесть")
        assertEquals("Мужской низкий", traits.label("a"))
        traits.observe("b", 4000, 7000, tone(110, 3000), "один два три четыре пять шесть")
        assertEquals("Мужской низкий 2", traits.label("b"))
        traits.observe("a", 7000, 10000, tone(260, 3000), "один два три четыре пять шесть")
        assertEquals("Мужской низкий", traits.label("a"))
    }

    @Test fun highPitchAndFastSpeech() {
        val traits = VoiceTraits()
        traits.observe("a", 0, 3000, tone(260, 3000), "мама мыла раму ".repeat(4))
        assertEquals("Женский высокий, быстрая речь", traits.label("a"))
        traits.observe("b", 0, 3000, tone(170, 3000), "один два три четыре пять шесть")
        assertEquals("Средний", traits.label("b"))
    }

    @Test fun silenceAndNoiseDoNotLabel() {
        val traits = VoiceTraits()
        traits.observe("a", 0, 3000, FloatArray(48000), "")
        val random = Random(9)
        traits.observe("a", 3000, 6000, FloatArray(48000) { random.nextFloat() - .5f }, "")
        assertNull(traits.label("a"))
    }
}
