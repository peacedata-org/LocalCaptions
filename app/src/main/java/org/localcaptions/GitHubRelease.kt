package org.localcaptions

import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import org.localcaptions.core.newerStableVersion
import java.io.FilterInputStream
import java.io.InputStream
import java.net.URI
import java.net.URL
import javax.net.ssl.HttpsURLConnection

internal data class Release(val version: String, val changes: String, val bytes: Long?)

internal fun releasePage(version: String) = Intent(Intent.ACTION_VIEW,
    Uri.parse("https://github.com/peacedata-org/paraslov/releases/tag/v$version"))

internal fun parseRelease(json: String, installed: String): Release? {
    val data = JSONObject(json)
    if (data.getBoolean("draft") || data.getBoolean("prerelease")) return null
    val tag = data.getString("tag_name")
    val version = newerStableVersion(tag, installed) ?: return null
    val assets = data.getJSONArray("assets")
    val apk = (0 until assets.length()).map { assets.getJSONObject(it) }
        .firstOrNull { it.getString("name") == "paraslov-$tag.apk" }
    val changes = if (data.isNull("body")) "" else data.getString("body").trim()
    return Release(version, changes.take(4000), apk?.getLong("size")?.takeIf { it > 0 })
}

internal fun readRelease(stream: InputStream): String {
    val limit = 256 * 1024
    val bytes = ByteArray(limit + 1)
    var count = 0
    while (count <= limit) {
        val n = stream.read(bytes, count, bytes.size - count)
        if (n < 0) return String(bytes, 0, count, Charsets.UTF_8)
        count += n
    }
    error("Release response too large")
}

internal fun fetchUpdateManifest(version: String): String =
    openAsset(version, null).use(::readRelease)

internal fun fetchUpdateRange(version: String, start: Long, endInclusive: Long, total: Long): InputStream {
    require(start >= 0 && start <= endInclusive && endInclusive < total)
    return openAsset(version, AssetRange(start, endInclusive, total))
}

internal data class AssetRange(val start: Long, val end: Long, val total: Long) {
    fun checkResponse(status: Int, contentRange: String?, length: Long) {
        check(status == 206 && contentRange == "bytes $start-$end/$total")
        check(length == -1L || length == end - start + 1)
    }
}

internal fun releaseRedirect(location: String): URL {
    val uri = URI(location)
    require(uri.scheme == "https" && uri.rawAuthority == "release-assets.githubusercontent.com" && uri.fragment == null)
    return uri.toURL()
}

private fun openAsset(version: String, range: AssetRange?): InputStream {
    require(version.length <= 32 && newerStableVersion("v$version", "0.0.0") == version)
    val suffix = if (range == null) "manifest.json" else "apk"
    var url = URL("https://github.com/peacedata-org/paraslov/releases/download/v$version/paraslov-v$version.$suffix")
    repeat(2) { hop ->
        val connection = url.openConnection() as HttpsURLConnection
        var handedOff = false
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 10000
            connection.readTimeout = 30000
            connection.setRequestProperty("User-Agent", "Paraslov")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (range != null) connection.setRequestProperty("Range", "bytes=${range.start}-${range.end}")
            val status = connection.responseCode
            if (hop == 0 && status in listOf(301, 302, 303, 307, 308)) {
                url = releaseRedirect(checkNotNull(connection.getHeaderField("Location")))
                return@repeat
            }
            check(connection.contentEncoding?.equals("identity", ignoreCase = true) != false)
            if (range == null) check(status == 200)
            else range.checkResponse(status, connection.getHeaderField("Content-Range"), connection.contentLengthLong)
            val stream = object : FilterInputStream(connection.inputStream) {
                override fun close() {
                    try { super.close() } finally { connection.disconnect() }
                }
            }
            handedOff = true
            return stream
        } finally {
            if (!handedOff) connection.disconnect()
        }
    }
    error("Unexpected redirect")
}

internal fun latestRelease(): Release? {
    val connection = URL("https://api.github.com/repos/peacedata-org/paraslov/releases/latest")
        .openConnection() as HttpsURLConnection
    try {
        connection.instanceFollowRedirects = false
        connection.useCaches = false
        connection.connectTimeout = 5000
        connection.readTimeout = 5000
        connection.setRequestProperty("User-Agent", "Paraslov")
        check(connection.responseCode == 200)
        return parseRelease(connection.inputStream.use(::readRelease), BuildConfig.VERSION_NAME)
    } finally {
        connection.disconnect()
    }
}
