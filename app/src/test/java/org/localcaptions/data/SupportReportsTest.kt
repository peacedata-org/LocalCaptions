package org.localcaptions.data

import android.content.Intent
import java.util.zip.ZipInputStream
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.localcaptions.core.AudioChunk
import org.localcaptions.core.ExternalFrame
import org.localcaptions.core.SpeakerRole
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34])
class SupportReportsTest {
    @get:Rule val folder = TemporaryFolder()

    @Test fun chooserGrantAndConsentAreIndependentOfCategorySelection() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        val pass: (ByteArray, String) -> ByteArray = { b, _ -> b.copyOf() }
        val reports = SupportReports(app, ReportJournal(folder.newFolder(), pass, pass)) { error("journal failed") }
        try {
            withTimeout(15_000) {
                val sample = AudioChunk("not-for-export", 0, 16000, FloatArray(800) { .12f })
                val sensitive = ReportPart.entries.toSet() - ReportPart.LOG
                reports.foreground = true
                reports.enable(false)
                reports.samples(sample, ReportPart.CONTACT, false)
                reports.sent("{}")
                assertNull(reports.share(15, sensitive))
                reports.enable(true)
                reports.foreground = false
                reports.samples(sample, ReportPart.CALIBRATION, true)
                assertNull(reports.share(15, sensitive))
                reports.foreground = true
                reports.frame(ExternalFrame(0, ShortArray(800), 42, SpeakerRole.OTHER))
                reports.samples(sample, ReportPart.CALIBRATION, true)
                reports.samples(sample, ReportPart.CONTACT, false)
                reports.sent("{\"captions\":[]}")
                val send = checkNotNull(reports.share(60, setOf(ReportPart.CALIBRATION, ReportPart.G2)))
                assertEquals(Intent.ACTION_SEND, send.action)
                assertEquals("application/zip", send.type)
                assertEquals(Intent.FLAG_GRANT_READ_URI_PERMISSION, send.flags)
                val uri = send.clipData!!.getItemAt(0).uri!!
                assertEquals("content", uri.scheme)
                assertEquals(app.packageName + ".reports", uri.authority)
                val paths = ZipInputStream(checkNotNull(app.contentResolver.openInputStream(uri))).use { zip ->
                    generateSequence { zip.nextEntry }.map { it.name }.toList()
                }
                assertEquals(4, paths.size)
                assertTrue(paths.any { it.startsWith("CALIBRATION/") && it.endsWith(".wav") })
                assertTrue(paths.any { it.startsWith("G2/") && it.endsWith(".jsonl") })
                assertFalse(paths.any { it.startsWith("TALK/") || it.startsWith("CONTACT/") || it.startsWith("LOG/") })
                reports.clear()
                assertFalse(reports.enabled)
                assertNull(reports.share(60, sensitive))
            }
        } finally { reports.close() }
    }
}
