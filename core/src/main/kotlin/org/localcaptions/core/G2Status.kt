package org.localcaptions.core

enum class G2Status { OFF, MISSING, WAITING, AUDIO, SILENT }

fun g2Status(enabled: Boolean, found: Boolean?, frameAgeMs: Long?): G2Status = when {
    !enabled -> G2Status.OFF
    found == false -> G2Status.MISSING
    frameAgeMs == null -> G2Status.WAITING
    frameAgeMs <= 2_000 -> G2Status.AUDIO
    else -> G2Status.SILENT
}
