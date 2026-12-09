package org.localcaptions

internal fun logFailure(site: String, failure: Throwable) {
    android.util.Log.w(site, failure.javaClass.name)
}
