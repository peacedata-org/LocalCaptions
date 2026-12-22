package org.localcaptions

import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
@org.robolectric.annotation.Config(sdk = [34])
class GitHubReleaseTest {
    private val json = """{"tag_name":"v1.2.3","draft":false,"prerelease":false,"body":"Новости",
        "html_url":"ignored","assets":[{"name":"other","size":3},{"name":"paraslov-v1.2.3.apk","size":3000000000}]}"""

    @Test fun readsOnlyStableApkMetadata() {
        assertEquals(Release("1.2.3", "Новости", 3000000000L), parseRelease(json, "1.0.0"))
        assertNull(parseRelease(json.replaceFirst("false", "true"), "1.0.0"))
        assertNull(parseRelease(json.replace("prerelease\":false", "prerelease\":true"), "1.0.0"))
        assertNull(parseRelease(json, "1.2.3"))
        assertNull(parseRelease(json.replace(".apk", ".zip"), "1.0.0")!!.bytes)
        assertEquals("https://github.com/peacedata-org/paraslov/releases/tag/v1.2.3", releasePage("1.2.3").dataString)
    }

    @Test fun limitsResponse() {
        assertEquals(json, readRelease(json.byteInputStream()))
        assertThrows(IllegalStateException::class.java) { readRelease(ByteArray(262145).inputStream()) }
    }
}
