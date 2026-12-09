package org.localcaptions.eval

import java.io.File
import org.localcaptions.ml.AsrEval
import org.localcaptions.ml.GigaAMV4Asr

fun main(args: Array<String>) {
    require(args.size in 1..4) { "Usage: <set-dir> [tag] [model-dir] [limit]" }
    val dir = File(args[0])
    val tag = args.getOrNull(1) ?: "gigaam-v4-host"
    val modelDir = File(args.getOrNull(2) ?: "app/src/main/assets/models/gigaam-v4")
    val names = File(dir, "list.txt").readLines().map(String::trim).filter(String::isNotEmpty)
    val limit = args.getOrNull(3)?.toInt() ?: names.size
    require(limit > 0)
    val started = System.nanoTime()
    val engine = GigaAMV4Asr(modelDir)
    val loadMs = (System.nanoTime() - started) / 1_000_000
    AsrEval.run(engine, "gigaam-v4", modelDir, dir, tag, names, limit, loadMs, endpointing = true, progress = ::println)
}
