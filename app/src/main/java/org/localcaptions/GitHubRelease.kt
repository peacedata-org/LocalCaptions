package org.localcaptions

import android.content.Intent
import android.net.Uri
import org.json.JSONObject
import org.localcaptions.core.newerStableVersion
import java.io.InputStream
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
