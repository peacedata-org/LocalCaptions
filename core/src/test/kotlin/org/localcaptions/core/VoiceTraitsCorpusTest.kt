package org.localcaptions.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioSystem
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.Assert.assertEquals

/** Optional public RuLS corpus: ASR_EVAL_DATA=/path/to/eval-data scripts/docker-gradle.sh :core:test --tests '*VoiceTraitsCorpusTest' --info */
class VoiceTraitsCorpusTest {
    @Test fun conversations() {
        val dir = File("/eval-data/speaker")
        assumeTrue(dir.resolve("conversation-0.wav").isFile)
        for (n in 0..7) {
            val pcm = AudioSystem.getAudioInputStream(dir.resolve("conversation-$n.wav")).use { wav ->
                assertEquals(16000f, wav.format.sampleRate, 0f)
                assertEquals(1, wav.format.channels)
                assertEquals(16, wav.format.sampleSizeInBits)
                val bytes = ByteBuffer.wrap(wav.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
                FloatArray(bytes.remaining() / 2) { bytes.short / 32768f }
            }
            val session = VoiceTraits()
            for (line in dir.resolve("conversation-$n.tsv").readLines()) {
                val (from, to, id) = line.split('\t')
                val start = from.toLong() / 16
                val end = to.toLong() / 16
                val turn = pcm.copyOfRange((start * 16).toInt(), (end * 16).toInt())
                val independent = VoiceTraits()
                independent.observe(id, start, end, turn, "")
                session.observe(id, start, end, turn, "")
                println("conversation-$n $id $start-$end: turn=${independent.label(id) ?: "—"}; session=${session.label(id) ?: "—"}")
            }
        }
    }
}
