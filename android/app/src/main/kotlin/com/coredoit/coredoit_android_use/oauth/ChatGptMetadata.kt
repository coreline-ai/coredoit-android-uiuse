package com.coredoit.coredoit_android_use.oauth

import java.io.ByteArrayOutputStream
import java.net.URL
import javax.net.ssl.HttpsURLConnection
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.*

internal const val CHATGPT_ID = "https://chatgpt.com/oauth/client.json"
internal const val CHATGPT_CALLBACK = "https://chatgpt.com/connector_platform_oauth_redirect"
internal const val CLAUDE_ID = "https://claude.ai/oauth/mcp-oauth-client-metadata"
internal const val CLAUDE_CALLBACK = "https://claude.ai/api/mcp/auth_callback"
private const val LIMIT = 16 * 1024

/** Only pinned HTTPS documents are fetched. Never resolve a caller-supplied URL. */
internal class ChatGptMetadata(
    private val connect: (URL) -> HttpsURLConnection = { it.openConnection() as HttpsURLConnection },
) {
    private val documents = listOf(
        PinnedDocument(CHATGPT_ID, "ChatGPT", CHATGPT_CALLBACK, connect),
        PinnedDocument(CLAUDE_ID, "Claude", CLAUDE_CALLBACK, connect),
    ).associateBy { it.id }

    suspend fun verify(clientId: String = CHATGPT_ID): Boolean = documents[clientId]?.verify() == true
}

private class PinnedDocument(
    val id: String,
    val name: String,
    val callback: String,
    val connect: (URL) -> HttpsURLConnection,
) {
    private val lock = Mutex()
    private var until: Long? = null
    private var valid = false

    suspend fun verify(): Boolean = withTimeoutOrNull(6000L) {
        lock.withLock {
            if (until?.let { it > System.nanoTime() } == true) return@withLock valid
            valid = try {
                runInterruptible(Dispatchers.IO) { fetch() }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                false
            }
            until = System.nanoTime() + if (valid) 60_000_000_000L else 5_000_000_000L
            valid
        }
    } ?: false

    private fun fetch(): Boolean {
        val connection = connect(URL(id))
        try {
            connection.instanceFollowRedirects = false
            connection.useCaches = false
            connection.connectTimeout = 2000
            connection.readTimeout = 2000
            connection.setRequestProperty("Accept", "application/json")
            connection.setRequestProperty("Accept-Encoding", "identity")
            if (connection.responseCode != 200 || connection.url.toExternalForm() != id ||
                !connection.contentType?.substringBefore(';')?.trim().equals("application/json", true) ||
                connection.contentLengthLong > LIMIT) return false
            val data = ByteArrayOutputStream()
            connection.inputStream.use { input ->
                val buffer = ByteArray(2048)
                while (true) {
                    if (Thread.currentThread().isInterrupted) return false
                    val count = input.read(buffer)
                    if (count < 0) break
                    if (count == 0 || data.size() + count > LIMIT) return false
                    data.write(buffer, 0, count)
                }
            }
            val doc = Json.parseToJsonElement(data.toByteArray().decodeToString(throwOnInvalidSequence = true)).jsonObject
            fun supports(field: String, value: String): Boolean =
                (doc[field] as? JsonArray)?.contains(JsonPrimitive(value)) == true
            // The plural list takes precedence over a legacy singular preference.
            val publicClient = if ("token_endpoint_auth_methods_supported" in doc) {
                supports("token_endpoint_auth_methods_supported", "none")
            } else {
                doc["token_endpoint_auth_method"] == JsonPrimitive("none")
            }
            return doc["client_id"] == JsonPrimitive(id) &&
                doc["client_name"] == JsonPrimitive(name) &&
                supports("redirect_uris", callback) &&
                supports("response_types", "code") &&
                supports("grant_types", "authorization_code") && publicClient
        } finally {
            connection.disconnect()
        }
    }
}
