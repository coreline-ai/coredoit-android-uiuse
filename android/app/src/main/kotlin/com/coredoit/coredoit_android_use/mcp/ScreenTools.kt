package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.integration.LocalFeatures
import com.coredoit.coredoit_android_use.BuildConfig
import com.coredoit.coredoit_android_use.advanced.Feature
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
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

internal fun imageResponse(id: String, bytes: ByteArray): CallToolResult {
    if (bytes.size !in 1..1048576) throw Refused("image_too_large")
    return CallToolResult(content = listOf(
        TextContent(buildJsonObject { put("frameId", id) }.toString()),
        ImageContent(data = java.util.Base64.getEncoder().encodeToString(bytes), mimeType = "image/jpeg")))
}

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
    inputMethod?.let { put("inputMethod", it) }
    display?.let {
        put("display", it)
        put("persistence", "unverified")
    }
}, error = outcome !in setOf("sent", "pending_approval"))

private fun Snapshot.response() = result(buildJsonObject {
    put("snapshotId", snapshotId)
    previousScreenId?.let { put("previousScreenId", it) }
    treeChanged?.let { put("treeChanged", it) }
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
    inventory: () -> List<com.coredoit.coredoit_android_use.bridge.AppEntry> = { emptyList() },
    local: LocalFeatures? = null, image: ((String) -> ByteArray?)? = null) {
    fun register(
        name: String,
        description: String,
        fields: List<String>,
        action: Boolean = false,
        invoke: ControlEngine.(JsonObject) -> CallToolResult,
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
                    val response = when {
                        local == null || name == "screenshot" -> engine.invoke(args)
                        // Status uses the granted engine only; polling must never lock out
                        // approval delivery or report permission loss while delivery runs.
                        name == "status" -> local.engine.invoke(args)
                        else -> local.serial { local.engine.invoke(args) }
                    }
                    response.also {
                        if ((action || name == "screenshot") && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("pending_approval") == true) outcome = ActivityLog.Result.PENDING
                        else if (it.isError != true) outcome =
                            if (name == "type") ActivityLog.Result.SENT else ActivityLog.Result.OK
                        else if (action && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("\"outcome\":\"not_sent\"") == true) outcome = ActivityLog.Result.DENIED
                    }
                } catch (e: Refused) {
                    outcome = ActivityLog.Result.DENIED
                    if (action) Outcome("not_sent", e.code).response()
                    else result(buildJsonObject { put("errorCode", e.code) }, error = true)
                } catch (_: Exception) {
                    result(buildJsonObject { put("errorCode", "request_failed") }, error = true)
                } finally {
                    log.record(name, outcome)
                    if (BuildConfig.DEBUG && com.coredoit.coredoit_android_use.Lab.restricted &&
                        local == null && name in setOf("status", "screen", "type", "click")) {
                        runCatching { android.util.Log.i("CoredoitRead", "${name}_${outcome.name}") }
                    }
                }
            }
        }
    }

    if (image != null)
        register("screenshot", "Request a JPEG for a fresh snapshotId. On pending_approval poll this tool with the same id after 2s. After delivery read a fresh screen before acting.", listOf("snapshotId")) {
            val id = it.string("snapshotId")
            if (id.isBlank() || id.length > 64) invalid()
            val bytes = image(id)
            if (bytes == null) result(buildJsonObject {
                put("outcome", "pending_approval")
                put("frameId", id)
                put("pollAfterMs", 2000)
            }) else try {
                imageResponse(id, bytes)
            } finally { bytes.fill(0) }
        }
    if (local?.has(Feature.OCR) == true)
        register("ocr", "Read approved Korean and English lines in window pixels.", listOf("snapshotId")) {
            val id = it.string("snapshotId")
            local.capture(id, Feature.OCR) { _, lines ->
                result(buildJsonObject {
                    put("frameId", id)
                    putJsonArray("lines") {
                        for (line in lines) addJsonObject {
                            put("text", line.text)
                            put("left", line.left); put("top", line.top)
                            put("right", line.right); put("bottom", line.bottom)
                        }
                    }
                })
            }
        }
    if (local?.has(Feature.SWITCH) == true)
        register("switch_app", "Switch to another device-approved package. Read a new snapshot.", listOf("package"), true) {
            if (actionStatus() in setOf("pending_approval", "approved")) throw Refused("busy")
            local.switchTo(it.string("package"))
            Outcome("sent").response()
        }
    register("status", "Read permissions and lastAction. After pending_approval check this status, never resend the action.", emptyList()) {
        val status = this.status()
        result(buildJsonObject {
            put("package", status.packageName)
            put("label", status.label)
            put("canControl", status.canControl)
            put("canScroll", status.canControl || this@register.canBrowse())
            put("canSwitch", local?.has(Feature.SWITCH) == true)
            put("canRequestImage", image != null)
            put("canRequestActions", this@register.canRequestActions())
            this@register.actionStatus()?.let { put("lastAction", it) }
            this@register.lastInput()?.let {
                put("display", it)
                put("persistence", "unverified")
            }
        })
    }
    register("list_apps", "List current app and local approved switch targets. Separate remote inventory approval does not grant control.", emptyList()) {
        val status = this.status()
        result(buildJsonObject {
            val extra = inventory()
            val alternatives = local?.alternatives().orEmpty()
            if (extra.isNotEmpty() || alternatives.isNotEmpty()) put("targetPackage", status.packageName)
            putJsonArray("apps") {
                for (app in alternatives) addJsonObject {
                    put("package", app.name)
                    put("label", app.label)
                    put("canSwitch", true)
                }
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
        this.openApp(it.string("package")).response()
    }
    for (name in listOf("home", "back")) {
        register(name, "Navigate $name from the authorized screen.", listOf("snapshotId"), action = true) {
            val id = it.string("snapshotId")
            if (id.isBlank()) invalid()
            this.navigate(id, home = name == "home").response()
        }
    }
    register("find", "Return all exact text or description matches. Do not guess among duplicates.", listOf("text")) {
        this.find(it.string("text")).response()
    }
    register("screen", "Read a fresh snapshot of the authorized screen.", emptyList()) {
        this.screen().response()
    }
    register("wait", "Wait for an exact text match.", listOf("text", "timeoutMs")) {
        this.waitFor(it.string("text"), it.timeout()).response()
    }
    fun mutation(name: String, description: String, field: String? = null) {
        register(name, description, listOfNotNull("snapshotId", "nodeId", field), action = true) { args ->
            val snapshotId = args.string("snapshotId")
            val nodeId = args.string("nodeId")
            if (snapshotId.isBlank() || nodeId.isBlank()) invalid()
            val value = field?.let { args.string(it) }.orEmpty()
            if (name == "swipe" && value !in SWIPE_DIRECTIONS) invalid()
            if (name == "scroll" && value != "forward" && value != "backward") invalid()
            this.execute(Command(name, snapshotId, nodeId, value)).response()
        }
    }
    mutation("click", "Click once using the latest snapshot. pending_approval requires local confirmation. Do not retry.")
    mutation("long_click", "Long press a node with long_click using the latest snapshot.")
    mutation("swipe", "Swipe once within a scrollable node, in the specified finger direction.", "direction")
    mutation("type", "Enter text without submitting. pending_approval means check android_status.lastAction, never resend; read a new screen after sent. sent and display are not persistence: close and reopen to verify saved edits. Do not retry.", "text")
    mutation("scroll", "Scroll a list once. pending_approval requires local confirmation.", "direction")
}
