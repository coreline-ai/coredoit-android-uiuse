package com.coredoit.coredoit_android_use.advanced

import android.graphics.Bitmap
import com.coredoit.coredoit_android_use.engine.contract.Snapshot

enum class Feature(val laboratoryOnly: Boolean = false) { IMAGE, OCR, BROWSE, TEXT, SWITCH, REPEAT, AI(true) }

/** The identity of the grant matters even if a new session selects the same apps. */
class Grant(val apps: Set<String>, val features: Set<Feature>, val expiresAt: Long) {
    init {
        val group = apps.size == 4 && Feature.SWITCH in features &&
            features.all { it in setOf(Feature.SWITCH, Feature.TEXT, Feature.BROWSE, Feature.IMAGE) }
        require((apps.size in 1..3 || group) && apps.none(String::isBlank))
    }
    fun allows(current: Grant?, feature: Feature, pkg: String, now: Long) =
        this === current && now < expiresAt && feature in features && pkg in apps
}

data class Frame(val snapshot: Snapshot, val bitmap: Bitmap, val left: Int = 0, val top: Int = 0)
data class Line(val text: String, val left: Int, val top: Int, val right: Int, val bottom: Int)
data class Proposal(val action: String, val nodeId: String = "")
