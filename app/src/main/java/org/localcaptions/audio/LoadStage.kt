package org.localcaptions.audio

enum class LoadStage { BUNDLED, STARTING, SPEECH, VOICES, CAPTURE }

/** STARTING only covers the gap until a session takes over; real model stages stay. */
fun LoadStage?.settled() = takeUnless { it == LoadStage.STARTING }
