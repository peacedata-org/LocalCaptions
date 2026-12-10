package org.localcaptions.eval

import org.localcaptions.ml.nemotron.*
import java.io.*
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import javax.sound.sampled.AudioSystem

/** Exercise the same streaming frontend and cache as Android against a host LiteRT interpreter. */
private class HostEngine : Engine {
    private val socket = Socket("127.0.0.1", 18743)
    private val input = DataInputStream(BufferedInputStream(socket.getInputStream()))
    private val output = DataOutputStream(BufferedOutputStream(socket.getOutputStream()))
    private fun run(operation: Int, size: Int, vararg arrays: FloatArray): FloatArray {
        output.writeByte(operation)
        for (array in arrays) for (v in array) output.writeFloat(v)
        output.flush()
        return FloatArray(size) { input.readFloat() }
    }
    override fun frontend(mel: FloatArray) = run(1, 13 * 512, mel)
    override fun encoder(packed: FloatArray, bias: FloatArray, cos: FloatArray, sin: FloatArray) =
        run(2, 4328 * 8, packed, bias, cos, sin)
    override fun close() { output.writeByte(0); output.flush(); socket.close() }
}

fun main() {
    val models = File("app/src/main/assets/models/nemotron")
    fun floats(name: String): FloatArray = ByteBuffer.wrap(File(models, name).readBytes())
        .order(ByteOrder.LITTLE_ENDIAN).asFloatBuffer().let { b -> FloatArray(b.remaining()).also { b.get(it) } }
    HostEngine().use { engine ->
        val destination = File("eval-data/speaker/nemotron-output").apply { mkdirs() }
        for (wav in File("eval-data/speaker").listFiles()!!.filter { it.extension == "wav" }.sorted()) {
            val pcm = AudioSystem.getAudioInputStream(wav).use { it.readAllBytes() }
            val b = ByteBuffer.wrap(pcm).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer()
            val samples = FloatArray(b.remaining()) { b.get() / 32768f }
            val diarizer = Nemotron3Diarizer(engine, MelFrontend(floats("frontend_mel128_257.bin"), floats("hann400.bin")), floats("silence_embeds.bin"))
            DataOutputStream(BufferedOutputStream(File(destination, "${wav.nameWithoutExtension}.bin").outputStream())).use { out ->
                for (step in diarizer.push(samples) + diarizer.finish()) {
                    for (logit in step.logits) out.writeFloat(logit)
                }
            }
            println("Nemotron ${wav.name}: ${diarizer.numSteps} steps")
        }
    }
}
