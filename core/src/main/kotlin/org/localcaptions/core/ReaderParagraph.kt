package org.localcaptions.core

/** A short pause only ends a thought when the recognizer has finished the sentence. */
fun startsReaderParagraph(previousSpeaker: String?, speaker: String?, previousText: String,
                          previousFinal: Boolean, pauseMs: Long): Boolean =
    previousSpeaker != speaker || pauseMs >= 4_000 ||
        (previousFinal && pauseMs >= 700 && previousText.trimEnd().trimEnd('»', '”', '"', ')').lastOrNull() in listOf('.', '?', '!'))
