package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.integration.LocalFeatures
import com.coredoit.coredoit_android_use.integration.review
import com.coredoit.coredoit_android_use.gesture.integer
import com.coredoit.coredoit_android_use.text.Box
import com.coredoit.coredoit_android_use.text.selectedText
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

private fun Outcome.response(settled: ControlEngine.Settled? = null) = result(buildJsonObject {
    put("outcome", outcome)
    errorCode?.let { put("errorCode", it) }
    inputMethod?.let { put("inputMethod", it) }
    display?.let {
        put("display", it)
        put("persistence", "unverified")
    }
    // Observation after a sent action, so the next step needs no extra screen read.
    if (settled != null) {
        put("snapshotId", settled.snapshot.snapshotId)
        put("treeChanged", settled.treeChanged)
        if (settled.windowChanged) put("windowChanged", true)
        putJsonArray("changedText") { settled.changedText.forEach { add(it) } }
        put("moreChanges", settled.moreChanges)
        put("completion", "unverified")
    }
}, error = outcome !in setOf("sent", "pending_approval"))

/**
 * The same screen in fewer characters: empty and default fields are left out, layout-only nodes
 * (no text, description or action) are skipped, and the target package prefix is dropped from
 * resource ids. Node ids and the snapshotId stay valid for actions.
 */
private fun Snapshot.compactResponse() = result(buildJsonObject {
    put("snapshotId", snapshotId)
    previousScreenId?.let { put("previousScreenId", it) }
    treeChanged?.let { put("treeChanged", it) }
    put("package", screen.packageName)
    put("windowId", screen.windowId)
    put("truncated", screen.truncated)
    val prefix = screen.packageName + ":id/"
    putJsonArray("nodes") {
        for (node in screen.nodes) {
            if (node.text.isEmpty() && node.description.isEmpty() && node.actions.isEmpty()) continue
            addJsonObject {
                put("id", node.id)
                if (node.text.isNotEmpty()) put("text", node.text)
                if (node.description.isNotEmpty() && node.description != node.text) put("description", node.description)
                if (node.actions.isNotEmpty()) put("actions", JsonArray(node.actions.map { JsonPrimitive(it) }))
                put("bounds", node.bounds)
                if (node.resource.isNotEmpty()) put("resource", node.resource.removePrefix(prefix))
            }
        }
    }
})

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

