package org.localcaptions.ml

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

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
        AsrEval.run(engine, engineId, modelDir, dir, tag, names, limit, loadMs) { Log.i(TAG, it) }
    }

    private companion object { const val TAG = "LocalCaptionsAsrEval" }
}
