package org.localcaptions.data

import java.util.zip.ZipFile
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class DiagnosticSummaryTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun reconnectAndBackupRequestDoNotProveRecoveryOrCapture() {
        val summary = DiagnosticSummary()
        listOf(
            "1000 G2 transport lost",
            "1010 G2 close conn=1 code=1006 remote=true cause=socket",
            "1020 fallback phone requested ageMs=1240",
            "1030 G2 open conn=2 replaced=false",
            "1040 G2 control=Start",
            "1050 G2 stats conn=2 rx=0 lastRxMs=0 ack=-1",
            "1060 G2 stats conn=1 rx=30 lastRxMs=80 ack=-1",
            "1070 RTF вычислений: 0.1 g2AgeMs=70",
        ).forEach(summary::accept)
        val before = summary.render()
        assertTrue(before.contains("Разрывы G2: 1. Подтверждённые возвраты звука: 0"))
        assertTrue(before.contains("Включения резервного микрофона: 0"))
        assertTrue(before.contains("возврат звука не подтверждён"))
        assertTrue(before.contains("обрыв без штатного закрытия, код 1006"))
        assertTrue(before.contains("клиента G2: нет данных"))
        summary.accept("1080 listening=true paused=false g2=true backup=true")
        summary.accept("1090 listening=true paused=false g2=true backup=true error=true")
        summary.accept("1100 G2 stats conn=2 rx=1 lastRxMs=10 ack=6 ackAgeMs=15 frames=8 retries=1 displayErrors=2 visible=false")
        summary.accept("1110 fallback phone stopped")
        summary.accept("1120 G2 transport lost")
        summary.accept("1130 RTF вычислений: 0.1 g2AgeMs=2")
        summary.accept("1140 G2 stats conn=3 rx=10 lastRxMs=1 ack=-1")
        val after = summary.render()
        assertTrue(after.contains("Разрывы G2: 2. Подтверждённые возвраты звука: 2"))
        assertTrue(after.contains("Включения резервного микрофона: 1"))
        assertTrue(after.contains("ack=6 (получение, не показ)"))
        assertTrue(after.contains("ошибок дисплея=2, видимость=нет"))
        assertFalse(after.contains("возврат звука не подтверждён"))
    }

    @Test fun legacyCountersExcludeBaselineAndHandleResetWithoutCopyingErrorText() {
        val summary = DiagnosticSummary()
        summary.accept("1000 RTF вычислений: 0.1 asrDrops=42 speakerDrops=30 g2AgeMs=null")
        summary.accept("2000 RTF вычислений: 0.1 asrDrops=45 speakerDrops=31 g2AgeMs=null")
        summary.accept("3000 RTF вычислений: 0.1 asrDrops=1 speakerDrops=0 g2AgeMs=null")
        summary.accept("4000 pipeline error: PRIVATE G2 transport lost")
        val text = summary.render()
        assertTrue(text.contains("asrDrops=4, speakerDrops=1"))
        assertTrue(text.contains("Ошибки обработки: 1"))
        assertTrue(text.contains("1970-01-01T00:00:04Z — ошибка обработки звука"))
        assertTrue(text.contains("Разрывы G2: 0"))
        assertFalse(text.contains("PRIVATE"))
    }

    @Test fun onlySelectedLogFragmentsContributeToFirstZipEntry() {
        val pass: (ByteArray, String) -> ByteArray = { bytes, _ -> bytes.copyOf() }
        val journal = ReportJournal(folder.newFolder(), pass, pass)
        val now = 1_800_000_000_000L
        journal.append(ReportPart.LOG, now - 1_000_000, "app", "${now - 1_000_000} G2 transport lost")
        journal.append(ReportPart.LOG, now, "app", "$now foreground")
        journal.append(ReportPart.TEXT, now, "app", "$now G2 transport lost")
        fun report(vararg parts: ReportPart): String {
            val selected = journal.select(now, 15, parts.toSet())
            val out = folder.newFile()
            journal.archive(selected, out, "metadata")
            return ZipFile(out).use { zip ->
                assertEquals(selected.size + 1, zip.size())
                val first = zip.entries().nextElement()
                assertEquals("report.txt", first.name)
                zip.getInputStream(first).bufferedReader().use { it.readText() }
            }
        }
        assertEquals("metadata", report(ReportPart.TEXT))
        assertTrue(report(ReportPart.TEXT, ReportPart.LOG).contains("Разрывы G2: 0"))
    }
}
