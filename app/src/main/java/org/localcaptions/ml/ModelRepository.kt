package org.localcaptions.ml

import android.content.Context
import android.content.res.AssetManager
import android.os.Build
import org.localcaptions.BuildConfig
import java.io.File
import java.security.MessageDigest
import org.json.JSONObject

/** Models are bundled for a first launch in airplane mode, verified on installation, and never fetched silently. */
class ModelRepository(private val context: Context) {
    data class Artifact(val path: String, val size: Long, val sha256: String)
    data class Model(val id: String, val version: String, val license: String, val source: String, val artifacts: List<Artifact>)
    val models: List<Model> by lazy {
        val json = JSONObject(context.assets.open("models/catalog.json").bufferedReader().use { it.readText() })
        val entries = json.getJSONArray("models")
        List(entries.length()) { index ->
            val entry = entries.getJSONObject(index)
            val files = entry.getJSONArray("artifacts")
            Model(entry.getString("id"), entry.getString("version"), entry.getString("license"), entry.getString("source"),
                List(files.length()) { fileIndex ->
                    val file = files.getJSONObject(fileIndex)
                    Artifact(file.getString("path"), file.getLong("size"), file.getString("sha256"))
                })
        }
    }

    class Hexagon(val libraryDir: String, val assets: AssetManager?, val graph: String)

    internal val jitKey: String? get() {
        val arch = org.localcaptions.core.htpArchitecture(Build.SOC_MODEL) ?: return null
        if (BuildConfig.HTP_SOC != "universal") return null
        val model = models.single { it.id == "nemotron" }
        val sha = model.artifacts.single { it.path.endsWith(org.localcaptions.ml.nemotron.LiteRtEngine.ENCODER) }.sha256
        return "${model.version}-$sha-${Build.SOC_MODEL}-v$arch-q2.53.0-l2.4.1"
    }

    internal val npuRoot get() = File(context.noBackupFilesDir, "htp")
    internal fun prepared(key: String): File? {
        val dir = File(npuRoot, key)
        val graph = File(dir, "graph.tflite")
        val marker = File(dir, "sha256")
        return try { graph.takeIf { it.isFile && marker.length() == 64L && sha256(it) == marker.readText() } }
        catch (_: java.io.IOException) { null }
    }

    val hexagon: Hexagon?
        get() {
            val soc = Build.SOC_MODEL.lowercase()
            if (BuildConfig.HTP_SOC == "universal") return jitKey?.let(::prepared)?.let {
                Hexagon(context.applicationInfo.nativeLibraryDir, null, it.absolutePath)
            }
            if (soc != BuildConfig.HTP_SOC) return null
            return Hexagon(context.applicationInfo.nativeLibraryDir, context.assets, "models/nemotron-htp/nemotron3_diar_encoder_htp_$soc.tflite")
        }

    fun directory(id: String): File {
        require(id in setOf("tone", "campplus", "nemotron", "silero", "titanet-small", "gigaam-v4", "redimnet2-b3")) { "Unknown model: $id" }
        return File(context.noBackupFilesDir, "models/$id")
    }

    /** Optional ReDimNet2-B3 speaker model if bundled in assets/models/ or pushed to models/redimnet2-b3/. */
    fun optionalSpeakerModel(): File? =
        directory("redimnet2-b3").listFiles()?.firstOrNull { it.isFile && it.extension == "onnx" }

    fun isInstalled(id: String): Boolean {
        val model = models.firstOrNull { it.id == id } ?: return false
        val dir = directory(id)
        return File(dir, ".verified").takeIf { it.isFile }?.readText() == model.version &&
            model.artifacts.all { File(dir, it.path.substringAfterLast('/')).length() == it.size }
    }

    @Synchronized
    fun installBundled(onProgress: (String) -> Unit = {}) {
        for (model in models) {
            if (isInstalled(model.id)) continue
            val dir = directory(model.id).also { check(it.isDirectory || it.mkdirs()) }
            File(dir, ".verified").delete()
            for (artifact in model.artifacts) {
                onProgress("Проверка модели ${model.id}…")
                val name = artifact.path.substringAfterLast('/')
                require(name.isNotEmpty() && name != "." && name != "..")
                val temp = File(dir, "$name.part")
                val destination = File(dir, name)
                try {
                    val digest = MessageDigest.getInstance("SHA-256")
                    var size = 0L
                    context.assets.open("models/${artifact.path}").use { input ->
                        temp.outputStream().use { output ->
                            val buffer = ByteArray(128 * 1024)
                            while (true) {
                                val count = input.read(buffer)
                                if (count < 0) break
                                output.write(buffer, 0, count); digest.update(buffer, 0, count); size += count
                            }
                            output.fd.sync()
                        }
                    }
                    val actual = digest.digest().joinToString("") { "%02x".format(it) }
                    check(size == artifact.size && actual == artifact.sha256) { "Модель ${model.id} повреждена: SHA-256 не совпадает" }
                    check(temp.renameTo(destination)) { "Не удалось установить модель ${model.id}" }
                } finally { temp.delete() }
            }
            val marker = File(dir, ".verified.part")
            marker.writeText(model.version)
            check(marker.renameTo(File(dir, ".verified")))
        }
        installOptionalRedimnet(onProgress)
    }

    private fun installOptionalRedimnet(onProgress: (String) -> Unit) {
        val assetName = "redimnet2-b3-vox2-lm.onnx"
        val hasAsset = runCatching { context.assets.list("models")?.contains(assetName) == true }.getOrDefault(false)
        if (!hasAsset) return
        val dir = directory("redimnet2-b3").also { if (!it.isDirectory) it.mkdirs() }
        val destination = File(dir, assetName)
        if (destination.isFile && destination.length() > 0L) return
        onProgress("Установка ReDimNet2-B3…")
        val temp = File(dir, "$assetName.part")
        try {
            context.assets.open("models/$assetName").use { input ->
                temp.outputStream().use { output ->
                    input.copyTo(output, 128 * 1024)
                    output.fd.sync()
                }
            }
            temp.renameTo(destination)
        } finally { temp.delete() }
    }

    fun verify(id: String): Boolean {
        val model = models.firstOrNull { it.id == id } ?: return false
        return model.artifacts.all { artifact ->
            val file = File(directory(id), artifact.path.substringAfterLast('/'))
            file.isFile && file.length() == artifact.size && file.inputStream().use { input ->
                val digest = MessageDigest.getInstance("SHA-256")
                val buffer = ByteArray(128 * 1024)
                while (true) { val count = input.read(buffer); if (count < 0) break; digest.update(buffer, 0, count) }
                digest.digest().joinToString("") { "%02x".format(it) } == artifact.sha256
            }
        }
    }
}
