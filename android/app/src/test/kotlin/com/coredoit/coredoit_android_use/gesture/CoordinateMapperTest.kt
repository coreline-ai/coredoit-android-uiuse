package com.coredoit.coredoit_android_use.gesture

import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

class CoordinateMapperTest {
    private val area = Box(0,70,2000,1160)
    private val g = Geometry(2000,1200,1,area,Box(113,97,1904,1098),1280,715)
    private fun at(x:Int,y:Int) = buildJsonObject { put("x",x); put("y",y) }

    private val region = g.copy(crop=Box(100,100,500,350),jpegWidth=400,jpegHeight=250)
    private val state = FrameState(7,region,listOf(1),listOf(2),listOf(3),listOf(4))

    @Test fun pixelDriftMayOnlyPrecedeManualReview() {
        val drift = state.copy(full=listOf(5))
        state.compare(drift,false)
        fun reason(other: FrameState) = assertThrows(Refused::class.java) { state.compare(other,true) }.code
        assertEquals("frame_context_changed",reason(drift))
        assertEquals("frame_rotated",reason(state.copy(geometry=region.copy(rotation=3))))
        assertEquals("frame_window_changed",reason(state.copy(window=8)))
        assertEquals("frame_tree_changed",reason(state.copy(tree=listOf(5))))
        val changed = state.copy(aroundTarget=listOf(7))
        assertEquals("frame_target_changed",reason(changed))
        assertThrows(Refused::class.java) { state.compare(changed,false) }
    }

    /** Whole-picture fingerprints are only taken where they are compared: one that is missing never passes. */
    @Test fun aMissingFingerprintNeverCountsAsEqual() {
        val bare = state.copy(aroundTarget=emptyList(),full=emptyList(),context=emptyList())
        assertEquals("frame_target_changed",assertThrows(Refused::class.java) { bare.compare(bare,false) }.code)
        val near = bare.copy(aroundTarget=listOf(2))
        near.compare(near,false)
        assertEquals("frame_context_changed",assertThrows(Refused::class.java) { near.compare(near,true) }.code)
        val p = PreviewGrant { 0L }
        p.allow(this,bare) { true }
        assertFalse(p.consume(this,bare))
    }

    @Test fun previewIsScopedBoundedAndRevocable() {
        var time = 0L
        var live = true
        val owner = Any()
        val p = PreviewGrant { time }
        fun allow() = p.allow(owner,state) { live }
        assertFalse(p.consume(owner,state))
        allow()
        repeat(2) { assertTrue(p.consume(owner,state.copy(full=listOf(7)))) }
        assertFalse(p.consume(owner,state))
        allow()
        assertFalse(p.consume(Any(),state))
        allow()
        assertFalse(p.consume(owner,state.copy(context=listOf(6))))
        assertFalse(p.consume(owner,state))
        allow()
        assertFalse(p.consume(owner,state.copy(window=1)))
        allow()
        time += 60000
        assertFalse(p.consume(owner,state))
        p.allow(owner,state.copy(geometry=g)) { true }
        assertFalse(p.consume(owner,state.copy(geometry=g)))
        allow()
        live=false
        assertFalse(p.consume(owner,state))
    }

    @Test fun fractionalCropUsesJpegPixelCenters() {
        for (x in 20..1259) {
            val p = g.stroke(at(x,330),false)
            assertTrue(kotlin.math.abs(p.x1-(113+x*1791.0/1280)) <= 1)
            assertEquals(559,p.y1)
            assertEquals(p.x1,p.x2)
        }
        assertNotEquals(g,g.copy(rotation=2))
        assertThrows(Refused::class.java) { g.copy(crop=Box(0,0,120,120)) }
    }

    @Test fun rejectOutsideEdgesAndMalformedPaths() {
        for (x in listOf(-1,0,1279,1280,Int.MAX_VALUE))
            assertThrows(Refused::class.java) { g.stroke(at(x,100),false) }
        for (body in listOf("""{"x":80,"y":90,"endX":80,"endY":90}""",
            """{"x":80,"y":90,"endX":900,"endY":1}""",
            """{"x":"80","y":90,"endX":99,"endY":99}"""))
            assertThrows(Refused::class.java) { g.stroke(Json.parseToJsonElement(body).jsonObject,true) }
        val up = g.scroll(buildJsonObject { put("x",100);put("y",330);put("distance",100);put("direction","up") })
        assertTrue(up.y2 < up.y1 && up.x2 == up.x1)
        val stroke = g.stroke(buildJsonObject { put("x",50);put("y",50);put("endX",500);put("endY",300) },true)
        assertTrue(stroke.x2 > stroke.x1 && stroke.y2 > stroke.y1)
    }

    @Test fun expiredReplacedAndUsedFramesCannotDispatch() {
        var now = 0L
        val tickets = Once<Geometry> { now }
        tickets.issue("a",g)
        assertEquals(g,tickets.claim("a"))
        assertThrows(Refused::class.java) { tickets.claim("a") }
        tickets.issue("b",g)
        now += 60000
        assertThrows(Refused::class.java) { tickets.claim("b") }
        tickets.issue("c",g)
        tickets.issue("d",g)
        assertThrows(Refused::class.java) { tickets.claim("c") }
    }

    @Test fun nativeSelectionRejectsSplitSurrogatesAndOversize() {
        assertEquals("😀", selectedText("가😀나",1,3))
        assertThrows(Refused::class.java) { selectedText("가😀나",1,2) }
        assertThrows(Refused::class.java) { selectedText("a".repeat(12001),0,12001) }
        assertThrows(Refused::class.java) { selectedText("a",0,0) }
    }
}
