package org.localcaptions.core

fun automaticCheckDue(enabled: Boolean, idle: Boolean, last: Long?, now: Long) =
    enabled && idle && (last == null || now - last >= 86_400_000L)

private val stable = Regex("(0|[1-9][0-9]*)[.](0|[1-9][0-9]*)[.](0|[1-9][0-9]*)")

fun newerStableVersion(tag: String, installed: String): String? {
    val version = tag.removePrefix("v")
    if (tag == version || !stable.matches(version) || !stable.matches(installed)) return null
    val current = installed.split('.')
    version.split('.').forEachIndexed { index, part ->
        val other = current[index]
        if (part != other) return version.takeIf { part.length > other.length || part.length == other.length && part > other }
    }
    return null
}
