package org.localcaptions

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeTrue
import org.junit.Test
import java.io.File
import java.io.InputStream
import java.nio.file.Files
import java.security.DigestInputStream
import java.security.MessageDigest

class PartialUpdateDeviceTest {
    @Test fun reconstructFromInstalledApk() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("partialUpdateDevice") == "true")
        val context = InstrumentationRegistry.getInstrumentation().targetContext
        val installed = File(context.applicationInfo.sourceDir)
        val fixtures = File(context.cacheDir, "partial-update-fixture")
        val target = File(fixtures, "target.apk")
        val manifest = File(fixtures, "manifest.json")
        require(manifest.length() in 1L..65536L && target.isFile)
        // Only the planner sees a fictitious older installation. Never call the installer.
        val plan = planUpdate(installed, manifest.readText(), "0.1.6", target.length(), installedCode = 6L)
        assertEquals(7, plan.versionCode)
        assertTrue(plan.downloadBytes in 1L until target.length())
        val dir = Files.createTempDirectory(context.cacheDir.toPath(), "partial-test-").toFile()
        try {
            val output = File(dir, "rebuilt.bin")
            var requested = 0L
            var received = 0L
            reconstructUpdate(plan, installed, output, range = { start, end ->
                require(start in 0L..end && end < target.length())
                requested += end - start + 1
                object : InputStream() {
                    private val source = target.inputStream().apply { channel.position(start) }
                    private var left = end - start + 1
                    override fun read(): Int = if (left == 0L) -1 else source.read().also { if (it >= 0) left-- }
                    override fun read(b: ByteArray, off: Int, len: Int): Int {
                        if (len == 0) return 0
                        if (left == 0L) return -1
                        return source.read(b, off, minOf(left, len.toLong()).toInt()).also { if (it > 0) left -= it }
                    }
                    override fun close() = source.close()
                }
            }, progress = { received = it })
            assertEquals(plan.downloadBytes, requested)
            assertEquals(requested, received)
            assertEquals(target.length(), received + plan.local.sumOf { it.size })
            assertEquals(target.length(), output.length())
            val digest = MessageDigest.getInstance("SHA-256")
            DigestInputStream(output.inputStream(), digest).use { input ->
                val buffer = ByteArray(128 * 1024)
                while (input.read(buffer) != -1) Unit
            }
            assertEquals(plan.sha256, digest.digest().joinToString("") { "%02x".format(it) })
            println("Rebuilt ${output.length()} bytes, fixture ranges: $received bytes")
        } finally {
            check(dir.deleteRecursively())
        }
    }
}
