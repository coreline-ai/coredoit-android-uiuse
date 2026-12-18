package com.coredoit.coredoit_android_use.oauth

import java.net.URL
import java.security.cert.Certificate
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

internal const val DOCUMENT = """{"client_id":"https://chatgpt.com/oauth/client.json","client_name":"ChatGPT","redirect_uris":["https://chatgpt.com/connector_platform_oauth_redirect"],"grant_types":["authorization_code"],"response_types":["code"],"token_endpoint_auth_method":"private_key_jwt","token_endpoint_auth_methods_supported":["none","private_key_jwt"]}"""

internal const val CLAUDE_DOCUMENT = """{"client_id":"https://claude.ai/oauth/mcp-oauth-client-metadata","client_name":"Claude","redirect_uris":["https://claude.ai/api/mcp/auth_callback"],"grant_types":["authorization_code","refresh_token"],"response_types":["code"],"token_endpoint_auth_method":"none"}"""

internal class FakeHttps(url: URL, val body: String, val status: Int = 200) : HttpsURLConnection(url) {
    var closed = false
    override fun connect() = Unit
    override fun disconnect() { closed = true }
    override fun usingProxy() = false
    override fun getCipherSuite() = "test"
    override fun getLocalCertificates(): Array<Certificate>? = null
    override fun getServerCertificates(): Array<Certificate> = emptyArray()
    override fun getResponseCode() = status
    override fun getContentType() = "application/json; charset=utf-8"
    override fun getContentLengthLong() = -1L
    override fun getInputStream() = body.byteInputStream()
}

class ChatGptMetadataTest {
    @Test fun onlyPinnedMetadataAndBoundedResponses() = runBlocking {
        var count = 0
        lateinit var connection: FakeHttps
        val metadata = ChatGptMetadata {
            assertEquals(CHATGPT_ID, it.toString())
            count++
            FakeHttps(it, DOCUMENT).also { c -> connection = c }
        }
        assertTrue(metadata.verify())
        assertTrue(connection.closed)
        assertFalse(connection.instanceFollowRedirects)
        assertTrue(metadata.verify())
        assertEquals(1, count)
        assertFalse(ChatGptMetadata { FakeHttps(it, DOCUMENT, 302) }.verify())
        for (invalid in listOf("{}", DOCUMENT + " ".repeat(16384),
            DOCUMENT.replace("none", "other"),
            DOCUMENT.replace(CHATGPT_ID, "https://example.invalid/client.json"),
            DOCUMENT.replace(CHATGPT_CALLBACK, "https://example.invalid/callback"))) {
            assertFalse(ChatGptMetadata { FakeHttps(it, invalid) }.verify())
        }
    }

    @Test fun claudeMetadataIsIndependentlyPinned() = runBlocking {
        val fetched = mutableListOf<String>()
        val metadata = ChatGptMetadata {
            fetched.add(it.toString())
            FakeHttps(it, if (it.toString() == CLAUDE_ID) CLAUDE_DOCUMENT else DOCUMENT)
        }
        assertFalse(metadata.verify("https://example.invalid/metadata"))
        assertTrue(metadata.verify(CHATGPT_ID))
        assertTrue(metadata.verify(CLAUDE_ID))
        assertTrue(metadata.verify(CLAUDE_ID))
        assertEquals(listOf(CHATGPT_ID, CLAUDE_ID), fetched)
        assertFalse(ChatGptMetadata { FakeHttps(it, DOCUMENT) }.verify(CLAUDE_ID))
        assertFalse(ChatGptMetadata { FakeHttps(it, CLAUDE_DOCUMENT.replace("none", "client_secret_post")) }
            .verify(CLAUDE_ID))
    }
}
