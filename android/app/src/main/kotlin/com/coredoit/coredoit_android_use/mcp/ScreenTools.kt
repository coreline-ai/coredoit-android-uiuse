package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.session.ActivityLog
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.Command
import com.coredoit.coredoit_android_use.engine.contract.Outcome
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.engine.contract.Snapshot
import com.coredoit.coredoit_android_use.engine.contract.SWIPE_DIRECTIONS
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*

private fun invalid(): Nothing = throw Refused("invalid_arguments")

private fun JsonObject.string(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()

private fun JsonObject.timeout(): Long {
    if (!containsKey("timeoutMs")) return 3000L
    val value = get("timeoutMs") as? JsonPrimitive ?: invalid()
    if (value.isString) invalid()
    return value.longOrNull?.takeIf { it in 1L..10000L } ?: invalid()
}

private fun result(json: JsonObject, error: Boolean = false) =
    CallToolResult(content = listOf(TextContent(json.toString())), isError = error)

private fun Outcome.response() = result(buildJsonObject {
    put("outcome", outcome)
    errorCode?.let { put("errorCode", it) }
}, error = outcome !in setOf("sent", "pending_approval"))

private fun Snapshot.response() = result(buildJsonObject {
    put("snapshotId", snapshotId)
    put("package", screen.packageName)
    put("windowId", screen.windowId)
    put("revision", screen.revision)
    put("truncated", screen.truncated)
    putJsonArray("nodes") {
        for (node in screen.nodes) addJsonObject {
            put("id", node.id)
            put("text", node.text)
            put("description", node.description)
            put("actions", JsonArray(node.actions.map { JsonPrimitive(it) }))
            put("bounds", node.bounds)
            put("resource", node.resource)
        }
    }
})

fun Server.registerScreenTools(engine: ControlEngine, log: ActivityLog = ActivityLog(),
    inventory: () -> List<com.coredoit.coredoit_android_use.bridge.AppEntry> = { emptyList() }) {
    fun register(
        name: String,
        description: String,
        fields: List<String>,
        action: Boolean = false,
        invoke: (JsonObject) -> CallToolResult,
    ) {
        val requiredFields = fields - "timeoutMs"
        val properties = buildJsonObject {
            for (field in fields) putJsonObject(field) {
                when (field) {
                    "timeoutMs" -> {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", 10000)
                        put("default", 3000)
                    }
                    "direction" -> {
                        put("type", "string")
                        val directions = if (name == "swipe") SWIPE_DIRECTIONS else listOf("forward", "backward")
                        put("enum", JsonArray(directions.map { JsonPrimitive(it) }))
                    }
                    else -> put("type", "string")
                }
            }
        }
        addTool(
            name = "android_$name",
            description = description,
            inputSchema = ToolSchema(properties = properties, required = requiredFields),
        ) { request ->
            runInterruptible(Dispatchers.IO) {
                var outcome = ActivityLog.Result.FAILED
                try {
                    val args = request.params.arguments ?: buildJsonObject {}
                    if (!args.keys.containsAll(requiredFields) || !fields.containsAll(args.keys)) invalid()
                    invoke(args).also {
                        if (action && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("pending_approval") == true) outcome = ActivityLog.Result.PENDING
                        else if (it.isError != true) outcome = ActivityLog.Result.OK
                        else if (action && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("\"outcome\":\"not_sent\"") == true) outcome = ActivityLog.Result.DENIED
                    }
                } catch (e: Refused) {
                    outcome = ActivityLog.Result.DENIED
                    if (action) Outcome("not_sent", e.code).response()
                    else result(buildJsonObject { put("errorCode", e.code) }, error = true)
                } finally {
                    log.record(name, outcome)
                }
            }
        }
    }

    register("status", "Read permissions and lastAction. After pending_approval check this status, never resend the action.", emptyList()) {
        val status = engine.status()
        result(buildJsonObject {
            put("package", status.packageName)
            put("label", status.label)
            put("canControl", status.canControl)
            put("canRequestActions", engine.canRequestActions())
            engine.actionStatus()?.let { put("lastAction", it) }
        })
    }
    register("list_apps", "List the target app. After separate tablet approval, also list unprotected launcher apps once. Only the target is controllable.", emptyList()) {
        val status = engine.status()
        result(buildJsonObject {
            val extra = inventory()
            if (extra.isNotEmpty()) put("targetPackage", status.packageName)
            putJsonArray("apps") {
                for (app in extra) {
                    if (app.protectedApp || app.fixed || app.packageName == status.packageName) continue
                    addJsonObject {
                        put("package", app.packageName)
                        put("label", app.label)
                    }
                }
                addJsonObject {
                    put("package", status.packageName)
                    put("label", status.label)
                }
            }
        })
    }
    register("open_app", "Launch only the authorized package. pending_approval requires local confirmation.", listOf("package"), action = true) {
        engine.openApp(it.string("package")).response()
    }
    for (name in listOf("home", "back")) {
        register(name, "Navigate $name from the authorized screen.", listOf("snapshotId"), action = true) {
            val id = it.string("snapshotId")
            if (id.isBlank()) invalid()
            engine.navigate(id, home = name == "home").response()
        }
    }
    register("find", "Return all exact text or description matches. Do not guess among duplicates.", listOf("text")) {
        engine.find(it.string("text")).response()
    }
    register("screen", "Read a fresh snapshot of the authorized screen.", emptyList()) {
        engine.screen().response()
    }
    register("wait", "Wait for an exact text match.", listOf("text", "timeoutMs")) {
        engine.waitFor(it.string("text"), it.timeout()).response()
    }
    fun mutation(name: String, description: String, field: String? = null) {
        register(name, description, listOfNotNull("snapshotId", "nodeId", field), action = true) { args ->
            val snapshotId = args.string("snapshotId")
            val nodeId = args.string("nodeId")
            if (snapshotId.isBlank() || nodeId.isBlank()) invalid()
            val value = field?.let { args.string(it) }.orEmpty()
            if (name == "swipe" && value !in SWIPE_DIRECTIONS) invalid()
            if (name == "scroll" && value != "forward" && value != "backward") invalid()
            engine.execute(Command(name, snapshotId, nodeId, value)).response()
        }
    }
    mutation("click", "Click once using the latest snapshot. pending_approval requires local confirmation. Do not retry.")
    mutation("long_click", "Long press a node with long_click using the latest snapshot.")
    mutation("swipe", "Swipe once within a scrollable node, in the specified finger direction.", "direction")
    mutation("type", "Replace an input's contents without submitting. pending_approval requires local confirmation. Do not retry.", "text")
    mutation("scroll", "Scroll a list once. pending_approval requires local confirmation.", "direction")
}
