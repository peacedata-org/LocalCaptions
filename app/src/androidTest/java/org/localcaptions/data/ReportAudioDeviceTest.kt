package org.localcaptions.data

import android.app.Application
import android.content.Intent
import android.net.Uri
import androidx.core.content.FileProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder.LITTLE_ENDIAN
import java.util.UUID
import java.util.zip.ZipInputStream
import kotlin.math.PI
import kotlin.math.sin
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.localcaptions.core.AudioChunk
import org.localcaptions.core.ExternalFrame

@RunWith(AndroidJUnit4::class)
class ReportAudioDeviceTest {
    @Test fun allPartsRoundTripThroughSharedUri() = runBlocking {
        val target = InstrumentationRegistry.getInstrumentation().targetContext
        val id = "report-test-${UUID.randomUUID()}"
        val cache = File(target.cacheDir, "outgoing-reports/$id")
        val storage = File(target.noBackupFilesDir, id)
        val authority = "${target.packageName}.reports"
        // Resolve the provider's cached path strategy against the real application first.
        FileProvider.getUriForFile(target, authority, File(cache, "outgoing-reports/probe.zip"))
        val app = object : Application() {
            init { attachBaseContext(target) }
            override fun getCacheDir() = cache
            override fun getSharedPreferences(name: String, mode: Int) =
                target.getSharedPreferences("$id-$name", mode)
        }
        val cipher = ProfileCipher()
        val journal = ReportJournal(storage, cipher::encrypt, cipher::decrypt)
        val tone = ShortArray(16000) { (12000 * sin(2 * PI * 440 * it / 16000)).toInt().toShort() }
        val pcm = ByteBuffer.allocate(tone.size * 2).order(LITTLE_ENDIAN).apply { asShortBuffer().put(tone) }.array()
        val audio = listOf(ReportPart.TALK, ReportPart.CONTACT, ReportPart.CALIBRATION)
        try {
            val now = System.currentTimeMillis()
            for (age in listOf(120, 30)) {
                val at = now - age * 60_000L
                journal.append(ReportPart.TALK, at, "g2", "\"direction\":null", pcm.copyOf(age * 2))
                for (part in listOf(ReportPart.TEXT, ReportPart.G2)) {
                    journal.append(part, at, "fixture", "{\"age\":$age}")
                }
            }
            journal.checkpoint(now, true)
            val reports = SupportReports(app, journal) {}
            try {
                reports.foreground = true
                reports.enable(true)
                reports.frame(ExternalFrame(0, tone, 45, null))
                val chunk = AudioChunk(id, 0, 16000, FloatArray(tone.size) { tone[it] / 32768f })
                for (part in audio.drop(1)) reports.samples(chunk, part, false)
                reports.text("{\"text\":\"телефон\"}")
                reports.sent("{\"text\":\"очки\"}")
                for (minutes in listOf(15, 60, 1440)) {
                    val intent = requireNotNull(reports.share(minutes, ReportPart.entries.toSet()))
                    assertEquals(Intent.ACTION_SEND, intent.action)
                    assertEquals("application/zip", intent.type)
                    assertTrue(intent.flags and Intent.FLAG_GRANT_READ_URI_PERMISSION != 0)
                    val uri = requireNotNull(intent.getParcelableExtra(Intent.EXTRA_STREAM, Uri::class.java))
                    assertEquals(intent.clipData!!.getItemAt(0).uri, uri)
                    assertEquals("content", uri.scheme)
                    assertEquals(authority, uri.authority)
                    assertEquals(listOf("reports", id, "outgoing-reports"), uri.pathSegments.dropLast(1))
                    val files = mutableMapOf<String, ByteArray>()
                    ZipInputStream(requireNotNull(target.contentResolver.openInputStream(uri))).use { zip ->
                        while (true) {
                            val entry = zip.nextEntry ?: break
                            assertNull(files.put(entry.name, zip.readBytes()))
                        }
                    }
                    val info = files.getValue("report.txt").decodeToString()
                    assertTrue(info.contains("periodMinutes=$minutes;"))
                    for (part in ReportPart.entries) {
                        assertTrue(info.lineSequence().any { it.startsWith("$part available=") &&
                            it.endsWith("selected=true empty=false") })
                    }
                    assertTrue(files.any { (name, bytes) -> name.startsWith("LOG/") && bytes.isNotEmpty() })
                    val ages = listOf(120, 30).filter { it < minutes }
                    for ((part, marker) in mapOf(ReportPart.TEXT to "телефон", ReportPart.G2 to "очки")) {
                        val lines = files.filterKeys { it.startsWith("$part/") && it.endsWith(".jsonl") }
                            .toSortedMap().values.map { it.decodeToString().trim() }
                        assertEquals(ages.map { "{\"age\":$it}" }, lines.dropLast(1))
                        assertTrue(lines.last().contains(marker))
                    }
                    for (part in audio) {
                        val waves = files.filterKeys { it.startsWith("$part/") && it.endsWith(".wav") }.toSortedMap()
                        val sizes = if (part == ReportPart.TALK) ages + tone.size else listOf(tone.size)
                        assertEquals(sizes.size, waves.size)
                        waves.values.zip(sizes).forEach { (wav, samples) -> checkWave(wav, pcm.copyOf(samples * 2)) }
                    }
                }
            } finally { reports.close() }
        } finally {
            target.deleteSharedPreferences("$id-support")
            cache.deleteRecursively()
            storage.deleteRecursively()
        }
    }

    private fun checkWave(wav: ByteArray, pcm: ByteArray) {
        assertEquals(44 + pcm.size, wav.size)
        val header = ByteBuffer.wrap(wav).order(LITTLE_ENDIAN)
        assertEquals("RIFF", wav.decodeToString(0, 4))
        assertEquals(36 + pcm.size, header.getInt(4))
        assertEquals("WAVEfmt ", wav.decodeToString(8, 16))
        assertEquals(1, header.getShort(20).toInt())
        assertEquals(1, header.getShort(22).toInt())
        assertEquals(16000, header.getInt(24))
        assertEquals(16, header.getShort(34).toInt())
        assertEquals("data", wav.decodeToString(36, 40))
        assertEquals(pcm.size, header.getInt(40))
        assertArrayEquals(pcm, wav.copyOfRange(44, wav.size))
    }
}
