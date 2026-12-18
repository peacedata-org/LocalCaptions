package org.localcaptions.audio

import org.junit.Assert.assertEquals
import org.junit.Test

class SessionEngineTest {
    @Test fun reconnectReusesWeightsUntilGlassesAreDisabled() {
        var loads = 0
        var releases = 0
        val engines = List(3) { SessionEngine<AutoCloseable>() }
        repeat(2) {
            engines.forEach { engine ->
                engine.start("model") { loads++; AutoCloseable { releases++ } }
                engine.stop(keep = true)
            }
        }
        assertEquals(3, loads)
        assertEquals(0, releases)
        engines.forEach { it.stop() }
        assertEquals(3, releases)
    }
}
