package com.coredoit.coredoit_android_use.integration

import android.graphics.*
import android.os.SystemClock
import android.view.WindowManager
import com.coredoit.coredoit_android_use.access.*
import com.coredoit.coredoit_android_use.advanced.Frame
import com.coredoit.coredoit_android_use.advanced.Feature
import com.coredoit.coredoit_android_use.capture.WindowCapture
import com.coredoit.coredoit_android_use.engine.ControlEngine
import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.gesture.*
import com.coredoit.coredoit_android_use.text.Box
import java.security.MessageDigest
import java.util.UUID
import kotlinx.serialization.json.*

/** Scoped to one MCP session. Only geometry and fingerprints survive between calls. */
internal interface VisualPort {
    fun capture(engine: ControlEngine, id: String, crop: Box?): Pair<JsonObject,ByteArray>
    fun act(engine: ControlEngine, key: String, action: String, args: JsonObject): JsonObject
}

internal class VisualSession(private val local: LocalFeatures, private val owner: Any) : VisualPort {
    // [uses] counts gestures after the first; [until] is the frame's original 60-second limit.
    private data class Mark(val engine: ControlEngine, val state: FrameState, val uses: Int = 0,
                            val until: Long = Long.MAX_VALUE) {
        val shape get() = state.geometry
        val tree get() = state.tree
    }
    private val previews = PreviewGrant(SystemClock::elapsedRealtime)
    private val tickets = Once<Pair<Mark,() -> Boolean>>(SystemClock::elapsedRealtime)

    private fun state(engine: ControlEngine, screen: Screen, bitmap: Bitmap, g: Geometry): FrameState {
        val target = MessageDigest.getInstance("SHA-256")
        val outside = MessageDigest.getInstance("SHA-256")
        val left = g.crop.l - g.area.l
        val right = g.crop.r - g.area.l
        val top = g.crop.t - g.area.t
        val bottom = g.crop.b - g.area.t
        val x0 = (left-24).coerceAtLeast(0)
        val x1 = (right+24).coerceAtMost(bitmap.width)
        val hash = MessageDigest.getInstance("SHA-256")
        var first: Int? = null
        var visible = false
        val line = IntArray(bitmap.width)
        val bytes = java.nio.ByteBuffer.allocate(4 * line.size)
        val ints = bytes.asIntBuffer()
        // FNV-1a per 32px tile: fingerprints only, so a later gesture can compare its own area.
        val columns = (bitmap.width + TILE - 1) / TILE
        val tiles = LongArray(columns * ((bitmap.height + TILE - 1) / TILE)) { -0x340d631b7bdddcdbL }
        for (y in 0 until bitmap.height) {
            bitmap.getPixels(line,0,line.size,0,y,line.size,1)
            val base = (y / TILE) * columns
            for (x in line.indices) {
                val index = base + x / TILE
                tiles[index] = (tiles[index] xor (line[x].toLong() and 0xffffffffL)) * 0x100000001b3L
            }
            if (first == null) first = line[0]
            if (!visible) {
                val base = first
                visible = line.any { it != base }
            }
            ints.rewind()
            ints.put(line)
            val row = bytes.array()
            hash.update(row)
            if (y in top-24 until bottom+24) target.update(row,x0*4,(x1-x0)*4)
            if (y in top until bottom) {
                outside.update(row,0,left*4)
                outside.update(row,right*4,row.size-right*4)
            } else outside.update(row)
        }
        if (!visible) throw Refused("blank_frame")
        // Only text inside an unchanged set of nodes can change under a preview grant.
        val structure = screen.copy(nodes=screen.nodes.map { node ->
            if (g.crop.contains(Box.parse(node.bounds))) node.copy(text="",description="") else node
        })
        outside.update(engine.stableDigest(structure).toByteArray())
        // Paths are left out: a node added elsewhere shifts ids without changing what is at a target.
        val prints = screen.nodes.mapNotNull { node ->
            runCatching {
                NodePrint(Box.parse(node.bounds), fingerprint(listOf(node.text, node.description, node.resource,
                    node.actions.joinToString(","), node.clipped, node.obscured).joinToString("\u0000")))
            }.getOrNull()
        }
        return FrameState(screen.windowId,g,engine.stableDigest(screen),
            target.digest().toList(),hash.digest().toList(),outside.digest().toList(),
            tiles.toList(),columns,prints)
    }

    @Suppress("DEPRECATION")
    private fun display(service: ControlService): Triple<Int,Int,Int> {
        val d = service.getSystemService(WindowManager::class.java).defaultDisplay
        val p = Point()
        d.getRealSize(p)
        return Triple(p.x,p.y,d.rotation)
    }

