package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class LiteWindowTest {
    @Test fun rejectedWindowDoesNotDiscardFollowingSpeech() {
        val window = LiteWindow()
        var reject = false
        fun feed(index: Int) = window.accept(
            AudioChunk("test", index * 1600L, 16000, FloatArray(1600) { .04f }),
            { 1f }, { if (reject && it.size == 24000) null else floatArrayOf(1f, 0f) },
            { _, _ -> null })
        for (i in 0..18) assertEquals(LiteWindow.Decision.Wait, feed(i))
        reject = true
        assertEquals(LiteWindow.Decision.Reject, feed(19))
        reject = false
        for (i in 20..22) assertEquals(LiteWindow.Decision.Wait, feed(i))
        val evidence = feed(23) as LiteWindow.Decision.Evidence
        assertEquals(2400L, evidence.span.endMs)
        assertEquals(150L, evidence.span.startMs)
    }
}
