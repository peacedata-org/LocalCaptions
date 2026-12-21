package org.localcaptions.data

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class ReportJournalTest {
    @get:Rule val folder = TemporaryFolder()
    private val now = 1_800_000_000_000L
    private val pass: (ByteArray, String) -> ByteArray = { bytes, _ -> bytes.copyOf() }
    private val journal by lazy { ReportJournal(folder.newFolder(), pass, pass) }

    @Test fun exportOnlyExplicitlySelectedPartsAndTimeRange() {
        journal.append(ReportPart.LOG, now - 61 * 60_000, "app", "old")
        journal.append(ReportPart.LOG, now, "app", "technical")
        journal.append(ReportPart.G2, now, "sent", "private text")
        for (kind in listOf(ReportPart.TALK, ReportPart.CONTACT, ReportPart.CALIBRATION)) {
            journal.append(kind, now, "g2", "\"direction\":42", byteArrayOf(1,2,3,4), 9600)
        }
        val selected = journal.select(now, 60, setOf(ReportPart.LOG))
        assertEquals(1, selected.size)
        val out = folder.newFile()
        journal.archive(selected, out, "metadata")
        ZipFile(out).use { zip ->
            val entries = zip.entries().toList()
            assertEquals(2, entries.size)
            assertEquals("technical\n", zip.getInputStream(entries.single { it.name.endsWith(".log") }).reader().readText())
        }
        assertEquals(6, journal.select(now, 1440, ReportPart.entries.toSet()).size)
        assertEquals(1, journal.select(now, 15, setOf(ReportPart.CALIBRATION)).size)
        assertEquals(1, journal.select(now, 15, setOf(ReportPart.CONTACT)).size)
        journal.clear()
        assertTrue(journal.select(now, 1440, ReportPart.entries.toSet()).isEmpty())
    }

    @Test fun countsIncludeFreshFragmentsWithoutDecrypting() {
        val journal = ReportJournal(folder.newFolder(), pass, { _, _ -> error("unexpected decrypt") })
        journal.append(ReportPart.TEXT, now - 16 * 60_000, "phone", "{}")
        journal.append(ReportPart.TEXT, now, "phone", "{}")
        journal.append(ReportPart.TEXT, now, "phone", "{}")
        val parts = ReportPart.entries.toSet()
        val counts = journal.select(now, 15, parts).fragmentCounts()
        assertEquals(1, counts.getValue(ReportPart.TEXT))
        assertEquals(0, counts.getValue(ReportPart.G2))
        assertEquals(2, journal.select(now, 60, parts).fragmentCounts().getValue(ReportPart.TEXT))
    }

    @Test fun wavIs16kMonoLittleEndianAndFrameOffsetsRestartAfterGap() {
        val pcm = byteArrayOf(3, 0, 4, 0)
        for ((i, start) in listOf(9000L, 9002L, 12000L).withIndex()) {
            journal.append(ReportPart.TALK, now + i, "g2", "\"direction\":5", pcm, start)
        }
        val out = folder.newFile()
        val files = journal.select(now + 3, 15, setOf(ReportPart.TALK))
        assertEquals(2, files.size)
        journal.archive(files, out, "")
        ZipFile(out).use { zip ->
            val waves = zip.entries().toList().filter { it.name.endsWith(".wav") }
            for ((i, wave) in waves.withIndex()) {
                val bytes = zip.getInputStream(wave).readBytes()
                val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
                assertEquals("RIFF", String(bytes, 0, 4)); assertEquals(16000, buf.getInt(24))
                assertEquals(1, buf.getShort(22).toInt()); assertEquals(16, buf.getShort(34).toInt())
                assertEquals(bytes.size - 44, buf.getInt(40))
                assertArrayEquals(if (i == 0) pcm + pcm else pcm, bytes.copyOfRange(44, bytes.size))
                val sidecar = zip.getEntry(wave.name.removeSuffix(".wav") + ".direction.jsonl")
                val rows = zip.getInputStream(sidecar).bufferedReader().readLines()
                assertTrue(rows.first().contains("\"startSample\":0,"))
                if (i == 0) assertTrue(rows.last().contains("\"startSample\":2,"))
            }
        }
    }

    @Test fun expiredFragmentsArePrunedAndNoPlaintextFallbackOnEncryptionFailure() {
        journal.append(ReportPart.LOG, now - DAY_MS - 1, "app", "expired")
        assertTrue(journal.select(now, 1440, setOf(ReportPart.LOG)).isEmpty())
        val root = folder.newFolder()
        val broken = ReportJournal(root, { _, _ -> error("unavailable") }, pass)
        broken.append(ReportPart.CONTACT, now, "phone", "test", byteArrayOf(1, 0))
        assertThrows(IllegalStateException::class.java) { broken.checkpoint(now, true) }
        assertTrue(root.listFiles()!!.isEmpty())
    }
}
