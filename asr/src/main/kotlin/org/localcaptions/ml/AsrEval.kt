package org.localcaptions.ml

import java.io.File
import org.json.JSONArray
import org.json.JSONObject
import org.localcaptions.audio.DiagnosticAudio
import org.localcaptions.core.AsrResult
import org.localcaptions.core.AudioChunk

/** Shared public-corpus streaming benchmark, independent of the host platform. */
object AsrEval {
    fun run(engine: StreamingAsr, engineId: String, modelDir: File, dir: File, tag: String,
            names: List<String>, limit: Int, loadMs: Long, paced: Boolean = false, progress: (String) -> Unit) {
        val out = File(dir, "hyp-$tag.jsonl")
        var origin = 0L
        var audioMs = 0L
        var computeMs = 0L
        engine.use {
            engine.start("asr-eval")
            out.bufferedWriter().use { writer ->
                for ((index, name) in names.take(limit).withIndex()) {
                    val samples = DiagnosticAudio.readMono16kPcmWav(File(dir, name))
                    val (results, elapsedNs) = feed(engine, samples, origin, paced)
                    val elapsedMs = elapsedNs / 1_000_000
                    engine.reset()
                    origin += samples.size
                    val durationMs = samples.size * 1000L / 16000
                    audioMs += durationMs
                    computeMs += elapsedMs
                    val text = results.filter { it.result.isFinal }.joinToString(" ") { it.result.text.trim() }.trim()
                    writer.write(JSONObject().put("id", name).put("text", text).put("durationMs", durationMs)
                        .put("inferenceMs", elapsedMs).put("partials", results.count { !it.result.isFinal })
                        .apply { if (paced) put("events", JSONArray(results.map { (r, ms) ->
                            JSONObject().put("segment", r.segmentId).put("text", r.text)
                                .put("final", r.isFinal).put("ms", ms)
                        })) }.toString())
                    writer.newLine()
                    if (index % 50 == 0) { writer.flush(); progress("$engineId ${index + 1}/${minOf(limit, names.size)}") }
                }
            }
        }
        val summary = JSONObject().put("engine", engineId).put("tag", tag)
            .put("modelDir", modelDir.path).put("clips", minOf(limit, names.size))
            .put("modelLoadMs", loadMs).put("audioMs", audioMs).put("inferenceMs", computeMs)
            .put("rtf", computeMs.toDouble() / audioMs.coerceAtLeast(1))
        if (paced) {
            val rssKb = File("/proc/self/status").useLines { lines ->
                lines.firstOrNull { it.startsWith("VmHWM:") }?.split(Regex("\\s+"))?.getOrNull(1)?.toLongOrNull()
            }
            summary.put("peakRssBytes", rssKb?.times(1024))
                .put("modelBytes", modelDir.walkTopDown().filter { it.isFile }.sumOf { it.length() })
        }
        File(dir, "summary-$tag.json").writeText(summary.toString(2))
        progress("done: $summary")
    }

    private data class Event(val result: AsrResult, val ms: Long)

    private fun feed(engine: StreamingAsr, samples: FloatArray, origin: Long, paced: Boolean): Pair<List<Event>, Long> {
        val results = mutableListOf<Event>()
        val started = System.nanoTime()
        var computeNs = 0L
        fun collect(call: () -> List<AsrResult>) {
            val before = System.nanoTime()
            val output = call()
            val now = System.nanoTime()
            computeNs += now - before
            results += output.map { Event(it, (now - started) / 1_000_000) }
        }
        for (start in samples.indices step 1600) {
            val end = minOf(start + 1600, samples.size)
            val packet = samples.copyOfRange(start, end)
            if (paced) {
                val remaining = started + end * 1_000_000_000L / 16000 - System.nanoTime()
                if (remaining > 0) Thread.sleep(remaining / 1_000_000, (remaining % 1_000_000).toInt())
            }
            collect { engine.acceptAudio(AudioChunk("asr-eval", origin + start, 16000, packet)) }
        }
        collect { engine.flush() }
        return results to computeNs
    }
}
