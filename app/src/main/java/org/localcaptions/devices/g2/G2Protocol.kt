package org.localcaptions.devices.g2

import org.json.JSONObject
import org.localcaptions.core.*
import java.nio.ByteBuffer
import java.nio.ByteOrder

const val G2_PORT = 17834
internal const val G2_SAMPLES = 800
internal const val G2_MESSAGE_LIMIT = 12_288

internal data class G2Audio(val sequence: Long, val frame: ExternalFrame)
internal enum class G2Mode { DICTATION, CONVERSATION }
internal sealed interface G2Message
internal data class G2Ack(val ack: Int, val frames: Int, val retries: Int, val displayErrors: Int,
    val visible: Boolean) : G2Message

internal sealed interface G2Control : G2Message {
    data class Start(val mode: G2Mode) : G2Control
    data class Head(val sample: Long, val motion: String, val roll: Int) : G2Control {
        val weight: Double get() {
            val movement = when (motion) { "moving" -> .5; "walking" -> .6; else -> 1.0 }
            return movement * (1 - (kotlin.math.abs(roll.toDouble()) - 10).coerceIn(0.0, 30.0) * .02)
        }
    }
    data object Stop : G2Control
    data object Gap : G2Control
}

internal fun parseAudio(data: ByteBuffer): G2Audio? {
    val b = data.slice().order(ByteOrder.LITTLE_ENDIAN)
    if (b.remaining() != 20 + G2_SAMPLES * 2) return null
    if (b.get().toInt() != 1 || b.get().toInt() != 1) return null
    val role = when (b.get().toInt()) { 0 -> null; 1 -> SpeakerRole.SELF; 2 -> SpeakerRole.OTHER; else -> return null }
    if (b.get().toInt() != 0) return null
    val seq = b.int.toLong() and 0xffffffffL
    val start = b.long
    if (start < 0 || start > Long.MAX_VALUE - G2_SAMPLES) return null
    val direction = b.short.toInt().let { if (it == Short.MIN_VALUE.toInt()) null else it }
    if (direction != null && direction !in -90..90) return null
    if (b.short.toInt() != G2_SAMPLES) return null
    return G2Audio(seq, ExternalFrame(start, ShortArray(G2_SAMPLES) { b.short }, direction, role))
}

internal fun parseControl(text: String): G2Control? = parseMessage(text) as? G2Control

internal fun parseMessage(text: String): G2Message? {
    if (text.length > G2_MESSAGE_LIMIT) return null
    return try {
        val json = JSONObject(text)
        when (json.optString("type")) {
            "diag" -> {
                // getInt/getBoolean coerce strings and silently truncate overflowing numbers.
                fun counter(key: String) = (json.opt(key) as? Int)?.takeIf { it >= 0 }
                G2Ack(counter("ack")?.takeIf { it > 0 } ?: return null,
                    counter("frames") ?: return null, counter("retries") ?: return null,
                    counter("displayErrors") ?: return null, json.opt("visible") as? Boolean ?: return null)
            }
            "start" -> when (json.optString("mode")) {
                "dictation" -> G2Control.Start(G2Mode.DICTATION)
                "conversation" -> G2Control.Start(G2Mode.CONVERSATION)
                else -> null
            }
            "head" -> G2Control.Head(json.getLong("sample"), json.optString("motion"), json.getInt("roll"))
                .takeIf { it.sample >= 0 }
            "stop" -> G2Control.Stop
            "gap" -> G2Control.Gap
            else -> null
        }
    } catch (_: Exception) { null }
}

// Overlapping speech can put a final row after the current partial.
internal fun <T> List<T>.recentRows(isFinal: (T) -> Boolean): List<T> {
    if (size <= 20) return this
    val current = indexOfLast { !isFinal(it) }
    return if (current in 0 until size - 20) listOf(this[current]) + takeLast(19) else takeLast(20)
}

internal fun snapshotJson(snapshot: CaptionSnapshot, phoneBattery: Int? = null, sound: String? = null): String {
    val prefix = buildString {
        append("""{"version":1,""")
        if (phoneBattery != null && phoneBattery in 0..100) append("\"phoneBattery\":$phoneBattery,")
        if (sound != null) append("\"sound\":").append(JSONObject.quote(sound.take(32))).append(',')
        append("\"captions\":[")
    }
    val suffix = "]}"
    val captions = snapshot.captions.recentRows { it.isFinal }
    val current = captions.indexOfLast { !it.isFinal }
    val rows = captions.map { caption ->
        val speaker = JSONObject().put("id", caption.speaker.id).put("kind", caption.speaker.kind.name.lowercase())
        if (caption.speaker.kind == ExternalSpeakerKind.VOICE && caption.speaker.icon in 0..29) speaker.put("icon", caption.speaker.icon)
        val obj = JSONObject().put("turnId", caption.turnId)
            .put("speakerName", caption.speakerName.take(80)).put("speaker", speaker)
            .put("text", caption.text.take(512)).put("isFinal", caption.isFinal).put("overlap", caption.overlap)
            .put("uncertain", caption.uncertain).put("speakerChange", caption.speakerChange).put("muted", caption.muted)
        caption.direction?.takeIf { it in -90..90 }?.let { obj.put("direction", it) }
        obj.toString()
    }
    // Reserve the largest id; compare cached snapshots without the per-send field.
    var length = "\"diagId\":2147483647,".length + prefix.length + suffix.length + rows.sumOf { it.length + 1 } - 1
    return rows.filterIndexed { index, row ->
        if (length <= G2_MESSAGE_LIMIT || index == current) true else {
            length -= row.length + 1
            false
        }
    }.joinToString(",", prefix, suffix)
}
