package org.localcaptions.eval

import com.k2fsa.sherpa.onnx.Vad
import java.io.File
import org.localcaptions.core.*
import org.localcaptions.devices.g2.G2Features
import org.localcaptions.ml.GigaAMV4Asr

// Compiled beside VoiceBench in the disposable bridge checkout only.
internal fun real(dir: File, models: File, detector: Vad, vad: (FloatArray) -> Float, extract: (FloatArray) -> FloatArray) {
    GigaAMV4Asr(File(models, "gigaam-v4")).use { asr ->
        for (key in File(dir, "inputs").readLines()) {
            val pcm = readPcm(File(dir, "$key.wav"))
            val hints = G2Features()
            val session = Replay(emptyList(), emptyList(), mutableMapOf(), CaptionScoring.production)
            asr.start("bench")
            File(dir, "$key.frames").readLines().forEachIndexed { i, line ->
                val (angle, role) = line.split(' ')
                val frame = ExternalFrame(i * 800L, ShortArray(800) { (pcm[i * 800 + it] * 32768).toInt().toShort() },
                    angle.toIntOrNull(), SpeakerRole.valueOf(role))
                hints.add(frame)
                val chunk = AudioChunk("bench", frame.startSample, 16000, FloatArray(800) { frame.pcm[it] / 32768f })
                session.step(chunk, asr.acceptAudio(chunk), vad, extract)
            }
            session.finish(asr.flush(), extract)
            File(dir, "$key.app").printWriter().use { out ->
                for (c in session.visibleCaptions()) {
                    val id = if (hasCaptionSpeaker(c.speakerId, c.uncertain, c.overlap)) c.speakerId!! else "-"
                    out.println("${c.startMs} ${c.endMs} $id ${c.text.replace('\n', ' ')}")
                }
            }
            detector.reset()
            File(dir, "$key.vad").printWriter().use { out ->
                for (i in 0..pcm.size - 512 step 512) out.println(detector.compute(pcm.copyOfRange(i, i + 512)))
            }
            File(dir, "$key.vec").printWriter().use { out ->
                for (i in pcm.indices step 4000) {
                    val start = (i - 12000).coerceIn(0, pcm.size - 24000)
                    out.println(extract(pcm.copyOfRange(start, start + 24000)).joinToString(" "))
                }
            }
        }
    }
}
