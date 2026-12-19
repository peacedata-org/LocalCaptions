package org.localcaptions.devices.g2

import org.localcaptions.core.AudioChunk
import org.localcaptions.core.ExternalFrame

/** One owner per frame. Never send a voice sample to captions, or splice it into the next utterance. */
internal class G2Input(private val conversation: (ExternalFrame) -> Unit) {
    private var sample: ((AudioChunk) -> Unit)? = null
    private var interrupted = false
    private var sampleEpoch = 0L
    var paused = false
        private set

    @Synchronized fun pause(value: Boolean) {
        paused = value
        if (value) interrupted = true
    }

    @Synchronized fun sample(consumer: ((AudioChunk) -> Unit)?) {
        sample = consumer
        if (consumer != null) interrupted = true
    }

    @Synchronized fun accept(frame: ExternalFrame) {
        val consumer = sample
        if (consumer != null) {
            if (frame.gapBefore) sampleEpoch++
            val pcm = FloatArray(frame.pcm.size) { frame.pcm[it] / 32768f }
            try { consumer(AudioChunk("g2-sample:$sampleEpoch", frame.startSample, 16000, pcm)) }
            finally { pcm.fill(0f) }
        } else if (!paused) {
            conversation(if (interrupted) frame.copy(gapBefore = true) else frame)
            interrupted = false
        }
    }
}
