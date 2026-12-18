package com.coredoit.coredoit_android_use.multiapp

import org.junit.Assert.*
import org.junit.Test

class AppSwitcherTest {
    private var time = 0L
    private val apps = mutableSetOf("a", "b", "c")
    private val switcher = AppSwitcher(apps, "a", { time }, { time += it })

    @Test fun roundTrips() {
        repeat(30) {
            for (target in listOf("b", "a")) {
                val start = time
                assertTrue(switcher.switchTo(target, { true }, { true }) {
                    if (time == start) "com.coredoit.coredoit_android_use" else target
                })
                assertEquals(150L, time - start)
            }
        }
    }

    @Test fun doesNotLaunchForInvalidTargetsOrRevokedGrant() {
        apps.add("d")
        for (pkg in listOf("a", "d", "b")) {
            assertFalse(switcher.switchTo(pkg, { pkg != "b" }, { errorLaunch() }) { pkg })
        }
    }

    private fun errorLaunch(): Boolean = throw AssertionError("unexpected launch")

    @Test fun deniesReentry() {
        assertTrue(switcher.switchTo("b", { true }, {
            assertFalse(switcher.switchTo("c", { true }, { errorLaunch() }) { "c" })
            true
        }) { "b" })
    }

    @Test fun unrelatedAppEvenIfAllowedStopsTransition() {
        assertFalse(switcher.switchTo("b", { true }, { true }) { "c" })
        assertEquals(0L, time)
    }

    @Test fun expires() {
        assertFalse(switcher.switchTo("b", { true }, { true }) { null })
        assertEquals(5000L, time)
    }

    @Test fun revocationAtFinalSample() {
        var valid = true
        assertFalse(switcher.switchTo("b", { valid }, { true }) {
            valid = time < 100
            "b"
        })
    }

    @Test fun unstableTargetIsNotAccepted() {
        assertFalse(switcher.switchTo("b", { true }, { true }) {
            if (time == 0L) "b" else "a"
        })
    }

    @Test fun failedLaunch() {
        assertFalse(switcher.switchTo("b", { true }, { false }) { throw AssertionError() })
    }
}
