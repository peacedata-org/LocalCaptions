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

    @org.junit.Before fun attachProviderForCurrentSandbox() {
        // Robolectric creates a new cache directory per test, but AndroidX caches roots by authority.
        val app = RuntimeEnvironment.getApplication()
        val info = checkNotNull(app.packageManager.resolveContentProvider(app.packageName + ".reports",
            android.content.pm.PackageManager.GET_META_DATA))
        androidx.core.content.FileProvider().attachInfo(app, info)
    }

    @Test fun backgroundRequiresSeparateConsentAndActiveService() = runBlocking {
        val app = RuntimeEnvironment.getApplication()
        app.getSharedPreferences("support", 0).edit().clear().putLong("until", System.currentTimeMillis() + DAY_MS).apply()
        val pass: (ByteArray, String) -> ByteArray = { b, _ -> b.copyOf() }
        val reports = SupportReports(app, ReportJournal(folder.newFolder(), pass, pass)) { error("journal failed") }
        try {
            assertTrue(reports.enabled)
            assertFalse(reports.backgroundEnabled)
            reports.backgroundActive = true
            reports.text("{}")
            reports.backgroundActive = false
            reports.enable(true, background = true)
            reports.sent("{}")
            assertTrue(reports.counts(15).all { it.key == ReportPart.LOG || it.value == 0 })
            reports.backgroundActive = true
            val sample = AudioChunk("test", 0, 16000, FloatArray(800))
            reports.samples(sample, ReportPart.CONTACT, false)
            reports.samples(sample, ReportPart.CALIBRATION, true)
            reports.frame(ExternalFrame(0, ShortArray(800), 42, SpeakerRole.OTHER))
            reports.sent("{}")
            reports.text("{}")
            val counts = reports.counts(15)
            for (part in ReportPart.entries - ReportPart.LOG) {
                val allowed = part in setOf(ReportPart.TALK, ReportPart.TEXT, ReportPart.G2)
                assertEquals(if (allowed) 1 else 0, counts.getValue(part))
            }
            val send = checkNotNull(reports.share(15, setOf(ReportPart.TEXT)))
            val uri = send.clipData!!.getItemAt(0).uri!!
            ZipInputStream(checkNotNull(app.contentResolver.openInputStream(uri))).use { zip ->
                assertEquals("report.txt", zip.nextEntry.name)
                val info = zip.readBytes().decodeToString()
                assertTrue(info.contains("G2 available=1 selected=false empty=false"))
                assertTrue(info.contains("CONTACT available=0 selected=false empty=true"))
                val path = zip.nextEntry.name
                assertTrue(path.startsWith("TEXT/") && path.endsWith(".jsonl"))
                val line = zip.readBytes().decodeToString()
                assertTrue(line.startsWith("{\"timeMs\":"))
                assertTrue(line.endsWith(",\"snapshot\":{}}\n"))
                assertNull(zip.nextEntry)
            }
            reports.enable(true)
            assertFalse(reports.backgroundEnabled)
            reports.text("{}")
            assertEquals(1, reports.counts(15).getValue(ReportPart.TEXT))
            reports.enable(true, background = true)
            reports.clear()
            assertFalse(reports.enabled || reports.backgroundEnabled || reports.backgroundActive)
        } finally { reports.close() }
    }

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
