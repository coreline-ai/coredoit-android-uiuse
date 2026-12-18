package com.coredoit.coredoit_android_use.advanced

import org.junit.Test
import org.junit.Assert.*

class GrantTest {
    @Test fun bindsSessionAndFeature() {
        fun grant() = Grant(setOf("a"), setOf(Feature.OCR), 10)
        val g = grant()
        assertTrue(g.allows(g, Feature.OCR, "a", 9))
        assertFalse(g.allows(grant(), Feature.OCR, "a", 9))
        assertFalse(g.allows(g, Feature.IMAGE, "a", 9))
        assertFalse(g.allows(g, Feature.OCR, "b", 9))
        assertFalse(g.allows(g, Feature.OCR, "a", 10))
    }
}
