package com.coredoit.coredoit_android_use.mcp

import com.coredoit.coredoit_android_use.integration.LocalFeatures
import com.coredoit.coredoit_android_use.integration.review
import com.coredoit.coredoit_android_use.gesture.integer
import com.coredoit.coredoit_android_use.text.Box
import com.coredoit.coredoit_android_use.text.putChanges
import com.coredoit.coredoit_android_use.text.putKeyboard
import com.coredoit.coredoit_android_use.text.selectedText
import com.coredoit.coredoit_android_use.BuildConfig
import com.coredoit.coredoit_android_use.advanced.Feature
import io.modelcontextprotocol.kotlin.sdk.types.ImageContent
import com.coredoit.coredoit_android_use.session.ActivityLog
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.SEQUENCE_MAX
import com.coredoit.coredoit_android_use.engine.contract.Command
import com.coredoit.coredoit_android_use.engine.contract.Node
import com.coredoit.coredoit_android_use.engine.contract.Outcome
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.engine.contract.Screen
import com.coredoit.coredoit_android_use.engine.contract.Snapshot
import com.coredoit.coredoit_android_use.engine.contract.SWIPE_DIRECTIONS
import io.modelcontextprotocol.kotlin.sdk.server.Server
import io.modelcontextprotocol.kotlin.sdk.types.CallToolResult
import io.modelcontextprotocol.kotlin.sdk.types.TextContent
import io.modelcontextprotocol.kotlin.sdk.types.ToolAnnotations
import io.modelcontextprotocol.kotlin.sdk.types.ToolSchema
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.runInterruptible
import kotlinx.serialization.json.*

internal fun imageResponse(id: String, bytes: ByteArray): CallToolResult {
    if (bytes.size !in 1..1048576) throw Refused("image_too_large")
    return CallToolResult(content = listOf(
        TextContent(buildJsonObject { put("frameId", id) }.toString()),
        ImageContent(data = java.util.Base64.getEncoder().encodeToString(bytes), mimeType = "image/jpeg")))
}

private fun Outcome.current() = also { if (outcome == "not_sent" && errorCode == STALE) throw Refused(STALE) }

private fun invalid(): Nothing = throw Refused("invalid_arguments")

private fun JsonObject.string(key: String): String =
    (get(key) as? JsonPrimitive)?.takeIf { it.isString }?.content ?: invalid()

private fun JsonObject.timeout(): Long {
    if (!containsKey("timeoutMs")) return 3000L
    val value = get("timeoutMs") as? JsonPrimitive ?: invalid()
    if (value.isString) invalid()
    return value.longOrNull?.takeIf { it in 1L..10000L } ?: invalid()
}

private fun result(json: JsonObject, error: Boolean = false, lines: String? = null) =
    CallToolResult(content = listOfNotNull(TextContent(json.toString()), lines?.let { TextContent(it) }), isError = error)

/** How this MCP session last asked to see a screen. Screens that come along with another answer follow it. */
private enum class Form { FULL, COMPACT, LINES }
/** A larger screen does not come along: the caller may not need it, and can still read it. */
private const val ALONG_CHARS = 6000

/**
 * The screen an action led to, for an answer that would otherwise send the caller straight to android_screen:
 * the app or page in front is another one, or it has controls the caller does not know by their ids.
 */
private class Along(private val screen: Screen, private val form: Form) {
    val lines = if (form == Form.LINES) screen.lines().takeIf { it.length <= ALONG_CHARS } else null
    private val nodes = if (form == Form.LINES) null else screen.compactNodes().takeIf { it.toString().length <= ALONG_CHARS }
    val present get() = lines != null || nodes != null
    fun put(json: JsonObjectBuilder) {
        nodes?.let { json.put("nodes", it) }
        if (present && screen.truncated) json.put("truncated", true)
    }
}
private fun ControlEngine.Settled.along(form: Form) =
    if (windowChanged || nodeIdsMoved || newControls) Along(snapshot.screen, form).takeIf { it.present } else null

