package org.localcaptions.core

enum class NpuStatus { UNSUPPORTED, NOT_READY, PREPARING, READY, ERROR }
data class NpuPreparation(val status: NpuStatus, val elapsedSeconds: Long = 0)

fun htpArchitecture(soc: String): Int? = when (soc.uppercase()) {
    "SM8550" -> 73
    "SM8650" -> 75
    "SM8750" -> 79
    "SM8850" -> 81
    else -> null
}
