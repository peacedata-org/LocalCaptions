package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class NpuPreparationTest {
    @Test fun onlyKnownSnapdragonsSupportPreparation() {
        assertNull(htpArchitecture("Tensor G2"))
        assertEquals(listOf(73, 75, 79, 81), listOf("SM8550", "SM8650", "SM8750", "SM8850").map(::htpArchitecture))
    }
}