    private fun stale(): Nothing = throw Refused("stale_frame")

    private fun <T> checked(engine: ControlEngine, snapshot: Snapshot, crop: Box?, use: (Frame,Mark)->T): T {
        val service = ControlService.instance ?: throw Refused("not_ready")
        val ok = { owner == local.actionOwner() && local.engine === engine && ControlService.instance === service }
        val screen = display(service)
        val frame = WindowCapture.capture(service,snapshot,ok)
        try {
            engine.assertCurrent(snapshot.screen)
            if (!ok() || screen != display(service)) stale()
            val source = frame.bitmap
            val area = Box(frame.left,frame.top,frame.left+source.width,frame.top+source.height)
            val box = crop ?: area
            if (!area.contains(box)) throw Refused("unsafe_region")
            val w = box.r-box.l
            val h = box.b-box.t
            val (jw,jh) = WindowCapture.scaled(w,h)
            val shape = Geometry(screen.first,screen.second,screen.third,area,box,jw,jh)
            val mark = Mark(engine,state(engine,snapshot.screen,source,shape))
            val part = Bitmap.createBitmap(source,box.l-area.l,box.t-area.t,w,h)
            try { return use(Frame(snapshot,part,box.l,box.t),mark) }
            finally { if (part !== source) part.recycle() }
        } finally { frame.bitmap.recycle() }
    }

    override fun capture(engine: ControlEngine, id: String, crop: Box?): Pair<JsonObject,ByteArray> {
        tickets.clear()
        val lease = engine.actionLease()
        val snapshot = engine.consumeForCapture(id)
        return checked(engine,snapshot,crop) { frame, mark ->
            val valid = { owner == local.actionOwner() && local.engine === engine && lease() }
            val repeated = previews.consume(engine,mark.state)
            if (!repeated && !local.autonomous()) {
                val small = crop != null && mark.state.smallRegion()
                val extra = if (small) " 추가 허용 시 60초 안에 같은 위치의 변경된 내용도 2장까지 전송합니다. 탭은 별도 승인합니다." else ""
                if (review("선택 영역 이미지 공유",local.active+" · 연결된 AI에 이 사진을 보냅니다."+extra,
                        frame.bitmap,valid,repeatRegion=small)) {
                    previews.allow(engine,mark.state,lease)
                }
            }
            if (!valid()) stale()
            val bytes = WindowCapture.jpeg(frame)
            if (!valid()) { bytes.fill(0); stale() }
            val key = UUID.randomUUID().toString()
            val expires = SystemClock.elapsedRealtime()+60_000
            tickets.issue(key,mark.copy(until=expires) to { SystemClock.elapsedRealtime() < expires && lease() })
            val g = mark.shape
            buildJsonObject {
                put("repeatPreviewUsed",repeated)
                put("frameId",key); put("snapshotId",id)
                put("screenWidth",g.width); put("screenHeight",g.height)
                put("imageWidth",g.jpegWidth); put("imageHeight",g.jpegHeight)
                put("rotationDegrees",90*g.rotation); put("coordinates","jpeg_pixels")
                putJsonArray("captureRect") { with(g.crop) { add(l); add(t); add(r); add(b) } }
            } to bytes
        }
    }