private fun JsonObjectBuilder.putSettled(settled: ControlEngine.Settled, along: Along?) {
    put("snapshotId", settled.snapshot.snapshotId)
    put("treeChanged", settled.treeChanged)
    if (settled.windowChanged) put("windowChanged", true)
    if (settled.nodeIdsMoved) put("nodeIdsMoved", true)
    // With the whole screen at hand, the words would only be said twice.
    if (along == null) putChanges(settled.changedText, settled.changedState, settled.moreChanges)
    putKeyboard(settled.snapshot.screen)
    along?.put(this)
}

private const val STALE = "stale_snapshot"

/**
 * Refused because the screen is no longer the one the request named; nothing was sent. The answer already
 * holds the screen as it is now and what changed, so the AI can decide again without reading first.
 */
private fun ControlEngine.staleResponse(args: JsonObject, action: Boolean, form: Form): CallToolResult {
    fun text(key: String) = (args[key] as? JsonPrimitive)?.takeIf { it.isString }?.content
    val node = text("nodeId") ?: ((args["nodeIds"] as? JsonArray)?.firstOrNull() as? JsonPrimitive)?.contentOrNull
    val seen = text("snapshotId")?.let { observeRefused(it, node) }
    val along = if (action) seen?.settled?.along(form) else null
    return result(buildJsonObject {
        if (action) put("outcome", "not_sent")
        put("errorCode", STALE)
        if (seen != null) {
            seen.node?.let { put("node", it) }
            putSettled(seen.settled, along)
        }
    }, error = true, lines = along?.lines)
}

/**
 * Clients may send tools marked read-only side by side, but one engine reads at a time: a read waits its
 * turn. A busy refusal means nothing was run. An action never waits here, so none is ever queued.
 */
private fun <T> inTurn(block: () -> T): T {
    val end = System.nanoTime() + READ_TURN_MS * 1_000_000L
    while (true) {
        try {
            return block()
        } catch (e: Refused) {
            if (e.code != "busy" || System.nanoTime() >= end) throw e
        }
        Thread.sleep(50)
    }
}
private const val READ_TURN_MS = 5000L

private val GESTURES = listOf("tap", "double_tap", "long_press", "drag", "swipe", "scroll")

private const val CLICK_SEQUENCE = "Click up to 20 nodes of one screen in this order; ids may repeat. For buttons whose effect you know, like keypad keys; not for one that sends, pays or deletes. Before each click the device checks that the window, the button and the other controls are still those you saw. outcome=partial: only the first clicked were sent, stopped=why; never resend them, go on from the answer. Answers like android_click."

/** Tools that neither change the app nor the device; reading may still need an approval on the device. */
private val READ_ONLY = setOf("status", "list_apps", "screen", "find", "wait", "observe", "text_read",
    "collect_text", "frame", "screenshot", "ocr")

/** Answered even while the owner holds the session: they read no screen and send nothing to the app. */
private val HELD = setOf("status", "end_batch", "collect_stop")

/** What to call after a refusal that only one tool leads on from. The caller still decides. */
private fun JsonObjectBuilder.putNext(code: String?) = when (code) {
    "wrong_target", "already_active" -> put("next", "android_open_app")
    "paused" -> put("next", "android_screen")
    else -> null
}

/** Only a look may wait for the owner to go on: an action would come as a surprise, so it is refused at once. */
private fun ControlEngine.awaitOwner(ms: Long) {
    if (!paused()) return
    val end = System.nanoTime() + ms * 1_000_000L
    while (paused()) {
        if (System.nanoTime() >= end) throw Refused("paused")
        Thread.sleep(100)
    }
    // Continued from a notification, whose panel still covers the app for a moment.
    val clear = System.nanoTime() + UNCOVER_MS * 1_000_000L
    while (System.nanoTime() < clear) try {
        screen()
        return
    } catch (e: Refused) {
        if (e.code !in setOf("obscured_window", "ambiguous_window", "no_screen", STALE)) return
        Thread.sleep(100)
    }
}
private const val UNCOVER_MS = 3_000L
internal const val HOLD_WAIT_MS = 20_000L
/** A published address gives up on an answer after 15 seconds. */
internal const val PUBLIC_HOLD_WAIT_MS = 10_000L

