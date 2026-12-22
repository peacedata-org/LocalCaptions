package org.localcaptions.data

import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.UUID
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Separate consent and export boundaries. No access to the contacts or history databases. */
enum class ReportPart(val title: String) {
    LOG("Ошибки и работа приложения"), TALK("Звук разговоров"), CONTACT("Запись и проверка голосов в контактах"),
    CALIBRATION("Калибровка владельца"), G2("Субтитры и имена, отправленные на очки"),
    TEXT("Текст и подписи на телефоне"),
}

internal val File.reportPart: ReportPart get() = ReportPart.valueOf(name.split('-')[1])

internal fun List<File>.fragmentCounts(): Map<ReportPart, Int> {
    val totals = groupingBy { it.reportPart }.eachCount()
    return ReportPart.entries.associateWith { totals[it] ?: 0 }
}

internal const val DAY_MS = 86_400_000L

/** Single writer. One encrypted fragment per input / interruption / 30 seconds; never spool plain PCM. */
internal class ReportJournal(
    private val dir: File,
    private val encrypt: (ByteArray, String) -> ByteArray,
    private val decrypt: (ByteArray, String) -> ByteArray,
    private val maxBytes: Long = 128L * 1024 * 1024,
) {
    private class Fragment(val at: Long, val source: String) {
        val audio = ByteArrayOutputStream()
        val notes = StringBuilder()
        var next = -1L
    }
    private val open = mutableMapOf<ReportPart, Fragment>()

    fun append(kind: ReportPart, at: Long, source: String, note: String, pcm: ByteArray? = null, start: Long = 0, gap: Boolean = false) {
        val old = open[kind]
        if (old != null && (gap || old.source != source || at !in old.at until old.at + 30_000 ||
            old.notes.length >= 256_000 || old.audio.size() >= 960_000 || (pcm != null && old.next != start))) flush(kind)
        val part = open.getOrPut(kind) { Fragment(at, source) }
        if (pcm != null) {
            part.notes.append("{\"startSample\":${part.audio.size() / 2},\"sourceSample\":$start,\"timeMs\":$at,$note}\n")
            part.audio.write(pcm)
            part.next = start + pcm.size / 2
        } else part.notes.append(note).append('\n')
    }

    private fun flush(kind: ReportPart) {
        val part = open.remove(kind) ?: return
        val name = "${part.at}-${kind.name}-${part.source}-${UUID.randomUUID()}"
        val packed = ByteArrayOutputStream()
        DataOutputStream(packed).use { it.writeInt(part.audio.size()); part.audio.writeTo(it); it.write(part.notes.toString().toByteArray()) }
        val plain = packed.toByteArray()
        try {
            dir.mkdirs()
            val file = File(dir, name)
            val tmp = File(dir, "$name.tmp")
            try {
                tmp.writeBytes(encrypt(plain, "report-v1:$name"))
                check(tmp.renameTo(file))
            } finally { tmp.delete() }
        } finally { plain.fill(0) }
    }

    fun checkpoint(now: Long, force: Boolean = false) {
        open.keys.toList().forEach { kind ->
            if (force || now - open.getValue(kind).at >= (if (kind == ReportPart.LOG) 5_000L else 30_000L)) flush(kind)
        }
        var bytes = 0L
        for (f in dir.listFiles().orEmpty().sortedByDescending { it.name }) {
            val at = f.name.substringBefore('-').toLongOrNull() ?: continue
            if (f.name.endsWith(".tmp") || at !in now - DAY_MS..now || bytes + f.length() > maxBytes) f.delete()
            else bytes += f.length()
        }
    }

    fun clear() { open.clear(); dir.listFiles()?.forEach { it.delete() } }

    fun select(now: Long, minutes: Int, parts: Set<ReportPart>): List<File> {
        require(minutes in setOf(15, 60, 1440) && parts.isNotEmpty())
        checkpoint(now, force = true)
        return dir.listFiles().orEmpty().filter { f ->
            val at = f.name.substringBefore('-').toLongOrNull() ?: return@filter false
            at in (now - minutes * 60_000L)..now && parts.any { f.name.startsWith("$at-${it.name}-") } && !f.name.endsWith(".tmp")
        }.sortedBy { it.name }
    }

    /** Read immutable files off the capture worker. Fail closed if a selected fragment was removed. */
    fun archive(files: List<File>, out: File, info: String) {
        require(files.isNotEmpty())
        ZipOutputStream(out.outputStream().buffered()).use { zip ->
            fun entry(path: String, bytes: ByteArray) {
                zip.putNextEntry(ZipEntry(path)); zip.write(bytes); zip.closeEntry()
            }
            // Keep report.txt first for streaming readers. Only LOG needs a second pass.
            val summary = DiagnosticSummary()
            for (file in files) {
                if (file.reportPart != ReportPart.LOG) continue
                val plain = decrypt(file.readBytes(), "report-v1:${file.name}")
                try {
                    if (DataInputStream(plain.inputStream()).readInt() == 0) {
                        plain.inputStream(4, plain.size - 4).bufferedReader().useLines { lines ->
                            lines.forEach(summary::accept)
                        }
                    }
                } finally { plain.fill(0) }
            }
            entry("report.txt", (info + summary.render()).toByteArray())
            for (file in files) {
                val (at, kind, source) = file.name.split('-')
                val base = "$kind/$at-$source-${file.name.substringAfter("$source-").take(8)}"
                val plain = decrypt(file.readBytes(), "report-v1:${file.name}")
                try {
                    val size = DataInputStream(plain.inputStream()).readInt()
                    require(size in 0..plain.size - 4 && size % 2 == 0)
                    if (size > 0) {
                        zip.putNextEntry(ZipEntry("$base.wav")); zip.write(wavHeader(size)); zip.write(plain, 4, size); zip.closeEntry()
                    }
                    val suffix = when { size > 0 -> "direction.jsonl"; kind == "LOG" -> "log"; else -> "jsonl" }
                    zip.putNextEntry(ZipEntry("$base.$suffix")); zip.write(plain, size + 4, plain.size - size - 4); zip.closeEntry()
                } finally { plain.fill(0) }
            }
        }
    }

    private fun wavHeader(size: Int) = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
        put("RIFF".toByteArray()); putInt(size + 36); put("WAVEfmt ".toByteArray()); putInt(16)
        putShort(1); putShort(1); putInt(16000); putInt(32000); putShort(2); putShort(16)
        put("data".toByteArray()); putInt(size)
    }.array()
}
