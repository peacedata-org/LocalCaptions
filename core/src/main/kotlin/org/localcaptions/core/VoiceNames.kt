package org.localcaptions.core

private val adjectives = "Рыжий/Рыжая Тихий/Тихая Белый/Белая Серый/Серая Золотой/Золотая Добрый/Добрая Весёлый/Весёлая Ласковый/Ласковая Мягкий/Мягкая Смелый/Смелая Бодрый/Бодрая Мирный/Мирная Ловкий/Ловкая Быстрый/Быстрая Светлый/Светлая Синий/Синяя Лесной/Лесная Речной/Речная Морской/Морская Горный/Горная Полевой/Полевая Луговой/Луговая Лунный/Лунная Звёздный/Звёздная Снежный/Снежная Янтарный/Янтарная Медовый/Медовая Летний/Летняя Солнечный/Солнечная Радостный/Радостная".split(' ').map { it.split('/') }
private val animals = "лис кит бобр ёж барс зубр лось лемур дельфин пингвин сурок бурундук журавль сокол стриж сова белка выдра панда коала лань косуля альпака синица ласточка иволга малиновка цапля чайка нерпа".split(' ')

/** Prefix of the caption speaker id of an unnamed HybridVoiceTracker guest. */
const val GUEST = "guest:"

private fun voiceSlot(id: String): Pair<Int, Long>? {
    val number = id.substringAfterLast(':').toLongOrNull() ?: return null
    if (number <= 0) return null
    val n = number - 1
    val size = animals.size * adjectives.size
    return Math.floorMod(id.substringBefore(':').hashCode().toLong() + n % size * 173, size.toLong()).toInt() to n
}

/** Index of the animal used by [voiceName], or null for an invalid track id. */
fun voiceIcon(id: String): Int? = voiceSlot(id)?.first?.rem(animals.size)

/** A permutation of 900 pairs per conversation. Neutral labels for promoted HybridVoiceTracker guests. */
fun voiceName(id: String): String {
    if (id.startsWith(GUEST)) {
        val num = id.removePrefix(GUEST).toIntOrNull()
        if (num != null && num > 0) return "Собеседник $num"
    }
    val (slot, n) = voiceSlot(id) ?: return "Речь"
    val size = animals.size * adjectives.size
    val a = slot % animals.size
    val name = adjectives[slot / animals.size][if (a < 15) 0 else 1] + " " + animals[a]
    return if (n < size) name else "$name‑${1 + n / size}"
}
