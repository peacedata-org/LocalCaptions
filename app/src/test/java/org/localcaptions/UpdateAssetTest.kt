package org.localcaptions

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test

class UpdateAssetTest {
    @Test fun onlyExactPartialResponses() {
        val range = AssetRange(20, 39, 100)
        val header = "bytes 20-39/100"
        range.checkResponse(206, header, 20)
        range.checkResponse(206, header, -1)
        assertThrows(IllegalStateException::class.java) { range.checkResponse(200, header, 20) }
        assertThrows(IllegalStateException::class.java) { range.checkResponse(206, header, 19) }
        for (bad in listOf(null, "bytes 19-38/100", "bytes 20-39/*", "bytes 20-39/101")) {
            assertThrows(IllegalStateException::class.java) { range.checkResponse(206, bad, 20) }
        }
    }

    @Test fun onlyGithubAssetRedirects() {
        val host = "release-assets.githubusercontent.com"
        val signed = "https://$host/file?sig=abc%2Fdef"
        assertEquals(signed, releaseRedirect(signed).toString())
        for (bad in listOf("http://$host/file", "https://$host.invalid/", "https://$host@evil.invalid/",
            "https://user@$host/", "https://$host:8080/", "https://github.com/", "/file")) {
            assertThrows(IllegalArgumentException::class.java) { releaseRedirect(bad) }
        }
    }

    @Test fun invalidRequestsFailBeforeConnecting() {
        for (version in listOf("v1.2.3", "01.2.3", "1.2.3/../", "1.2.3?x", "1.2.3-beta")) {
            assertThrows(IllegalArgumentException::class.java) { fetchUpdateManifest(version) }
        }
        assertThrows(IllegalArgumentException::class.java) { fetchUpdateRange("1.2.3", 1, 2, 2) }
    }
}
