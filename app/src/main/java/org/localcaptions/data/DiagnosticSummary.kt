package org.localcaptions.data

import java.time.Instant

/** Chronological LOG fragments only. Never copy free-form log fields into report.txt. */
internal class DiagnosticSummary {
    private class Drops {
        var previous: Int? = null
        private var total = 0L
        private var compared = false

        fun observe(value: Int?): Boolean {
            if (value == null || value < 0) return false
            val before = previous
            previous = value
            if (before == null) return false
            // A smaller counter restarted during the observed interval.
            val delta = if (value < before) value else value - before
            compared = true
            total += delta
            return delta > 0
        }

        override fun toString() = if (compared) total.toString() else "нет данных"
    }

    private val asr = Drops()
    private val speaker = Drops()
    private var first: Long? = null
    private var last = 0L
    private var lastClose: String? = null
    private var losses = 0
    private var returns = 0
    private var pendingLoss: Long? = null
    private var lastReturn: Long? = null
    private var lastFrame: Long? = null
    private var backup = false
    private var starts = 0
    private var errors = 0
    private var problem = "не отмечена"
    private var state = "нет данных"
    private var client = "нет данных (это не означает отказ)"

    fun accept(line: String) {
        if (line.length > 2070) return
        val at = line.substringBefore(' ').toLongOrNull()?.takeIf { it >= 0 } ?: return
        val event = line.substringAfter(' ', "")
        if (event.isEmpty()) return
        first = first ?: at
        last = at
        fun issue(label: String) { problem = "${Instant.ofEpochMilli(at)} — $label" }
        fun audio(age: Long?) {
            if (age == null || age !in 0L..at) return
            val frame = at - age
            lastFrame = maxOf(lastFrame ?: frame, frame)
            val lost = pendingLoss ?: return
            // The last frame must postdate the loss. An open socket or Start is not audio.
            if (frame > lost) {
                returns++
                lastReturn = frame
                pendingLoss = null
            }
        }
        when {
            event.startsWith("G2 close conn=") -> {
                val fields = fields(event)
                val code = fields["code"]?.toIntOrNull() ?: return
                val cause = when (fields["cause"]) {
                    "replaced" -> "замена соединения"
                    "shutdown" -> "остановка службы"
                    "socket" -> if (code == 1006) "обрыв без штатного закрытия"
                        else when (fields["remote"]) {
                            "true" -> "закрытие со стороны клиента"
                            "false" -> "локальное закрытие"
                            else -> "источник неизвестен"
                        }
                    else -> return
                }
                lastClose = "${Instant.ofEpochMilli(at)} — $cause, код $code"
            }
            event == "G2 transport lost" -> {
                losses++
                pendingLoss = at
                issue("разрыв G2")
            }
            event.startsWith("G2 error conn=") -> issue("ошибка связи G2")
            event.startsWith("pipeline error:") -> {
                errors++
                issue("ошибка обработки звука")
            }
            event == "audio capture error" -> issue("ошибка захвата звука")
            event.startsWith("error ") -> issue("ошибка приложения")
            event.startsWith("fallback phone requested") -> issue("запрошен резервный микрофон")
            event == "fallback phone stopped" -> backup = false
            event.startsWith("listening=") -> {
                val fields = fields(event)
                val listening = fields["listening"]?.toBooleanStrictOrNull() ?: return
                val paused = fields["paused"] == "true"
                val active = listening && !paused && fields["backup"] == "true"
                if (active && !backup) starts++
                backup = active
                state = when {
                    paused -> "пауза"
                    !listening -> "прослушивание выключено"
                    active -> "звук с микрофона телефона"
                    fields["g2"] == "true" -> "режим G2 включён"
                    else -> "прослушивание включено"
                }
                if (!listening) {
                    asr.previous = null
                    speaker.previous = null
                }
            }
            event.startsWith("RTF ") -> {
                val fields = fields(event)
                audio(fields["g2AgeMs"]?.toLongOrNull())
                val a = asr.observe(fields["asrDrops"]?.toIntOrNull())
                val s = speaker.observe(fields["speakerDrops"]?.toIntOrNull())
                if (a || s) issue("пропуски при обработке звука")
            }
            event.startsWith("G2 stats conn=") -> {
                val fields = fields(event)
                if ((fields["rx"]?.toLongOrNull() ?: 0) > 0) audio(fields["lastRxMs"]?.toLongOrNull())
                val ack = fields["ack"]?.toIntOrNull()?.takeIf { it > 0 } ?: return
                fun count(key: String) = fields[key]?.toIntOrNull()?.takeIf { it >= 0 }
                val visible = fields["visible"]?.toBooleanStrictOrNull() ?: return
                val age = fields["ackAgeMs"]?.toLongOrNull()?.takeIf { it >= 0 } ?: return
                client = "${Instant.ofEpochMilli(at)}: ack=$ack (получение, не показ), возраст $age мс, " +
                    "кадров=${count("frames") ?: return}, переподключений=${count("retries") ?: return}, " +
                    "ошибок дисплея=${count("displayErrors") ?: return}, видимость=${if (visible) "да" else "нет"}"
            }
        }
    }

    private fun fields(event: String) = event.split(' ').filter { '=' in it }
        .associate { it.substringBefore('=') to it.substringAfter('=') }

    fun render(): String {
        val start = first ?: return ""
        return buildString {
            appendLine("\nСводка по выбранным записям LOG (UTC)")
            appendLine("От ${Instant.ofEpochMilli(start)} до ${Instant.ofEpochMilli(last)}. За пределами записей состояние неизвестно.")
            appendLine("Разрывы G2: $losses. Подтверждённые возвраты звука: $returns.")
            lastClose?.let { appendLine("Последнее закрытие соединения: $it.") }
            lastReturn?.let { appendLine("Последний подтверждённый возврат: ${Instant.ofEpochMilli(it)}.") }
            appendLine("Включения резервного микрофона: $starts. Ошибки обработки: $errors.")
            appendLine("Прирост счётчиков между замерами: asrDrops=$asr, speakerDrops=$speaker.")
            appendLine("Последняя проблема: $problem.")
            appendLine("В конце по журналу: $state; резервный микрофон: ${if (backup) "включён" else "включение не отмечено"}.")
            lastFrame?.let { appendLine("Последний отмеченный кадр звука G2: ${Instant.ofEpochMilli(it)}.") }
            pendingLoss?.let { appendLine("После разрыва в ${Instant.ofEpochMilli(it)} возврат звука не подтверждён.") }
            appendLine("Последняя телеметрия клиента G2: $client.")
        }
    }
}