internal fun Server.registerScreenTools(engine: ControlEngine, log: ActivityLog = ActivityLog(),
    inventory: () -> List<com.coredoit.coredoit_android_use.bridge.AppEntry> = { emptyList() },
    local: LocalFeatures? = null, image: ((String) -> ByteArray?)? = null,
    textOwner: (() -> Any?)? = null,
    visual: com.coredoit.coredoit_android_use.integration.VisualPort? = null,
    endBatch: (() -> Boolean)? = null) {
    fun register(
        name: String,
        description: String,
        fields: List<String>,
        action: Boolean = false,
        optional: List<String> = emptyList(),
        invoke: ControlEngine.(JsonObject) -> CallToolResult,
    ) {
        val requiredFields = fields - "timeoutMs" - optional
        val properties = buildJsonObject {
            for (field in fields) putJsonObject(field) {
                when (field) {
                    // Declared limits match the checks, so a client can stay inside them.
                    "maxScrolls" -> { put("type", "integer"); put("minimum", 1); put("maximum", 10) }
                    "maxCharacters", "limit" -> { put("type", "integer"); put("minimum", 1); put("maximum", 12000) }
                    "count" -> { put("type", "integer"); put("minimum", 1); put("maximum", 2) }
                    "distance", "x", "y", "endX", "endY", "start", "end" -> put("type", "integer")
                    "timeoutMs" -> if (name == "collect_text") {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", 20000)
                    } else if (name != "wait") put("type", "integer") else {
                        put("type", "integer")
                        put("minimum", 1)
                        put("maximum", 10000)
                        put("default", 3000)
                    }
                    "direction" -> if (name == "collect_text") put("type", "string") else {
                        put("type", "string")
                        val directions = if (name in setOf("swipe","scroll_at")) SWIPE_DIRECTIONS else listOf("forward", "backward")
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
                        local == null || name == "screenshot" || name == "end_batch" -> engine.invoke(args)
                        // Status uses the granted engine only; polling must never lock out
                        // approval delivery or report permission loss while delivery runs.
                        name == "status" || name == "collect_stop" -> local.engine.invoke(args)
                        else -> local.serial { local.engine.invoke(args) }
                    }
                    response.also {
                        if ((action || name == "screenshot") && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("pending_approval") == true) outcome = ActivityLog.Result.PENDING
                        else if (it.isError != true) outcome =
                            if (name in setOf("type","tap","drag","long_press","swipe_at","scroll_at","text_select","text_copy")) ActivityLog.Result.SENT else ActivityLog.Result.OK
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

    if (endBatch != null) {
        register("end_batch", "Finish the entire private batch, not a single test. Revoke the device grant, standby and any projection.",
            emptyList()) {
            if (!endBatch()) throw Refused("batch_not_current")
            result(buildJsonObject { put("outcome","batch_revoked") })
        }
    }
    val actionOwner = local?.actionOwner()
    if (local != null && actionOwner != null) {
        register("launcher","List only approved, verified launch targets. No home screen access or icon taps. Use package with open_app or switch_app.",
            emptyList()) {
            if (local.actionOwner() != actionOwner) throw Refused("cancelled")
            val apps = local.launchable()
            if (local.actionOwner() != actionOwner) throw Refused("cancelled")
            result(buildJsonObject {
                put("source","approved_packages")
                putJsonArray("apps") {
                    for (app in apps) addJsonObject {
                        put("package",app.name); put("label",app.label)
                        put("tool", if (app.name == local.active) "android_open_app" else "android_switch_app")
                    }
                }
            })
        }
    }
    if (visual != null) {
        register("frame","Request one approved JPEG and geometry. Optional region: left top right bottom in screen pixels. Use frameId once within 60s.",
            listOf("snapshotId","region"),optional=listOf("region")) { args ->
            val (meta,bytes) = visual.capture(this,args.string("snapshotId"),
                args["region"]?.let { Box.parse(args.string("region")) })
            try {
                val encoded = java.util.Base64.getEncoder().encodeToString(bytes)
                if (local != null && (actionOwner == null || actionOwner != local.actionOwner() || this !== local.engine))
                    throw Refused("cancelled")
                CallToolResult(content=listOf(TextContent(meta.toString()),
                    ImageContent(data=encoded,mimeType="image/jpeg")))
            } finally { bytes.fill(0) }
        }
        for (name in listOf("tap","long_press","drag","swipe_at","scroll_at")) {
            val optional = if (name == "tap") listOf("count") else emptyList()
            val fields = listOf("frameId","x","y") + when (name) {
                "drag","swipe_at" -> listOf("endX","endY")
                "scroll_at" -> listOf("direction","distance")
                else -> optional
            }
            register(name,"Gesture in android_frame JPEG pixels. Tap count 1 or 2. Direction is finger motion. Never retry. Autonomous: reuse frameId while frameUsesLeft>0; new frame after a refusal.",
                fields,action=true,optional=optional) { args ->
                try {
                    result(visual.act(this,args.string("frameId"),name,args))
                } catch (e: Refused) {
                    if (e.code !in setOf("frame_tree_changed","frame_target_changed","frame_context_changed",
                            "frame_expired","frame_geometry_changed","frame_rotated","frame_window_changed",
                            "stale_snapshot","stale_frame")) throw e
                    // Only observation is safe to retry; never apply old coordinates to new pixels.
                    val fresh = if (local != null && actionOwner != null && actionOwner == local.actionOwner()
                        && local.engine === this) runCatching { screen() }.getOrNull() else null
                    result(buildJsonObject {
                        put("outcome","not_sent")
                        put("errorCode",e.code)
                        // Nothing was sent: observe again, then decide (a new gesture from new pixels is fine).
                        put("next","observe_again_then_decide")
                        if (fresh != null && actionOwner == local?.actionOwner()) put("snapshotId",fresh.snapshotId)
                    },error=true)
                }
            }
        }
    }
    val expanded = textOwner != null
    if (textOwner != null) {
        var prior: ControlEngine? = null
        var reader = com.coredoit.coredoit_android_use.text.TextReader()
        val owner = textOwner()
        fun ensure(engine: ControlEngine) {
            if (owner == null || owner != textOwner() || local != null && local.engine !== engine) throw Refused("cancelled")
            if (prior !== engine) {
                prior = engine
                reader = com.coredoit.coredoit_android_use.text.TextReader()
            }
        }
        for (name in listOf("text_select","text_copy")) {
            val copying = name == "text_copy"
            val optional = if (copying) listOf("destination") else emptyList()
            register(name,"UTF-16 [start,end). Copy defaults to MCP text only. Explicit destination clipboard or native selection requires device approval.",
                listOf("snapshotId","nodeId","start","end")+optional,action=true,optional=optional) { args ->
                ensure(this)
                val id = args.string("snapshotId")
                val node = args.string("nodeId")
                val start = args.integer("start")
                val end = args.integer("end")
                val frame = verify(id,node)
                val raw = original(id,node)
                val part = selectedText(raw,start,end)
                val dest = if ("destination" in args) args.string("destination") else "mcp"
                if (dest !in listOf("mcp","clipboard")) invalid()
                if (copying && dest == "mcp") {
                    ensure(this)
                    result(buildJsonObject { put("text",part); put("clipboardChanged",false) })
                } else {
                    if (local == null || actionOwner == null) throw Refused("read_only")
                    val lease = actionLease()
                    val valid = { lease() && local.actionOwner() == actionOwner && local.engine === this }
                    if (!valid() || part.length > 300 || part.any { it.category == CharCategory.FORMAT || it.isISOControl() && it != '\n' })
                        throw Refused("unsafe_preview")
                    // Autonomous mode selects inside the chosen app without a prompt, like a tap.
                    // Overwriting the shared clipboard reaches other apps and still asks.
                    if (copying || !local.autonomous()) {
                        review(if (copying) "클립보드 덮어쓰기" else "텍스트 선택",
                            frame.packageName+" · "+start+"–"+end+"\n「"+part+"」",null,valid)
                        Thread.sleep(250)
                    }
                    select(frame,node,raw,start,end,copying,valid)
                    ensure(this)
                    result(buildJsonObject { put("selection","verified"); put("copy",if (copying) "sent_unverified" else "not_requested") })
                }
            }
        }
        val collector = com.coredoit.coredoit_android_use.collection.ScrollCollector()
        val limits = listOf("region","maxScrolls","maxCharacters","timeoutMs","stopText")
        register("collect_text", "Start with visible text under one scroll node. direction forward/backward. Returns a cursor; collect_next scrolls 1..10 times per call. No automatic retries.",
            listOf("snapshotId","nodeId","direction") + limits, optional = limits) {
            ensure(this)
            result(collector.start(this, it)).also { ensure(this) }
        }
        register("collect_next", "Use the latest cursor once. Prepend backward batches. Check gaps; never replay a failed scroll. After uncertain_overlap or context_changed, observe and collect again from there.",
            listOf("collectionId","cursor")) { args ->
            ensure(this)
            result(collector.next(this, args) { owner == textOwner() && (local == null || local.engine === this) })
                .also { ensure(this) }
        }
        register("collect_stop", "Cancel this collection without scrolling.", listOf("collectionId")) {
            if (owner == null || owner != textOwner()) throw Refused("cancelled")
            result(collector.stop(this, it))
        }
        val options = listOf("mode","format","region","since","limit")
        register("observe", "Read visible text. mode text/ui/delta/region. format plain/compact/structured. since=previous snapshotId for delta. region: left top right bottom.", options, optional = options) {
            ensure(this)
            result(reader.observe(this, it)).also { ensure(this) }
        }
        register("text_read", "Read one long node by latest snapshotId and nodeId; pass returned cursor for more.",
            listOf("snapshotId","nodeId","cursor","limit"), optional = listOf("cursor","limit")) {
            ensure(this)
            result(reader.read(this, it)).also { ensure(this) }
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
        register("switch_app", "Switch to another device-approved package. Read a new snapshot. already_active: bring the current target back with android_open_app.", listOf("package"), true) {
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
            this@register.taskRemaining?.let { put("taskRemainingMs", it()) }
            this@register.approvalRemaining()?.let { put("approvalRemainingMs", it) }
            put("canScroll", status.canControl || this@register.canBrowse())
            put("canSwitch", local?.has(Feature.SWITCH) == true)
            put("canRequestImage", image != null)
            if (local?.autonomous() == true) put("autonomous", true)
            this@register.standbyRemaining?.let { put("standbyRemainingMs",it()) }
            if (this@register.repeatRead()) put("repeatRead",true)
            if (endBatch != null) put("batchProtocol",1)
            if (expanded) put("textProtocol", 1)
            if (visual != null) { put("visualProtocol",1); put("canRequestRegionBurst",true) }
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
        register(name, "Navigate $name from the authorized screen. Full control only; browse mode returns read_only.", listOf("snapshotId"), action = true) {
            val id = it.string("snapshotId")
            if (id.isBlank()) invalid()
            this.navigate(id, home = name == "home").response()
        }
    }
    register("find", "Return all exact text or description matches. Do not guess among duplicates.", listOf("text")) {
        this.find(it.string("text")).response()
    }
    register("screen", "Read a fresh snapshot of the authorized screen. format=compact (recommended) leaves out empty fields, layout-only nodes and the package prefix of resource ids; ids stay valid.",
        listOf("format"), optional = listOf("format")) {
        val format = if ("format" in it) it.string("format") else "full"
        if (format != "full" && format != "compact") invalid()
        val snapshot = this.screen()
        if (format == "compact") snapshot.compactResponse() else snapshot.response()
    }
    register("wait", "Wait until a node's exact text or description appears.", listOf("text", "timeoutMs")) {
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
            var before: com.coredoit.coredoit_android_use.engine.contract.Screen? = null
            val outcome = this.executeWhile(Command(name, snapshotId, nodeId, value), { true }) { before = it }
            val settled = if (outcome.outcome == "sent") before?.let { observeAfter(it) } else null
            outcome.response(settled)
        }
    }
    mutation("click", "Click once using the latest snapshot. pending_approval requires local confirmation. Do not retry. sent returns snapshotId+changedText.")
    mutation("long_click", "Long press a node with long_click using the latest snapshot. Full control only; browse mode returns read_only. sent returns snapshotId+changedText.")
    mutation("swipe", "Swipe once within a scrollable node, in the specified finger direction. Full control only; browse mode returns read_only. sent returns snapshotId+changedText.", "direction")
    mutation("type", "Enter text without submitting. pending_approval means check android_status.lastAction, never resend; read a new screen after sent. sent and display are not persistence: close and reopen to verify saved edits. Do not retry. sent returns snapshotId+changedText.", "text")
    mutation("scroll", "Scroll a list once. pending_approval requires local confirmation. sent returns snapshotId+changedText.", "direction")
}