/** Tools that put an app or page in front; their sent reply says whether its screen can be read. */
private val MOVES = setOf("open_app", "switch_app", "home", "back")

/** What a reply says about a command that reached, or may have reached, the app. Null when nothing did. Never screen content. */
private fun CallToolResult.delivery(): JsonObject? {
    val reply = runCatching { Json.parseToJsonElement((content.first() as TextContent).text).jsonObject }.getOrNull() ?: return null
    val outcome = (reply["outcome"] as? JsonPrimitive)?.contentOrNull
    if (outcome == null && "selection" !in reply || outcome in setOf("not_sent", "pending_approval")) return null
    return JsonObject(reply.filterKeys { it in setOf("outcome", "errorCode", "clicked", "stopped", "selection", "copy") })
}

private fun Outcome.response(settled: ControlEngine.Settled? = null, arrival: ControlEngine.Arrival? = null, form: Form = Form.FULL): CallToolResult {
    // Going back may only have closed the keyboard; an opened app is always a screen the caller has not seen.
    val along = if (settled != null) settled.along(form) else arrival?.snapshot?.let { Along(it.screen, form).takeIf(Along::present) }
    return result(buildJsonObject {
        put("outcome", outcome)
        errorCode?.let { put("errorCode", it) }
        if (outcome == "not_sent") putNext(errorCode)
        if (arrival != null) {
            put("ready", arrival.snapshot != null)
            arrival.reason?.let { put("reason", it) }
        }
        inputMethod?.let { put("inputMethod", it) }
        display?.let {
            put("display", it)
            put("persistence", "unverified")
        }
        // Observation after a sent action, so the next step needs no extra screen read.
        if (settled != null) putSettled(settled, along)
        else arrival?.snapshot?.let {
            put("snapshotId", it.snapshotId)
            putKeyboard(it.screen)
            along?.put(this)
        }
    }, error = outcome !in setOf("sent", "pending_approval"), lines = along?.lines)
}

/**
 * The same screen in fewer characters: empty and default fields are left out, layout-only nodes
 * (no text, description, action or on/off state) are skipped, and the target package prefix is dropped from
 * resource ids. Node ids and the snapshotId stay valid for actions.
 */
private fun Snapshot.compactResponse() = result(buildJsonObject {
    putHead(this@compactResponse)
    put("nodes", screen.compactNodes())
})

/**
 * The compact form with one line instead of one object per node, and without bounds: id, "text", desc="description"
 * when it differs, on/off/partial, actions, #resource. Words are JSON strings, so an app's own line breaks and
 * quotes can never pass for another node.
 */
private fun Snapshot.linesResponse() = result(buildJsonObject { putHead(this@linesResponse) }, lines = screen.lines())

private fun JsonObjectBuilder.putHead(snapshot: Snapshot) = with(snapshot) {
    put("snapshotId", snapshotId)
    previousScreenId?.let { put("previousScreenId", it) }
    treeChanged?.let { put("treeChanged", it) }
    put("package", screen.packageName)
    put("windowId", screen.windowId)
    put("truncated", screen.truncated)
    putKeyboard(screen)
}

/** Everything but nodes that only lay out others: no text, description, action or on/off state. */
private val Screen.told get() = nodes.filter {
    it.text.isNotEmpty() || it.description.isNotEmpty() || it.actions.isNotEmpty() || it.checked != null
}
private fun Screen.resourceOf(node: Node) = node.resource.removePrefix("$packageName:id/")

private fun Screen.compactNodes() = buildJsonArray {
    for (node in told) addJsonObject {
        put("id", node.id)
        if (node.text.isNotEmpty()) put("text", node.text)
        if (node.description.isNotEmpty() && node.description != node.text) put("description", node.description)
        node.checked?.let { put("checked", it) }
        if (node.actions.isNotEmpty()) put("actions", JsonArray(node.actions.map { JsonPrimitive(it) }))
        put("bounds", node.bounds)
        if (node.resource.isNotEmpty()) put("resource", resourceOf(node))
    }
}

