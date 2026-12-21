package org.localcaptions.core

/** Conversation display only. Role and word-level corrections must not move the reader cursor. */
fun List<Caption>.g2Phrases(audioMs: Long): List<Caption> = groupBy { it.phraseId }.map { (id, parts) ->
    val first = parts.first()
    // Give new partials a second of audio for the role vote. Never buffer words or a final.
    val settling = !first.isFinal && audioMs < first.startMs + 1000
    if (parts.size == 1) return@map when {
        settling -> first.copy(id = id, speakerId = null, contactId = null, uncertain = true)
        first.id == id -> first
        else -> first.copy(id = id)
    }
    val overlap = parts.any { it.overlap }
    val certain = parts.filter { hasCaptionSpeaker(it.speakerId, it.uncertain, it.overlap) }
    val speaker = certain.map { it.speakerId }.distinct().singleOrNull()?.takeIf {
        !settling && !overlap && certain.sumOf { it.endMs - it.startMs } * 2 > parts.sumOf { it.endMs - it.startMs }
    }
    val contact = if (speaker != null) certain.map { it.contactId }.distinct().singleOrNull() else null
    first.copy(id = id, text = parts.joinToString(" ") { it.text }, endMs = parts.maxOf { it.endMs },
        isFinal = parts.all { it.isFinal }, speakerId = speaker, contactId = contact, overlap = overlap,
        uncertain = speaker == null, roleWords = emptyList())
}
