package org.localcaptions

import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.InterruptedIOException
import java.security.MessageDigest
import java.util.zip.CRC32
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class UpdatePlanTest {
    @get:Rule val folder = TemporaryFolder()
    private val installed by lazy {
        folder.newFile("old.apk").also { file ->
            ZipOutputStream(file.outputStream()).use { zip ->
                fun add(name: String, data: String) {
                    val bytes = data.toByteArray()
                    zip.putNextEntry(ZipEntry("assets/models/$name").apply {
                        method = ZipEntry.STORED
                        size = bytes.size.toLong()
                        crc = CRC32().apply { update(bytes) }.value
                    })
                    zip.write(bytes)
                    zip.closeEntry()
                }
                add("a.onnx", "aaa")
                add("b.tflite", "old")
                add("sub/d.litert", "ddd")
            }
        }
    }
    private val output by lazy { folder.newFile("new.apk") }
    private val target = "!aaa-bbb-ccc-ddd?"
    private fun hash(value: String) = MessageDigest.getInstance("SHA-256").digest(value.toByteArray())
        .joinToString("") { "%02x".format(it) }
    private val manifest = """{
        "schema":1,"packageName":"org.localcaptions","version":"0.1.7","versionCode":8,
        "size":17,"sha256":"${hash(target)}","models":[
        {"path":"assets/models/a.onnx","offset":1,"size":3,"sha256":"${hash("aaa")}"},
        {"path":"assets/models/b.tflite","offset":5,"size":3,"sha256":"${hash("bbb")}"},
        {"path":"assets/models/c.onnx","offset":9,"size":3,"sha256":"${hash("ccc")}"},
        {"path":"assets/models/sub/d.litert","offset":13,"size":3,"sha256":"${hash("ddd")}"}]
    }"""
    private fun plan(json: String = manifest) = planUpdate(installed, json, "0.1.7", 17, 7)
    private fun part(start: Long, end: Long) = target.substring(start.toInt(), end.toInt() + 1)

    @Test fun onlyMatchingStoredWeightsSplitInclusiveRanges() {
        val plan = plan()
        assertEquals(11L, plan.downloadBytes)
        val requests = mutableListOf<LongRange>()
        val progress = mutableListOf<Long>()
        reconstructUpdate(plan, installed, output, { start, end ->
            requests += start..end
            part(start, end).byteInputStream()
        }) { progress += it }
        assertEquals(listOf(0L..0L, 4L..12L, 16L..16L), requests)
        assertEquals(listOf(1L, 10L, 11L), progress)
        assertArrayEquals(target.toByteArray(), output.readBytes())
    }

    @Test fun rejectsInvalidManifestBeforeReconstruction() {
        for ((from, to) in listOf(
            "org.localcaptions" to "other", "0.1.7" to "0.1.8", "Code\":8" to "Code\":7",
            "Code\":8" to "Code\":2147483648", "schema\":1" to "schema\":1,\"schema\":1",
            "size\":17" to "size\":18", "size\":3" to "size\":0", "size\":3" to "size\":9223372036854775807",
            "offset\":5" to "offset\":3", "offset\":13" to "offset\":15", "offset\":1" to "offset\":-1",
            "offset\":5" to "offset\":5.0", "offset\":5" to "offset\":\"5\"",
            "c.onnx" to "a.onnx", "a.onnx" to "../a.onnx", "a.onnx" to "a.txt",
            "assets/models" to "assets/other", hash("bbb") to "bad", hash(target) to hash(target).uppercase(),
        )) {
            assertThrows("$from -> $to", Exception::class.java) { plan(manifest.replace(from, to)) }
        }
        assertThrows(Exception::class.java) { plan(manifest + "{}") }
    }

    @Test fun interruptionStopsBeforeFirstRequest() {
        val plan = plan()
        val file = output
        try {
            Thread.currentThread().interrupt()
            assertThrows(InterruptedIOException::class.java) {
                reconstructUpdate(plan, installed, file, { _, _ -> error("Unexpected request") }) {}
            }
        } finally {
            Thread.interrupted()
        }
        assertFalse(file.exists())
    }

    @Test fun removesPartialOutputOnBadLengthCorruptionOrCancellation() {
        val plan = plan()
        for (replacement in listOf("", "!!", "x")) {
            assertThrows(IllegalStateException::class.java) {
                reconstructUpdate(plan, installed, output, { start, end ->
                    (if (start == 0L) replacement else part(start, end)).byteInputStream()
                }) {}
            }
            assertFalse(output.exists())
        }
        assertThrows(InterruptedIOException::class.java) {
            reconstructUpdate(plan, installed, output, { a, b -> part(a, b).byteInputStream() }) {
                throw InterruptedIOException()
            }
        }
        assertFalse(output.exists())
    }
}
