package org.localcaptions.ml

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.audio.DiagnosticAudio
import org.localcaptions.core.AsrResult
import org.localcaptions.core.AudioChunk

/**
 * Offline ASR quality benchmark on a PUBLIC labelled corpus (e.g. Golos test).
 *
 * Opt-in only: requires `-e asrEvalEngine tone|gigaam-v4`. Reads `list.txt` (one WAV file name per line)
 * from `asrEvalDir` (default: the app's external files dir `eval/`), streams each clip through the real
 * engine in 100 ms packets exactly like live captions, and writes `hyp-<engine>.jsonl` next to it.
 * Hypotheses are stored because the inputs are public corpus clips, never user recordings.
 * Scoring (WER/CER) happens on the host: tools/asr_eval.py.
 */
@RunWith(AndroidJUnit4::class)
class AsrEvalBenchmark {
    private val context get() = InstrumentationRegistry.getInstrumentation().targetContext

    @Test fun publicCorpusTranscription() {
        val args = InstrumentationRegistry.getArguments()
        val engineId = args.getString("asrEvalEngine").orEmpty()
        assumeTrue("Opt in with -e asrEvalEngine tone|gigaam-v4", engineId.isNotBlank())
        val dir = args.getString("asrEvalDir")?.let(::File) ?: File(context.getExternalFilesDir(null), "eval")
        val names = File(dir, "list.txt").readLines().map(String::trim).filter(String::isNotEmpty)
        val limit = args.getString("asrEvalLimit")?.toIntOrNull() ?: names.size
        val models = ModelRepository(context)
        // Experimental weights (e.g. int8) pushed by tools/asr_eval.py; bypasses the catalog SHA check on purpose.
        val overrideDir = args.getString("asrEvalModelDir")?.let(::File)
        if (overrideDir == null) assertTrue("Install verified $engineId first (launch the app once)", models.verify(engineId))
        val modelDir = overrideDir ?: models.directory(engineId)
        val loadStarted = System.nanoTime()
        val engine: StreamingAsr = when (engineId) {
            "tone" -> TOneAsr(modelDir)
            "gigaam-v4" -> GigaAMV4Asr(modelDir)
            else -> error("Unknown engine $engineId")
        }
        val loadMs = (System.nanoTime() - loadStarted) / 1_000_000
        val tag = args.getString("asrEvalTag")?.takeIf(String::isNotBlank) ?: engineId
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
                    if (index % 50 == 0) { writer.flush(); Log.i(TAG, "$engineId ${index + 1}/${minOf(limit, names.size)}") }
                }
            }
        }
        val summary = JSONObject().put("engine", engineId).put("tag", tag)
            .put("modelDir", modelDir.path).put("clips", minOf(limit, names.size))
            .put("modelLoadMs", loadMs).put("audioMs", audioMs).put("inferenceMs", computeMs)
            .put("rtf", computeMs.toDouble() / audioMs.coerceAtLeast(1))
        File(dir, "summary-$tag.json").writeText(summary.toString(2))
        Log.i(TAG, "done: $summary")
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

    private companion object { const val TAG = "LocalCaptionsAsrEval" }
}
