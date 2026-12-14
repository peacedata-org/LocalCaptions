package org.localcaptions.core

private val adjectives = "Рыжий/Рыжая Тихий/Тихая Белый/Белая Серый/Серая Золотой/Золотая Добрый/Добрая Весёлый/Весёлая Ласковый/Ласковая Мягкий/Мягкая Смелый/Смелая Бодрый/Бодрая Мирный/Мирная Ловкий/Ловкая Быстрый/Быстрая Светлый/Светлая Синий/Синяя Лесной/Лесная Речной/Речная Морской/Морская Горный/Горная Полевой/Полевая Луговой/Луговая Лунный/Лунная Звёздный/Звёздная Снежный/Снежная Янтарный/Янтарная Медовый/Медовая Летний/Летняя Солнечный/Солнечная Радостный/Радостная".split(' ').map { it.split('/') }
private val animals = "лис кит бобр ёж барс зубр лось лемур дельфин пингвин сурок бурундук журавль сокол стриж сова белка выдра панда коала лань косуля альпака синица ласточка иволга малиновка цапля чайка нерпа".split(' ')

/** A permutation of 900 pairs per conversation. A second lap remains unambiguous. */
fun voiceName(id: String): String {
    val n = (id.substringAfterLast(':').toLongOrNull() ?: return "Речь") - 1
    if (n < 0) return "Речь"
    val size = animals.size * adjectives.size
    val slot = Math.floorMod(id.substringBefore(':').hashCode().toLong() + n % size * 173, size.toLong()).toInt()
    val a = slot % animals.size
    val name = adjectives[slot / animals.size][if (a < 15) 0 else 1] + " " + animals[a]
    return if (n < size) name else "$name‑${1 + n / size}"
}
