package com.coredoit.coredoit_android_use.gesture

import com.coredoit.coredoit_android_use.access.Stroke
import com.coredoit.coredoit_android_use.engine.contract.Refused
import com.coredoit.coredoit_android_use.text.Box
import kotlinx.serialization.json.*

internal fun JsonObject.integer(name: String): Int =
    (get(name) as? JsonPrimitive)?.takeUnless { it.isString }?.intOrNull ?: throw Refused("invalid_arguments")

/** [keyboard] is where it was when the image was made; one that appears, moves or hides changes the geometry. */
internal data class Geometry(val width: Int, val height: Int, val rotation: Int,
                             val area: Box, val crop: Box, val jpegWidth: Int, val jpegHeight: Int,
                             val keyboard: Box? = null) {
    init {
        if (width <= 0 || height <= 0 || rotation !in 0..3 ||
            !Box(0,0,width,height).contains(area) || !area.contains(crop) ||
            keyboard?.overlaps(crop) == true ||
            jpegWidth !in 1..(crop.r-crop.l) || jpegHeight !in 1..(crop.b-crop.t))
            throw Refused("unsafe_region")
    }

    private fun axis(n: Int, size: Int, low: Int, high: Int): Int {
        if (n !in 0 until size) throw Refused("outside_frame")
        return low + ((n + 0.5) * (high-low) / size).toInt()
    }

    fun scroll(args: JsonObject): Stroke {
        val distance = args.integer("distance")
        if (distance !in 1..maxOf(jpegWidth,jpegHeight)) throw Refused("invalid_arguments")
        val (dx,dy) = when ((args["direction"] as? JsonPrimitive)?.content) {
            "up" -> 0 to -distance
            "down" -> 0 to distance
            "left" -> -distance to 0
            "right" -> distance to 0
            else -> throw Refused("invalid_direction")
        }
        return stroke(buildJsonObject {
            val x = args.integer("x")
            val y = args.integer("y")
            put("x",x); put("y",y)
            put("endX",x+dx); put("endY",y+dy)
        },true)
    }

    fun stroke(args: JsonObject, moving: Boolean): Stroke {
        fun x(key: String) = axis(args.integer(key),jpegWidth,crop.l,crop.r)
        fun y(key: String) = axis(args.integer(key),jpegHeight,crop.t,crop.b)
        val startX = x("x")
        val startY = y("y")
        val endX = if (moving) x("endX") else startX
        val endY = if (moving) y("endY") else startY
        if (moving && startX == endX && startY == endY) throw Refused("invalid_arguments")
        if (minOf(startX,endX)-crop.l < 16 || minOf(startY,endY)-crop.t < 16 ||
            crop.r-maxOf(startX,endX) <= 16 || crop.b-maxOf(startY,endY) <= 16)
            throw Refused("unsafe_gesture")
        return Stroke(startX,startY,endX,endY)
    }
}

internal class Once<T>(private val now: () -> Long) {
    private var ticket: Triple<String,Long,T>? = null
    fun issue(id: String, data: T) { ticket = Triple(id,now()+60_000,data) }
    fun clear() { ticket = null }
    fun claim(id: String): T {
        val t = ticket
        clear()
        if (t == null || t.first != id) throw Refused("stale_frame")
        if (now() >= t.second) throw Refused("frame_expired")
        return t.third
    }
}
