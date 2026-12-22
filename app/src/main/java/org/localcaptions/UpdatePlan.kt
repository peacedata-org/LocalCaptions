package org.localcaptions

import android.util.JsonReader
import android.util.JsonToken
import org.localcaptions.core.newerStableVersion
import java.io.File
import java.io.InputStream
import java.io.InterruptedIOException
import java.security.DigestOutputStream
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipFile

internal data class UpdatePlan(
    val version: String,
    val versionCode: Int,
    val size: Long,
    val sha256: String,
    val downloadBytes: Long,
    val local: List<ModelBlock>,
)

internal data class ModelBlock(val path: String, val offset: Long, val size: Long, val sha256: String)

private val weightPath = Regex("assets/models/(?:[A-Za-z0-9_-][A-Za-z0-9_.-]*/)*[A-Za-z0-9_-][A-Za-z0-9_.-]*[.](onnx|tflite|litert)")
private val digestPattern = Regex("[0-9a-f]{64}")
private val integer = Regex("0|[1-9][0-9]*")

// Read tokens rather than coercing numbers through Double. Reject duplicate and unknown fields.
private fun JsonReader.fields(strings: Set<String>, numbers: Set<String>, models: (() -> Unit)? = null): Map<String, String> {
    val result = mutableMapOf<String, String>()
    beginObject()
    while (hasNext()) {
        val name = nextName()
        require(name !in result)
        result[name] = when {
            name in strings -> {
                require(peek() == JsonToken.STRING)
                nextString()
            }
            name in numbers -> {
                require(peek() == JsonToken.NUMBER)
                nextString().also { require(integer.matches(it)) }
            }
            name == "models" && models != null -> { models(); "" }
            else -> error("Unknown manifest field")
        }
    }
    endObject()
    require(result.size == strings.size + numbers.size + (if (models == null) 0 else 1))
    require(digestPattern.matches(result.getValue("sha256")))
    return result
}

internal fun planUpdate(installed: File, manifest: String, version: String, apkSize: Long, installedCode: Long): UpdatePlan {
    checkUpdateActive()
    require(manifest.length <= 64 * 1024 && apkSize in 1L..Int.MAX_VALUE.toLong())
    require(version.length <= 64 && newerStableVersion("v$version", "0.0.0") == version)
    val blocks = mutableListOf<ModelBlock>()
    val header = JsonReader(manifest.reader()).use { reader ->
        val fields = reader.fields(setOf("packageName", "version", "sha256"), setOf("schema", "versionCode", "size")) {
            reader.beginArray()
            var end = 0L
            while (reader.hasNext()) {
                checkUpdateActive()
                require(blocks.size < 128)
                val row = reader.fields(setOf("path", "sha256"), setOf("offset", "size"))
                val path = row.getValue("path")
                require(path.length <= 256 && weightPath.matches(path) && blocks.none { it.path == path })
                val offset = row.getValue("offset").toLong()
                val size = row.getValue("size").toLong()
                require(offset in end until apkSize && size in 1L..(apkSize - offset))
                blocks += ModelBlock(path, offset, size, row.getValue("sha256"))
                end = offset + size
            }
            reader.endArray()
        }
        require(reader.peek() == JsonToken.END_DOCUMENT)
        fields
    }
    require(header["schema"] == "1" && header["packageName"] == "org.localcaptions")
    require(header["version"] == version && header.getValue("size").toLong() == apkSize)
    val code = header.getValue("versionCode").toInt()
    require(code > 0 && code > installedCode)
    val buffer = ByteArray(128 * 1024)
    val local = ZipFile(installed).use { zip ->
        blocks.filter { block ->
            checkUpdateActive()
            val entry = zip.getEntry(block.path) ?: return@filter false
            if (entry.method != ZipEntry.STORED || entry.size != block.size) return@filter false
            val digest = MessageDigest.getInstance("SHA-256")
            zip.getInputStream(entry).use { input ->
                input.readExactly(block.size, buffer) { digest.update(buffer, 0, it) }
            }
            digest.hex() == block.sha256
        }
    }
    return UpdatePlan(version, code, apkSize, header.getValue("sha256"), apkSize - local.sumOf { it.size }, local)
}

internal fun reconstructUpdate(
    plan: UpdatePlan, installed: File, output: File,
    range: (Long, Long) -> InputStream, progress: (Long) -> Unit,
) {
    require(output.canonicalFile != installed.canonicalFile)
    try {
        checkUpdateActive()
        val digest = MessageDigest.getInstance("SHA-256")
        val buffer = ByteArray(128 * 1024)
        var downloaded = 0L
        ZipFile(installed).use { zip ->
            DigestOutputStream(output.outputStream(), digest).use { out ->
                var position = 0L
                // Only retained entries split the network stream; missing weights stay in the gap.
                fun downloadUntil(end: Long) {
                    if (end == position) return
                    checkUpdateActive()
                    range(position, end - 1).use { input ->
                        input.readExactly(end - position, buffer) { count ->
                            out.write(buffer, 0, count)
                            downloaded += count
                            progress(downloaded)
                        }
                    }
                }
                for (block in plan.local) {
                    downloadUntil(block.offset)
                    zip.getInputStream(checkNotNull(zip.getEntry(block.path))).use { input ->
                        input.readExactly(block.size, buffer) { out.write(buffer, 0, it) }
                    }
                    position = block.offset + block.size
                }
                downloadUntil(plan.size)
            }
        }
        checkUpdateActive()
        check(downloaded == plan.downloadBytes && output.length() == plan.size && digest.hex() == plan.sha256)
    } catch (failure: Throwable) {
        output.delete()
        throw failure
    }
}

private inline fun InputStream.readExactly(size: Long, buffer: ByteArray, consume: (Int) -> Unit) {
    var left = size
    while (left > 0) {
        checkUpdateActive()
        val count = read(buffer, 0, minOf(buffer.size.toLong(), left).toInt())
        check(count > 0)
        consume(count)
        left -= count
    }
    checkUpdateActive()
    check(read() == -1)
}

private fun checkUpdateActive() {
    if (Thread.currentThread().isInterrupted) throw InterruptedIOException()
}

private fun MessageDigest.hex() = digest().joinToString("") { "%02x".format(it) }
