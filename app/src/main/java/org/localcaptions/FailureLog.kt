package org.localcaptions

@Volatile internal var failureReports: org.localcaptions.data.SupportReports? = null

internal fun logFailure(site: String, failure: Throwable) {
    android.util.Log.w(site, failure.javaClass.name)
    // Exception messages may contain names, paths or recognized speech. Never collect them.
    val frames = failure.stackTrace.take(8).joinToString(" ") { "${it.className}.${it.methodName}:${it.lineNumber}" }
    failureReports?.log("error $site ${failure.javaClass.name} $frames", force = true)
}
