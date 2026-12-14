package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class VoiceNamesTest {
    @Test fun allPairsAgreeAndStayDistinct() {
        val names = (1..901).map { voiceName("test:1:$it") }
        assertEquals(901, names.distinct().size)
        names.take(900).forEach { name ->
            val (adj, animal) = name.split(' ')
            val feminine = animal.endsWith("а") || animal.endsWith("я") || animal in listOf("лань", "выпь")
            assertEquals(name, feminine, adj.endsWith("ая") || adj.endsWith("яя"))
        }
        assertEquals(names.first(), voiceName("test:1:1"))
    }
}
