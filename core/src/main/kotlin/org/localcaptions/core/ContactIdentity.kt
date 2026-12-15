package org.localcaptions.core

private val spaces = Regex("""\s+""")
fun nameKey(s: String) = s.trim().lowercase().replace('ё','е').replace(spaces," ")
fun ownerName(s: String) = nameKey(s) in setOf("я", "мой голос")
fun existingContact(contacts: List<Contact>, draft: Contact) = contacts.firstOrNull {
    it.id != draft.id && (nameKey(it.name) == nameKey(draft.name) || (it.isSelf && (draft.isSelf || ownerName(draft.name))))
}

/** Explicit old self flags win, then oldest id. A former self's name also links its namesakes. */
fun duplicateOwners(contacts: List<Contact>): Map<String,String> {
    val ordered = contacts.sortedWith(compareByDescending<Contact> { it.isSelf }.thenBy { it.createdAt }.thenBy { it.id })
    val self = ordered.filter { it.isSelf || ownerName(it.name) }
    val selfNames = self.mapTo(hashSetOf()) { nameKey(it.name) }
    val first = mutableMapOf<String,String>()
    return ordered.associate { c -> val key = nameKey(c.name)
        c.id to if (key in selfNames) self.first().id else first.getOrPut(key) { c.id } }
}

// Stored hues, not text colours. The reader mixes them with the current surface for contrast.
val contactHues = linkedMapOf(0xFF405774 to "Серо-синий", 0xFF704D39 to "Каштановый",
    0xFF65884D to "Травяной", 0xFF976383 to "Вересковый", 0xFF327F82 to "Бирюзовый",
    0xFFA56543 to "Медный", 0xFF7169A1 to "Сиреневый", 0xFF968133 to "Горчичный",
    0xFF4879A6 to "Васильковый", 0xFFA15464 to "Брусничный", 0xFF558570 to "Шалфейный", 0xFF797B44 to "Оливковый")
fun nextContactHue(contacts: List<Contact>) = contactHues.keys.minBy { hue -> contacts.count { it.color == hue } }