private fun Screen.lines() = told.joinToString("\n") { node ->
    buildList {
        add(node.id)
        if (node.text.isNotEmpty()) add(JsonPrimitive(node.text).toString())
        if (node.description.isNotEmpty() && node.description != node.text) add("desc=" + JsonPrimitive(node.description))
        node.checked?.let(::add)
        if (node.actions.isNotEmpty()) add(node.actions.joinToString(","))
        if (node.resource.isNotEmpty()) add("#" + resourceOf(node).replace(Regex("\\s"), "_"))
    }.joinToString(" ")
}

private fun Snapshot.response(form: Form) = when (form) {
    Form.FULL -> response()
    Form.COMPACT -> compactResponse()
    Form.LINES -> linesResponse()
}

private fun Snapshot.response() = result(buildJsonObject {
    put("snapshotId", snapshotId)
    previousScreenId?.let { put("previousScreenId", it) }
    treeChanged?.let { put("treeChanged", it) }
    put("package", screen.packageName)
    put("windowId", screen.windowId)
    put("revision", screen.revision)
    put("truncated", screen.truncated)
    putKeyboard(screen)
    putJsonArray("nodes") {
        for (node in screen.nodes) addJsonObject {
            put("id", node.id)
            put("text", node.text)
            put("description", node.description)
            node.checked?.let { put("checked", it) }
            put("actions", JsonArray(node.actions.map { JsonPrimitive(it) }))
            put("bounds", node.bounds)
            put("resource", node.resource)
            controls[node.id]?.let { control ->
                putJsonObject("control") {
                    put("id", control.id)
                    control.checked?.let { put("checked", it) }
                    put("actions", JsonArray(control.actions.map { JsonPrimitive(it) }))
                    put("bounds", control.bounds)
                }
            }
        }
    }
    if (lists.isNotEmpty()) putJsonArray("lists") {
        for (list in lists) addJsonObject { put("id", list.id); put("bounds", list.bounds) }
    }
})

