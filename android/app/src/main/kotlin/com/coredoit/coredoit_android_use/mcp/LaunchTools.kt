package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.engine.contract.Outcome
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.session.ActivityLog
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*

/** Separate surface: there is deliberately no ScreenPort, image or gesture capability. */
internal class LaunchSession(
    private val apps: Map<String, String>,
    private val valid: () -> Boolean,
    private val remaining: () -> Long,
    private val foreground: () -> String?,
    private val start: (String) -> Outcome,
    private val end: () -> Boolean,
) {
    init { require(apps.size in 1..4 && apps.keys.none(String::isBlank)) }

    private fun checkLive() {
        if (!valid() || remaining() <= 0) throw Refused("cancelled")
    }

    fun call(name: String, arg: String?): JsonObject {
        checkLive()
        if (name == "end_batch") {
            if (!end()) throw Refused("batch_not_current")
            return buildJsonObject { put("outcome", "batch_revoked") }
        }
        val data = buildJsonObject {
            when (name) {
                "status" -> {
                    put("launchProtocol", 1)
                    put("batchProtocol", 1)
                    put("launchOnly", true)
                    put("taskRemainingMs", remaining())
                    for (key in listOf("canControl", "canRequestActions", "canRequestImage", "canReadScreen",
                        "canSwitch", "canScroll")) put(key, false)
                }
                "list_apps", "find_app" -> {
                    val query = arg?.trim()
                    if (name == "find_app" && (query.isNullOrBlank() || query.length > 128))
                        throw Refused("invalid_arguments")
                    putJsonArray("apps") {
                        for ((pkg, label) in apps) {
                            if (query != null && !label.contains(query, true) && !pkg.contains(query, true)) continue
                            addJsonObject { put("package", pkg); put("label", label); put("launchOnly", true) }
                        }
                    }
                }
                "open_app" -> {
                    if (arg == null || arg !in apps) throw Refused("blocked_app")
                    val sent = start(arg)
                    put("outcome", sent.outcome)
                    sent.errorCode?.let { put("errorCode", it) }
                }
                "current_app" -> {
                    val pkg = foreground()?.takeIf { it in apps }
                    put("inScope", pkg != null)
                    if (pkg != null) put("package", pkg)
                }
                else -> throw Refused("not_available")
            }
        }
        // A launch that was sent stays sent, also when the session ends right after it.
        if ("outcome" !in data) checkLive()
        return data
    }
}

internal fun Server.registerLaunchTools(session: LaunchSession, log: ActivityLog) {
    fun tool(name: String, description: String, field: String? = null) {
        val properties = buildJsonObject {
            if (field != null) putJsonObject(field) { put("type", "string") }
        }
        addTool(name = "android_$name", description = description,
            inputSchema = ToolSchema(properties = properties, required = listOfNotNull(field)),
            toolAnnotations = if (name == "open_app" || name == "end_batch") null else ToolAnnotations(readOnlyHint = true)) { req ->
            runInterruptible(Dispatchers.IO) {
                val response = try {
                    val args = req.params.arguments ?: buildJsonObject {}
                    if (args.keys != properties.keys) throw Refused("invalid_arguments")
                    val value = field?.let {
                        (args[it] as? JsonPrimitive)?.takeIf { v -> v.isString }?.content
                            ?: throw Refused("invalid_arguments")
                    }
                    session.call(name, value)
                } catch (e: Exception) {
                    buildJsonObject {
                        if (name == "open_app" && e !is Refused) put("outcome", "unknown")
                        put("errorCode", (e as? Refused)?.code ?: "unconfirmed")
                    }
                }
                val failed = "errorCode" in response
                log.record(name, when {
                    failed -> ActivityLog.Result.DENIED
                    name == "open_app" -> ActivityLog.Result.SENT
                    else -> ActivityLog.Result.OK
                })
                CallToolResult(content = listOf(TextContent(response.toString())), isError = failed)
            }
        }
    }
    tool("status", "Check the private launch-only scope and remaining time.")
    tool("list_apps", "List only locally approved launch targets.")
    tool("find_app", "Search approved app labels and packages. Never guess among matches.", "query")
    tool("open_app", "Launch an approved package once. Verify with android_current_app. Never replay.", "package")
    tool("current_app", "Return the foreground package only if approved. Otherwise inScope=false.")
    tool("end_batch", "End the launch-only session and private standby.")
}
