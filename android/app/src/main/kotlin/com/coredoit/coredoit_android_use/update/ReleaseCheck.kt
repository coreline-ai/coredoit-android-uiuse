package com.coredoit.coredoit_android_use.update

import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.serialization.json.*

/** Read only public metadata. Neither the release text nor an MCP argument supplies a URL. */
internal object ReleaseCheck {
    private const val REPO = "coreline-ai/coredoit-android-uiuse"
    private const val LIMIT = 262144
    private val tagPattern = Regex("""v([0-9]{1,6}[.][0-9]{1,6}[.][0-9]{1,6})-b([1-9][0-9]{0,9})""")
    data class Offer(val version: String, val code: Int, val url: String)

    fun parse(text: String, currentCode: Int, network: Boolean): Offer? {
        require(text.length <= LIMIT)
        val root = Json.parseToJsonElement(text).jsonObject
        require(root["draft"] == JsonPrimitive(false) && root["prerelease"] == JsonPrimitive(false))
        val tag = root.getValue("tag_name").jsonPrimitive.content
        val match = requireNotNull(tagPattern.matchEntire(tag))
        val code = match.groupValues[2].toInt()
        if (code <= currentCode) return null
        val edition = if (network) "network" else "usb"
        val name = "coredoit-android-use-$edition-arm64.apk"
        val url = "https://github.com/$REPO/releases/download/$tag/$name"
        val asset = root.getValue("assets").jsonArray.map { it.jsonObject }
            .single { it["name"] == JsonPrimitive(name) }
        require(asset["state"] == JsonPrimitive("uploaded") &&
            asset["browser_download_url"] == JsonPrimitive(url) &&
            asset.getValue("size").jsonPrimitive.long in 1L..268435456L)
        return Offer(match.groupValues[1], code, url)
    }

    fun latest(currentCode: Int, network: Boolean): Offer? {
        val connection = URL("https://api.github.com/repos/$REPO/releases/latest")
            .openConnection() as HttpsURLConnection
        try {
            connection.apply {
                connectTimeout = 5000
                readTimeout = 6000
                instanceFollowRedirects = false
                useCaches = false
                setRequestProperty("Accept", "application/vnd.github+json")
                setRequestProperty("User-Agent", "Coredoit-Android-Use")
            }
            check(connection.responseCode == 200 && connection.contentLengthLong <= LIMIT)
            val data = connection.inputStream.use { input ->
                val bytes = ByteArray(LIMIT + 1)
                var used = 0
                while (used <= LIMIT) {
                    val count = input.read(bytes, used, bytes.size - used)
                    if (count < 0) break
                    used += count
                }
                require(used <= LIMIT)
                String(bytes, 0, used, Charsets.UTF_8)
            }
            return parse(data, currentCode, network)
        } finally {
            connection.disconnect()
        }
    }
}
