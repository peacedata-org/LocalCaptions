package org.localcaptions.data

import android.app.ActivityManager
import android.app.Application
import android.content.ClipData
import android.content.Intent
import android.os.Build
import androidx.core.content.FileProvider
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import org.localcaptions.BuildConfig
import org.localcaptions.core.AudioChunk
import org.localcaptions.core.ExternalFrame

/** Audio callbacks only copy to a bounded queue. No logcat, contact database or credentials in the archive. */
internal class SupportReports(
    private val app: Application,
    private val journal: ReportJournal = ProfileCipher().let { cipher ->
        ReportJournal(File(app.noBackupFilesDir, "support"), cipher::encrypt, cipher::decrypt)
    },
    private val failed: () -> Unit,
) {
    private val outgoing = File(app.cacheDir, "outgoing-reports")
    private val prefs = app.getSharedPreferences("support", 0)
    @Volatile private var until = prefs.getLong("until", 0)
    @Volatile var foreground = false
    val enabled: Boolean get() = until - System.currentTimeMillis() in 1..DAY_MS
    private val worker = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val queue = Channel<() -> Unit>(160)
    private val drops = AtomicInteger()
    private val sessionStart = System.currentTimeMillis()
    private var lastError = 0L

    init {
        worker.launch {
            for (write in queue) try { write() } catch (e: Exception) {
                android.util.Log.w("Report", e.javaClass.name)
                if (System.currentTimeMillis() - lastError > 60_000) { lastError = System.currentTimeMillis(); failed() }
            }
            runCatching { journal.checkpoint(System.currentTimeMillis(), true) }
            worker.cancel()
        }
        worker.launch {
            while (isActive) {
                offer {
                    val now = System.currentTimeMillis()
                    journal.checkpoint(now)
                    outgoing.listFiles()?.filter { now - it.lastModified() > 3_600_000 }?.forEach { it.delete() }
                }
                delay(5000)
            }
        }
        log("runtime start version=${BuildConfig.VERSION_NAME} sdk=${Build.VERSION.SDK_INT} recording=$enabled")
    }

    private fun offer(write: () -> Unit) { if (!queue.trySend(write).isSuccess) drops.incrementAndGet() }
    fun log(event: String, force: Boolean = false) {
        val at = System.currentTimeMillis()
        offer {
            journal.append(ReportPart.LOG, at, "app", "$at ${event.take(2048)}")
            if (force) journal.checkpoint(System.currentTimeMillis(), true)
        }
    }

    fun enable(value: Boolean) {
        until = if (value) System.currentTimeMillis() + DAY_MS else 0L
        prefs.edit().putLong("until", until).apply()
        log("recording=$value", true)
    }

    private fun recording() = foreground && enabled
    fun frame(frame: ExternalFrame) {
        if (!recording()) return
        val data = ByteBuffer.allocate(frame.pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        data.asShortBuffer().put(frame.pcm)
        audio(ReportPart.TALK, "g2", frame.startSample, data.array(), frame.gapBefore,
            "\"direction\":${frame.direction},\"role\":\"${frame.role?.name ?: "UNKNOWN"}\",\"gap\":${frame.gapBefore},\"walking\":${frame.walking}")
    }
    fun samples(chunk: AudioChunk, part: ReportPart, glasses: Boolean) {
        if (!recording()) return
        val data = ByteBuffer.allocate(chunk.pcm.size * 2).order(ByteOrder.LITTLE_ENDIAN)
        for (v in chunk.pcm) data.putShort((v * 32768).toInt().coerceIn(-32768, 32767).toShort())
        audio(part, if (glasses) "g2" else "phone", chunk.startSample, data.array(), false, "\"direction\":null")
    }
    private fun audio(part: ReportPart, source: String, start: Long, bytes: ByteArray, gap: Boolean, note: String) {
        val now = System.currentTimeMillis()
        offer { try { journal.append(part, now, source, note, bytes, start, gap) } finally { bytes.fill(0) } }
    }
    fun sent(json: String) {
        if (!recording()) return
        val at = System.currentTimeMillis()
        offer { journal.append(ReportPart.G2, at, "sent", "{\"timeMs\":$at,\"snapshot\":$json}") }
    }

    private suspend fun <T> ordered(block: () -> T): T {
        val done = CompletableDeferred<T>()
        queue.send { try { done.complete(block()) } catch (e: Exception) { done.completeExceptionally(e) } }
        return done.await()
    }
    suspend fun clear() {
        enable(false)
        ordered { journal.clear(); outgoing.listFiles()?.forEach { it.delete() } }
    }
    suspend fun share(minutes: Int, parts: Set<ReportPart>): Intent? = withContext(Dispatchers.IO) {
        val now = System.currentTimeMillis()
        log("export version=${BuildConfig.VERSION_NAME} queueDrops=${drops.get()}")
        val files = ordered { journal.select(System.currentTimeMillis(), minutes, parts) }
        if (files.isEmpty()) return@withContext null
        val info = buildString {
            appendLine("ParaSlov ${BuildConfig.VERSION_NAME}; exported=$now; periodMinutes=$minutes; timestamps=Unix milliseconds")
            appendLine("Selected: ${parts.joinToString()}; sorted fragments: start time, input, fragment key")
            appendLine("Parts: ${files.map { it.name.split('-')[1] }.distinct()}; WAV mono 16000 Hz PCM16; G2 = sent, not confirmed displayed")
            if (ReportPart.LOG in parts) {
                appendLine("${Build.MANUFACTURER} ${Build.MODEL} Android ${Build.VERSION.RELEASE} SoC ${Build.SOC_MODEL}; runtimeStart=$sessionStart; queueDrops=${drops.get()}")
                runCatching {
                    app.getSystemService(ActivityManager::class.java).getHistoricalProcessExitReasons(app.packageName, 0, 10)
                        .filter { it.timestamp >= now - minutes * 60_000L }.forEach { appendLine("exit ${it.timestamp} reason=${it.reason} status=${it.status} pss=${it.pss}") }
                }
            }
        }
        outgoing.mkdirs()
        // Bound cached exports as well as the encrypted source journal.
        outgoing.listFiles()?.sortedByDescending { it.lastModified() }?.drop(1)?.forEach { it.delete() }
        val zip = File(outgoing, "ParaSlov-$now.zip")
        try {
            journal.archive(files, zip, info)
            val uri = FileProvider.getUriForFile(app, "${app.packageName}.reports", zip)
            Intent(Intent.ACTION_SEND).apply {
                type = "application/zip"
                putExtra(Intent.EXTRA_STREAM, uri)
                clipData = ClipData.newRawUri("ParaSlov", uri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
        } catch (e: Exception) { zip.delete(); throw e }
    }
    fun close() { foreground = false; queue.close() }
}
