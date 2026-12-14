package org.localcaptions.ml

import android.util.Log
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.google.ai.edge.litert.Environment
import kotlin.math.abs
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.ml.nemotron.LiteRtEngine
import org.localcaptions.ml.nemotron.StreamConfig

/** Explicit AOT HTP load/inference probe against GPU FP32. Never runs during the normal test suite. */
@RunWith(AndroidJUnit4::class)
class HexagonSpikeTest {
    @Test fun nemotronEncoder() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("hexagonSpike") == "true")
        val models = ModelRepository(InstrumentationRegistry.getInstrumentation().targetContext)
        val hexagon = models.hexagon
        assumeTrue(hexagon != null)
        checkNotNull(hexagon)
        models.installBundled()
        val dir = models.directory("nemotron")
        val t = StreamConfig.LOW_LATENCY.maxRows
        val packed = FloatArray(t * 512)
        val bias = FloatArray(t) { if (it < 13) 0f else -30000f }
        val cos = FloatArray(t * 64) { 1f }
        val sin = FloatArray(t * 64)
        fun run(htp: Boolean): FloatArray {
            val env = if (htp) Environment.create(mapOf(Environment.Option.DispatchLibraryDir to hexagon.libraryDir))
                else Environment.create()
            try {
                LiteRtEngine(env, dir, hexagon = hexagon.takeIf { htp }).use { engine ->
                    val name = engine.encoderAccelerator
                    Log.i("HexagonSpike", "$name load ${engine.encoderCompileMs} ms")
                    val start = System.nanoTime()
                    val result = engine.encoder(packed, bias, cos, sin)
                    Log.i("HexagonSpike", "$name step ${(System.nanoTime() - start) / 1e6} ms")
                    org.junit.Assert.assertEquals(name, engine.encoderAccelerator)
                    assertTrue(result.all { it.isFinite() })
                    return result
                }
            } finally { env.close() }
        }
        val gpu = run(htp = false)
        val npu = run(htp = true)
        assertTrue(gpu.size == npu.size)
        val count = 13 * 8 * 8
        val agreement = (0 until count).count { (gpu[it] > 0) == (npu[it] > 0) }.toDouble() / count
        val maxError = (0 until count).maxOf { abs(gpu[it] - npu[it]) }
        Log.i("HexagonSpike", "synthetic frame agreement=$agreement maxLogitError=$maxError")
        assertTrue(agreement >= 0.99)
    }
}