    override fun act(engine: ControlEngine, key: String, action: String, args: JsonObject): JsonObject {
        val (mark,frameLease) = tickets.claim(key)
        // A reused frame keeps its original limit; report it as expired, like a first use.
        if (SystemClock.elapsedRealtime() >= mark.until) throw Refused("frame_expired")
        if (!frameLease() || mark.engine !== engine || local.actionOwner() != owner)
            throw Refused("frame_grant_changed")
        // Name a rotation or resize before any region check, so the AI knows to observe again.
        ControlService.instance?.let { service ->
            val (width,height,rotation) = display(service)
            if (rotation != mark.shape.rotation) throw Refused("frame_rotated")
            if (width != mark.shape.width || height != mark.shape.height) throw Refused("frame_geometry_changed")
        }
        val count = if ("count" in args) args.integer("count") else 1
        if (count !in 1..2 || count == 2 && action != "tap") throw Refused("invalid_arguments")
        val motion = action in listOf("drag","swipe_at","scroll_at")
        val stroke = if (action == "scroll_at") mark.shape.scroll(args) else mark.shape.stroke(args,motion)
        val (x,y,u,v) = stroke
        // Only the pixels this gesture can touch must stay put; structure is checked in full.
        val guard = guardBox(x,y,u,v)
        val (label,duration) = when (action) {
            "tap" -> (if (count == 2) "두 번 탭" else "한 번 탭") to 65L
            "long_press" -> "길게 누르기" to 750L
            "drag" -> "천천히 끌기" to 950L
            "scroll_at" -> "지정 위치 스크롤" to 350L
            "swipe_at" -> "쓸어 넘기기" to 280L
            else -> throw Refused("invalid_arguments")
        }
        val lease = engine.actionLease()
        val valid = { owner == local.actionOwner() && local.engine === engine && lease() && frameLease() }
        // A frame that runs out mid-gesture is expired, not stale: the AI should take a new one.
        fun ended(): Nothing = if (SystemClock.elapsedRealtime() >= mark.until) throw Refused("frame_expired") else stale()
        fun fresh() = engine.consumeForCapture(engine.screen().snapshotId)
        // A frame reused in autonomous mode checks only what this gesture can reach against the image.
        val continuing = mark.uses > 0
        val reviewed = checked(engine,fresh(),mark.shape.crop) { frame,current ->
            if (!valid() || current.engine !== mark.engine) ended()
            if (continuing) mark.state.compareContinuation(current.state,guard)
            else mark.state.compare(current.state,afterReview=false,guard=guard)
            val preview = frame.bitmap.copy(Bitmap.Config.ARGB_8888,true) ?: stale()
            try {
                val canvas = Canvas(preview)
                canvas.translate(-frame.left.toFloat(),-frame.top.toFloat())
                val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.RED; strokeWidth = 6f; style = Paint.Style.STROKE }
                canvas.drawCircle(x.toFloat(),y.toFloat(),16f,paint)
                if (motion) {
                    canvas.drawLine(x.toFloat(),y.toFloat(),u.toFloat(),v.toFloat(),paint)
                    paint.style = Paint.Style.FILL
                    canvas.drawCircle(u.toFloat(),v.toFloat(),10f,paint)
                }
                if (!local.autonomous())
                    review("표시된 위치에 "+label,local.active+" · 대상과 결과를 확인하세요. 전송·삭제·결제라면 거절하세요.",preview,valid)
            } finally { preview.recycle() }
            current.state
        }
        Thread.sleep(250)
        val last = fresh()
        var deadline = Long.MAX_VALUE
        fun send() = checked(engine,last,mark.shape.crop) { _,current ->
            if (!valid() || current.engine !== mark.engine) ended()
            reviewed.compare(current.state,afterReview=true,guard=guard)
            val g = mark.shape
            fun rect(b: Box) = Rect(b.l,b.t,b.r,b.b)
            dispatchStroke(rect(g.crop),stroke,emptyList(),duration) {
                val service = ControlService.instance ?: stale()
                WindowCapture.validate(service,last,rect(g.area),valid)
                engine.assertCurrent(last.screen)
                if (!valid()) ended()
                if (SystemClock.elapsedRealtime() >= deadline || display(service) != Triple(g.width,g.height,g.rotation)) stale()
            }
        }
        send()
        // A second tap is a separately revalidated part of the approved pair, never a retry.
        val partial = if (count == 2) {
            deadline = SystemClock.elapsedRealtime() + android.view.ViewConfiguration.getDoubleTapTimeout()
            try { send(); false }
            catch (e: Refused) { true }
        } else false
        // Autonomous mode keeps the frame for further gestures within its original 60 seconds.
        val reusable = FRAME_REUSE > 0 && !partial && mark.uses < FRAME_REUSE && local.autonomous()
        if (reusable) tickets.issue(key,mark.copy(uses=mark.uses+1) to frameLease)
        return buildJsonObject {
            put("outcome",if (partial) "second_tap_blocked" else "sent")
            if (reusable) put("frameUsesLeft",FRAME_REUSE-mark.uses)
            put("delivered",if (partial) 1 else count)
            val next = runCatching {
                engine.awaitRevision(last.screen.revision,600)
                engine.screen()
            }.getOrNull()
            if (next != null && valid()) {
                put("snapshotId",next.snapshotId)
                put("treeChanged",engine.stableDigest(next.screen) != mark.tree)
                if (local.has(Feature.TEXT) && next.screen.windowId == last.screen.windowId && !next.screen.truncated) {
                    val before = last.screen.nodes.associateBy { it.id }
                    val changed = next.screen.nodes.filter { n ->
                        n != before[n.id] && !n.obscured && !n.clipped && n.text.isNotBlank() &&
                            runCatching { mark.shape.crop.contains(Box.parse(n.bounds)) }.getOrDefault(false)
                    }
                    putJsonArray("changedText") { changed.take(16).forEach { add(it.text) } }
                    put("moreChanges",changed.size > 16)
                }
            }
            put("completion","unverified")
        }
    }
}
