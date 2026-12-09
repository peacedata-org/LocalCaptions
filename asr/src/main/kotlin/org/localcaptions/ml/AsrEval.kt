package org.localcaptions.ml

import java.io.File
import org.json.JSONObject
import org.localcaptions.audio.DiagnosticAudio
import org.localcaptions.core.AsrResult
import org.localcaptions.core.AudioChunk

/** Shared public-corpus streaming benchmark, independent of the host platform. */
object AsrEval {
    fun run(engine: StreamingAsr, engineId: String, modelDir: File, dir: File, tag: String,
            names: List<String>, limit: Int, loadMs: Long, progress: (String) -> Unit) {
        val out = File(dir, "hyp-$tag.jsonl")
        var origin = 0L
        var audioMs = 0L
        var computeMs = 0L
        engine.use {
            engine.start("asr-eval")
            out.bufferedWriter().use { writer ->
                for ((index, name) in names.take(limit).withIndex()) {
                    val samples = DiagnosticAudio.readMono16kPcmWav(File(dir, name))
                    val started = System.nanoTime()
                    val results = feed(engine, samples, origin)
                    val elapsedMs = (System.nanoTime() - started) / 1_000_000
                    engine.reset()
                    origin += samples.size
                    val durationMs = samples.size * 1000L / 16000
                    audioMs += durationMs
                    computeMs += elapsedMs
                    val text = results.filter { it.isFinal }.joinToString(" ") { it.text.trim() }.trim()
                    writer.write(JSONObject().put("id", name).put("text", text).put("durationMs", durationMs)
                        .put("inferenceMs", elapsedMs).put("partials", results.count { !it.isFinal }).toString())
                    writer.newLine()
                    if (index % 50 == 0) { writer.flush(); progress("$engineId ${index + 1}/${minOf(limit, names.size)}") }
                }
            }
        }
        val summary = JSONObject().put("engine", engineId).put("tag", tag)
            .put("modelDir", modelDir.path).put("clips", minOf(limit, names.size))
            .put("modelLoadMs", loadMs).put("audioMs", audioMs).put("inferenceMs", computeMs)
            .put("rtf", computeMs.toDouble() / audioMs.coerceAtLeast(1))
        File(dir, "summary-$tag.json").writeText(summary.toString(2))
        progress("done: $summary")
    }

    private fun feed(engine: StreamingAsr, samples: FloatArray, origin: Long): List<AsrResult> {
        val results = mutableListOf<AsrResult>()
        for (start in samples.indices step 1600) {
            val packet = samples.copyOfRange(start, minOf(start + 1600, samples.size))
            results += engine.acceptAudio(AudioChunk("asr-eval", origin + start, 16000, packet))
        }
        results += engine.flush()
        return results
    }

}
