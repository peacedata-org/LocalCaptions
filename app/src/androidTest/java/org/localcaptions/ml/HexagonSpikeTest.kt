package org.localcaptions.ml

import android.os.Build
import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.Environment
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.ml.nemotron.LiteRtEngine
import org.localcaptions.ml.nemotron.StreamConfig

/** Explicit HTP compile/inference probe. Never runs during the normal test suite. */
@RunWith(AndroidJUnit4::class)
class HexagonSpikeTest {
    @Test fun nemotronEncoder() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hexagonSpike") == "true")
        assumeTrue(Build.SOC_MODEL.equals("SM8850", ignoreCase = true))
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val models = ModelRepository(context)
        models.installBundled()
        val dir = models.directory("nemotron")
        val libraryDir = context.applicationInfo.nativeLibraryDir
        val t = StreamConfig.LOW_LATENCY.maxRows
        val packed = FloatArray(t * 512)
        val bias = FloatArray(t) { if (it < 13) 0f else -30000f }
        val cos = FloatArray(t * 64) { 1f }
        val sin = FloatArray(t * 64)
        fun run(accelerator: Accelerator): FloatArray {
            val env = Environment.create(mapOf(
                Environment.Option.CompilerPluginLibraryDir to libraryDir,
                Environment.Option.DispatchLibraryDir to libraryDir,
            ))
            try {
                LiteRtEngine(env, dir, encoderAccelerator = accelerator).use { engine ->
                    Log.i("HexagonSpike", "$accelerator compile ${engine.encoderCompileMs} ms")
                    val start = System.nanoTime()
                    val result = engine.encoder(packed, bias, cos, sin)
                    Log.i("HexagonSpike", "$accelerator step ${(System.nanoTime() - start) / 1e6} ms")
                    assertTrue(result.all { it.isFinite() })
                    return result
                }
            } finally { env.close() }
        }
        val cpu = run(Accelerator.CPU)
        val npu = run(Accelerator.NPU)
        assertTrue(cpu.size == npu.size)
        val count = 13 * 8 * 8
        val agreement = (0 until count).count { (cpu[it] > 0) == (npu[it] > 0) }.toDouble() / count
        val maxError = (0 until count).maxOf { abs(cpu[it] - npu[it]) }
        Log.i("HexagonSpike", "synthetic frame agreement=$agreement maxLogitError=$maxError")
        assertTrue(agreement >= 0.99)
    }
}
