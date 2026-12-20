package com.coredoit.coredoit_android_use.update

import org.junit.Assert.*
import org.junit.Test

class ReleaseCheckTest {
    private val name = "coredoit-android-use-network-arm64.apk"
    private val url = "https://github.com/coreline-ai/coredoit-android-uiuse/releases/download/v0.3.0-b4/$name"
    private val asset = """{"name":"$name","state":"uploaded","browser_download_url":"$url","size":4321}"""
    private val metadata = """{"tag_name":"v0.3.0-b4","draft":false,"prerelease":false,"assets":[$asset]}"""

    @Test fun sameChannelAndHigherBuildOnly() {
        val next = checkNotNull(ReleaseCheck.parse(metadata, 3, true))
        assertEquals(url, next.url)
        assertEquals(4, next.code)
        assertNull(ReleaseCheck.parse(metadata, 4, true))
        assertNull(ReleaseCheck.parse(metadata, 5, true))
        assertThrows(Exception::class.java) { ReleaseCheck.parse(metadata, 3, false) }
        assertEquals(url.replace("network","usb"),
            ReleaseCheck.parse(metadata.replace("network","usb"), 3, false)?.url)
    }

    @Test fun rejectsAmbiguousOrUntrustedAssets() {
        for (bad in listOf(metadata.replace("github.com", "example.org"),
            metadata.replace("4321","0"), metadata.replace("false","true"),
            metadata.replace("uploaded","pending"), metadata.replace(asset,"$asset,$asset"),
            metadata.replace("v0.3.0-b4","v0.3.0-b4/other"), " ".repeat(262145))) {
            assertThrows(Exception::class.java) { ReleaseCheck.parse(bad, 3, true) }
        }
    }
}
