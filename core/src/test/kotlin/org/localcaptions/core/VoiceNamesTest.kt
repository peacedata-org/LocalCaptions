package org.localcaptions.core

import org.junit.Assert.*
import org.junit.Test

class VoiceNamesTest {
    @Test fun animalIndicesAreStableAndMatchNames() {
        val expected = "лис кит бобр ёж барс зубр лось лемур дельфин пингвин сурок бурундук журавль сокол стриж сова белка выдра панда коала лань косуля альпака синица ласточка иволга малиновка цапля чайка нерпа".split(' ')
        val animals = arrayOfNulls<String>(30)
        for (i in 1..900) {
            val id = "test:1:$i"
            val icon = checkNotNull(voiceIcon(id))
            val animal = voiceName(id).substringAfter(' ')
            if (animals[icon] != null) assertEquals(animals[icon], animal)
            animals[icon] = animal
        }
        assertEquals(expected, animals.toList())
        assertNull(voiceIcon("invalid"))
        assertNull(voiceIcon("test:0"))
    }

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