internal fun Server.registerScreenTools(engine: ControlEngine, log: ActivityLog = ActivityLog(),
    inventory: () -> List<com.coredoit.coredoit_android_use.bridge.AppEntry> = { emptyList() },
    local: LocalFeatures? = null, image: ((String) -> ByteArray?)? = null,
    textOwner: (() -> Any?)? = null,
    visual: com.coredoit.coredoit_android_use.integration.VisualPort? = null,
    endBatch: (() -> Boolean)? = null, holdWait: () -> Long = { HOLD_WAIT_MS }, owned: () -> Boolean = { true }) {
    val form = java.util.concurrent.atomic.AtomicReference(Form.FULL)
    fun register(
        name: String,
        description: String,
        fields: List<String>,
        action: Boolean = false,
        optional: List<String> = emptyList(),
        tool: ControlEngine.(JsonObject) -> CallToolResult,
    ) {
        val invoke: ControlEngine.(JsonObject) -> CallToolResult = { args ->
            try {
                tool(args)
            } catch (e: Refused) {
                if (e.code != STALE || "snapshotId" !in args) throw e
                staleResponse(args, action, form.get())
            }
        }
        val requiredFields = fields - "timeoutMs" - optional
        val properties = buildJsonObject {
            for (field in fields) putJsonObject(field) {
                when (field) {
                    // Declared limits match the checks, so a client can stay inside them.
                    "maxScrolls" -> { put("type", "integer"); put("minimum", 1); put("maximum", 10) }
                    "maxCharacters", "limit" -> { put("type", "integer"); put("minimum", 1); put("maximum", 12000) }
                    "kind" -> { put("type", "string"); put("enum", JsonArray(GESTURES.map { JsonPrimitive(it) })) }
                    "nodeIds" -> {
                        put("type", "array")
                        putJsonObject("items") { put("type", "string") }
                        put("minItems", 1)
                        put("maxItems", SEQUENCE_MAX)
                    }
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
                        val directions = if (name in setOf("swipe","gesture")) SWIPE_DIRECTIONS else listOf("forward", "backward")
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
            toolAnnotations = if (name in READ_ONLY) ToolAnnotations(readOnlyHint = true) else null,
        ) { request ->
            val call = currentCoroutineContext()[RunningCalls.Call]
            runInterruptible(Dispatchers.IO) {
                var outcome = ActivityLog.Result.FAILED
                try {
                    val args = request.params.arguments ?: buildJsonObject {}
                    if (!args.keys.containsAll(requiredFields) || !fields.containsAll(args.keys)) invalid()
                    if (!owned()) throw Refused("cancelled")
                    val current = local?.engine ?: engine
                    if (name == "screen") current.awaitOwner(holdWait())
                    else if (name !in HELD && current.paused()) throw Refused("paused")
                    fun run() = when {
                        local == null || name == "screenshot" || name == "end_batch" -> engine.invoke(args)
                        // Status uses the granted engine only; polling must never lock out
                        // approval delivery or report permission loss while delivery runs.
                        name == "status" || name == "collect_stop" -> local.engine.invoke(args)
                        else -> {
                            var done: JsonObject? = null
                            try {
                                local.serial { local.engine.invoke(args).also { if (action) done = it.delivery() } }
                            } catch (e: Refused) {
                                // The session ended after the command: drop the screen, keep what is known about the command.
                                val known = done ?: throw e
                                result(buildJsonObject {
                                    known.forEach { (key, value) -> put(key, value) }
                                    if (name in MOVES && known["outcome"] == JsonPrimitive("sent")) {
                                        put("ready", false)
                                        put("reason", e.code)
                                    }
                                }, error = "outcome" in known && known["outcome"] != JsonPrimitive("sent"))
                            }
                        }
                    }
                    val work = { if (name in READ_ONLY) inTurn(::run) else run() }
                    (if (call == null) work() else call.run(work)).also {
                        if ((action || name == "screenshot") && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("\"outcome\":\"pending_approval\"") == true) outcome = ActivityLog.Result.PENDING
                        else if (name == "click_sequence" && it.isError != true && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("\"outcome\":\"partial\"") == true) outcome = ActivityLog.Result.SENT
                        else if (it.isError != true) outcome =
                            if (name in setOf("type","gesture","text_select","text_copy")) ActivityLog.Result.SENT else ActivityLog.Result.OK
                        else if (action && (it.content.firstOrNull() as? TextContent)?.text
                                ?.contains("\"outcome\":\"not_sent\"") == true) outcome = ActivityLog.Result.DENIED
                    }
                } catch (e: Refused) {
                    outcome = ActivityLog.Result.DENIED
                    // Held in the middle of it: the checks that then fail have other names.
                    val code = if ((local?.engine ?: engine).paused() && e.code in setOf("cancelled", STALE, "stale_frame")) "paused" else e.code
                    if (action) Outcome("not_sent", code).response()
                    else result(buildJsonObject { put("errorCode", code); putNext(code) }, error = true)
                } catch (_: Exception) {
                    // Whether an action got through before this is not known, so it is never called unsent.
                    if (action) Outcome("unknown", "request_failed").response()
                    else result(buildJsonObject { put("errorCode", "request_failed") }, error = true)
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
    if (visual != null) {
        register("frame","JPEG of the screen, valid 60s. region: left top right bottom in screen pixels; required, and clear of the keyboard, while a floating or split keyboard is up. capture_timeout/capture_failed: no image this time, not a protected screen; ask again with a new snapshotId.",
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
        val more = listOf("endX","endY","direction","distance")
        register("gesture","Touch x,y on the android_frame image. kind: tap, double_tap, long_press; drag (slow) and swipe (flick) also take endX,endY; scroll takes direction (of the finger) and distance in pixels. Never retry. Reuse frameId while frameUsesLeft>0; after a refusal take a new frame.",
            listOf("frameId","kind","x","y") + more,action=true,optional=more) { args ->
            val kind = args.string("kind")
            if (more.filter(args::containsKey) != when (kind) {
                    "tap","double_tap","long_press" -> emptyList()
                    "drag","swipe" -> listOf("endX","endY")
                    "scroll" -> listOf("direction","distance")
                    else -> invalid()
                }) invalid()
            try {
                var seen: ControlEngine.Settled? = null
                val reply = visual.act(this,args.string("frameId"),kind,args) { seen = it }
                // Without the mode that lets it look and act freely, a gesture shows no more than what was shared.
                val along = if (local?.autonomous() == true) seen?.along(form.get()) else null
                result(buildJsonObject {
                    reply.forEach { (key,value) ->
                        if (along == null || key !in setOf("changedText","changedState","moreChanges")) put(key,value)
                    }
                    along?.put(this)
                },lines=along?.lines)
            } catch (e: Refused) {
                if (paused()) throw Refused("paused")
                if (e.code !in setOf("frame_tree_changed","frame_target_changed","frame_context_changed",
                        "frame_expired","frame_geometry_changed","frame_rotated","frame_window_changed",
                        "stale_snapshot","stale_frame","capture_timeout","capture_failed")) throw e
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
        for ((name, description) in listOf(
            "text_select" to "Select characters [start,end) (UTF-16) of a node on the device. May need approval there.",
            "text_copy" to "Return characters [start,end) (UTF-16) of a node. destination=clipboard overwrites the device clipboard instead, with approval there.")) {
            val copying = name == "text_copy"
            val optional = if (copying) listOf("destination") else emptyList()
            register(name,description,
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
        register("collect_text", "Collect the text of a long list, starting with what a scroll node shows. direction forward/backward. Go on with android_collect_next.",
            listOf("snapshotId","nodeId","direction") + limits, optional = limits) {
            ensure(this)
            result(collector.start(this, it)).also { ensure(this) }
        }
        register("collect_next", "Scroll on and collect. Use each cursor once; after scroll_limit or time_limit go on with the new one. Backward batches go in front. Check gaps; never replay a failed scroll. After uncertain_overlap, behind_keyboard or context_changed observe and collect again from there; if keyboard is given, hide it first.",
            listOf("collectionId","cursor")) { args ->
            ensure(this)
            result(collector.next(this, args) { owner == textOwner() && (local == null || local.engine === this) })
                .also { ensure(this) }
        }
        register("collect_stop", "Stop collecting. Does not scroll.", listOf("collectionId")) {
            if (owner == null || owner != textOwner()) throw Refused("cancelled")
            result(collector.stop(this, it))
        }
        val options = listOf("mode","format","region","since","limit")
        register("observe", "Visible text only. mode text/ui/delta/region; delta needs since=snapshotId. format plain/compact/structured; plain has no on/off states. region: left top right bottom.", options, optional = options) {
            ensure(this)
            result(reader.observe(this, it)).also { ensure(this) }
        }
        register("text_read", "Read one long node; pass the returned cursor for more.",
            listOf("snapshotId","nodeId","cursor","limit"), optional = listOf("cursor","limit")) {
            ensure(this)
            result(reader.read(this, it)).also { ensure(this) }
        }
    }

    // Where the frame tool is, a second kind of picture would only be one more thing to choose from.
    if (image != null && visual == null)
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
    if (local?.canSwitch() == true)
        register("switch_app", "Switch to another approved app (canSwitch). Answers like android_open_app. already_active: use android_open_app. still_opening: launched but not in front yet, the app in use is unchanged; call this again.", listOf("package"), true) {
            if (actionStatus() in setOf("pending_approval", "approved")) throw Refused("busy")
            val moved = local.switchTo(it.string("package"))
            if (moved.outcome != "sent") moved.response() else moved.response(arrival = local.engine.observeArrival(), form = form.get())
        }
    register("status", "Permissions, time left and lastAction. After pending_approval check here, never resend. appInFront=false: android_open_app first. paused: the owner holds the session on the device; android_screen waits a while for them, after that tell the user.", emptyList()) {
        val status = this.status()
        result(buildJsonObject {
            put("package", status.packageName)
            put("label", status.label)
            put("canControl", status.canControl)
            if (this@register.paused()) put("paused", true)
            if (this@register.inFront() == false) put("appInFront", false)
            this@register.taskRemaining?.let { put("taskRemainingMs", it()) }
            this@register.approvalRemaining()?.let { put("approvalRemainingMs", it) }
            put("canScroll", status.canControl || this@register.canBrowse())
            put("canSwitch", local?.canSwitch() == true)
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
    register("list_apps", "The app in use, and others you may switch to (canSwitch).", emptyList()) {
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
    register("open_app", "Open or bring back the approved app. ready=true: its screen comes along. ready=false: not readable yet (reason); read android_screen, never resend.", listOf("package"), action = true) {
        var arrival: ControlEngine.Arrival? = null
        val outcome = this.openApp(it.string("package")) { seen -> arrival = seen }
        outcome.response(arrival = arrival, form = form.get())
    }
    for ((name, description) in listOf(
        "home" to "Go to the home screen. ready=false, wrong_target is normal: the app was left.",
        "back" to "Go back; also hides the keyboard. Answers like android_click. ready=false, wrong_target: the app was left.")) {
        register(name, description, listOf("snapshotId"), action = true) {
            val id = it.string("snapshotId")
            if (id.isBlank()) invalid()
            var arrival: ControlEngine.Arrival? = null
            val outcome = this.navigate(id, home = name == "home") { seen -> arrival = seen }.current()
            outcome.response(arrival?.change, arrival, form.get())
        }
    }
    register("find", "Nodes with exactly this text or description. control=the clickable item around a match; lists=what can be scrolled. Never guess among duplicates.", listOf("text")) {
        this.find(it.string("text")).response()
    }
    register("screen", "Read the screen. format lines (recommended): one node per line, id \"text\" desc=\"description\" on/off/partial actions #resource. compact: JSON with bounds. full (default): also empty fields and layout nodes. checked=on/off/partial: state of a switch or checkbox; its clickable row can be a parent. keyboard=its bounds; items under it are left out.",
        listOf("format"), optional = listOf("format")) {
        val asked = when (if ("format" in it) it.string("format") else "full") {
            "full" -> Form.FULL
            "compact" -> Form.COMPACT
            "lines" -> Form.LINES
            else -> invalid()
        }
        form.set(asked)
        this.screen().response(asked)
    }
    register("wait", "Wait until a node with exactly this text or description appears.", listOf("text", "timeoutMs")) {
        this.waitFor(it.string("text"), it.timeout()).response(form.get())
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
            val outcome = this.executeWhile(Command(name, snapshotId, nodeId, value), { true }) { before = it }.current()
            val settled = if (outcome.outcome == "sent") before?.let { observeAfter(it) } else null
            outcome.response(settled, form = form.get())
        }
    }
    mutation("click", "Click a node once. Never retry. The answer holds the next snapshotId and what changed; if there are controls you have not seen, all nodes of the screen come along. windowChanged or nodeIdsMoved without nodes: read android_screen. stale_snapshot: nothing was sent, the screen had changed; decide again from the answer (node=same/changed/gone). pending_approval: check android_status.")
    if (local?.autonomous() == true)
        register("click_sequence", CLICK_SEQUENCE, listOf("snapshotId", "nodeIds"), action = true) { args ->
            val snapshotId = args.string("snapshotId")
            val nodeIds = (args["nodeIds"] as? JsonArray ?: invalid()).map { (it as? JsonPrimitive)?.takeIf { id -> id.isString }?.content ?: invalid() }
            if (snapshotId.isBlank() || nodeIds.size !in 1..SEQUENCE_MAX || nodeIds.any { it.isBlank() }) invalid()
            val run = this.clickSequence(snapshotId, nodeIds)
            if (run.clicked == 0) return@register run.outcome.current().response()
            val along = run.settled?.along(form.get())
            result(buildJsonObject {
                put("outcome", if (run.outcome.outcome != "sent") run.outcome.outcome else if (run.stopped == null) "sent" else "partial")
                put("clicked", run.clicked)
                run.stopped?.let { put(if (run.outcome.outcome == "sent") "stopped" else "errorCode", it) }
                run.settled?.let { putSettled(it, along) }
            }, error = run.outcome.outcome != "sent", lines = along?.lines)
        }
    mutation("long_click", "Long-press a node once. Answers like android_click.")
    mutation("swipe", "Swipe once inside a scrollable node, in finger direction. Answers like android_click.", "direction")
    mutation("type", "Set a field's text without submitting. Never retry. sent does not prove it was saved. If the app shows the text but does not react, clear it and use the app's own keys. Answers like android_click.", "text")
    mutation("scroll", "Scroll a list once. Answers like android_click.", "direction")
}
