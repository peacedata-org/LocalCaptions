package org.localcaptions.ml.nemotron

import org.localcaptions.ml.ModelRepository
import com.google.ai.edge.litert.Accelerator
import com.google.ai.edge.litert.CompiledModel
import com.google.ai.edge.litert.Environment
import com.google.ai.edge.litert.TensorBuffer
import java.io.File

/**
 * The two Nemotron-3-Diarization graphs on LiteRT CompiledModel. With [hexagon] the app loads graph B ahead-of-time compiled for Hexagon ([env] must carry only the
 * dispatch library, so nothing is JIT-compiled). A graph that does not load throws.
 *
 * graph A ([FRONTEND]) always runs with GpuOptions precision FP32: it is 0.2 ms, and its rows go into the speaker
 * cache and FIFO, where they are attended to for minutes. graph B ([ENCODER], or [ENCODER_OFFLINE] for the offline
 * pass) runs with the chosen [Precision]. One [Environment] serves both. Every call is write -> run -> readFloat (run() is
 * asynchronous; the readback is the sync point).
 */
class LiteRtEngine(
  private val env: Environment,
  private val modelsDir: File,
  precision: Precision = Precision.FP32,
  private val cpuThreads: Int = 0,
  private val frontendFile: String = if (cpuThreads != 0) FRONTEND_INT8 else FRONTEND,
  private val encoderFile: String = if (cpuThreads != 0) ENCODER_INT8 else ENCODER,
  private var hexagon: ModelRepository.Hexagon? = null,
) : Engine {
  val encoderAccelerator get() = if (cpuThreads > 0) Accelerator.CPU else if (hexagon == null) Accelerator.GPU else Accelerator.NPU


  /** graph B GPU precision: FP32 (matches the fp32 reference), FP16 (the delegate default), FP16 with FP32 accumulation. */
  enum class Precision(val label: String) {
    FP32("fp32"),
    DEFAULT("default"),
    ACCUM("accum");

    companion object {
      fun parse(s: String): Precision = entries.first { it.label == s || it.name.equals(s, ignoreCase = true) }
    }
  }

  private class Graph(val model: CompiledModel, inputs: List<String>, outputs: List<String>) : AutoCloseable {
    val ins = linkedMapOf<String, TensorBuffer>()
    val outs = linkedMapOf<String, TensorBuffer>()

    init {
      try {
        inputs.forEach { ins[it] = model.createInputBuffer(it) }
        outputs.forEach { outs[it] = model.createOutputBuffer(it) }
      } catch (failure: Throwable) { close(); throw failure }
    }

    override fun close() {
      ins.values.forEach { it.close() }
      outs.values.forEach { it.close() }
      model.close()
    }
  }

  private var a: Graph
  private var b: Graph
  private var ropeWritten: FloatArray? = null
  private val int8 = cpuThreads != 0
  private val frontendInput = if (int8) "args_0" else "mel"
  private val frontendOutput = if (int8) "output_0" else "chunk_embeds"
  private val encoderInputs = if (int8) List(5) { "args_$it" } else listOf("packed_embeds", "attn_bias", "rope_cos", "rope_sin")
  private val encoderOutput = if (int8) "output_0" else "logits"

  var precision: Precision = precision
    private set

  /** Load + compile ms of the last compile of each graph. */
  var frontendCompileMs = 0.0
    private set

  var encoderCompileMs = 0.0
    private set

  init {
    val t0 = System.nanoTime()
    a = compile(frontendFile, Precision.FP32, listOf(frontendInput), listOf(frontendOutput))
    frontendCompileMs = (System.nanoTime() - t0) / 1e6
    b = try { compileEncoder(precision) } catch (failure: Throwable) { a.close(); throw failure }
  }

  @android.annotation.SuppressLint("RestrictedApi")
  private fun options(p: Precision): CompiledModel.Options {
    if (cpuThreads > 0) return CompiledModel.Options(Accelerator.CPU).apply {
      cpuOptions = CompiledModel.CpuOptions(numThreads = cpuThreads)
    }
    val options = CompiledModel.Options(Accelerator.GPU)
    when (p) {
      Precision.FP32 ->
        options.gpuOptions = CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP32)
      Precision.DEFAULT -> {}
      Precision.ACCUM ->
        options.gpuOptions =
          CompiledModel.GpuOptions(precision = CompiledModel.GpuOptions.Precision.FP16_WITH_FP32_ACCUM)
    }
    if (int8) options.disableAutoFallbackToCpu()
    return options
  }

  @android.annotation.SuppressLint("RestrictedApi") // Pinned LiteRT: fallback is explicitly handled on GPU.
  private fun compile(file: String, p: Precision, inputs: List<String>, outputs: List<String>, htp: ModelRepository.Hexagon? = null): Graph {
    if (htp != null) {
      val opts = CompiledModel.Options(Accelerator.NPU).disableAutoFallbackToCpu()
      val model = htp.assets?.let { CompiledModel.create(it, htp.graph, opts, env) }
        ?: CompiledModel.create(htp.graph, opts, env)
      return Graph(model, inputs, outputs)
    }
    val path = File(modelsDir, file)
    check(path.exists()) { "model not found: ${path.absolutePath} (run scripts/install_to_device.sh)" }
    return Graph(CompiledModel.create(path.absolutePath, options(p), env), inputs, outputs)
  }

  private fun compileEncoder(p: Precision): Graph {
    val t0 = System.nanoTime()
    val g = compile(encoderFile, p, encoderInputs, listOf(encoderOutput), hexagon)
    encoderCompileMs = (System.nanoTime() - t0) / 1e6
    return g
  }

  /** Recompiles graph B with another precision (graph A stays FP32). */
  fun setPrecision(p: Precision) {
    if (p == precision) return
    b.close()
    ropeWritten = null
    b = compileEncoder(p)
    precision = p
  }

  override fun frontend(mel: FloatArray): FloatArray {
    a.ins.getValue(frontendInput).writeFloat(mel)
    a.model.run(a.ins, a.outs)
    return a.outs.getValue(frontendOutput).readFloat()
  }

  override fun encoder(packed: FloatArray, bias: FloatArray, cos: FloatArray, sin: FloatArray): FloatArray {
    try { return runEncoder(packed, bias, cos, sin) } catch (failure: Throwable) {
      if (hexagon == null || (failure !is Exception && failure !is LinkageError)) throw failure
      android.util.Log.w("NemotronBackend", "HTP inference failed; retrying step on GPU", failure)
      hexagon = null
      val gpu = compileEncoder(Precision.FP32)
      b.close()
      b = gpu
      ropeWritten = null
      return runEncoder(packed, bias, cos, sin)
    }
  }

  private fun runEncoder(packed: FloatArray, bias: FloatArray, cos: FloatArray, sin: FloatArray): FloatArray {
    b.ins.getValue(encoderInputs[0]).writeFloat(packed)
    b.ins.getValue(encoderInputs[1]).writeFloat(bias)
    // The streaming host uses zero bias for valid rows and padBias for all other rows.
    if (int8) b.ins.getValue(encoderInputs[4]).writeBoolean(BooleanArray(bias.size) { bias[it] == 0f })
    if (ropeWritten !== cos) { // the RoPE tables are constant: written once per compiled graph
      b.ins.getValue(encoderInputs[2]).writeFloat(cos)
      b.ins.getValue(encoderInputs[3]).writeFloat(sin)
      ropeWritten = cos
    }
    b.model.run(b.ins, b.outs)
    return b.outs.getValue(encoderOutput).readFloat()
  }

  override fun close() {
    a.close()
    b.close()
  }

  companion object {
    const val FRONTEND_INT8 = "feature_stacker.tflite"
    const val ENCODER_INT8 = "encoder_head.tflite"
    const val FRONTEND = "nemotron3_diar_frontend.tflite"
    const val ENCODER = "nemotron3_diar_encoder_low_latency_fp16.tflite"

    /** graph B of the offline pass (StreamConfig.OFFLINE, T = 684). */
    const val ENCODER_OFFLINE = "nemotron3_diar_encoder_offline_fp16.tflite"
  }
}
