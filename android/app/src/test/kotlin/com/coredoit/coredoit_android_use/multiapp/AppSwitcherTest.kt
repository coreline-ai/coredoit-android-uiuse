package com.coredoit.coredoit_android_use.multiapp

import com.coredoit.coredoit_android_use.multiapp.AppSwitcher.Result.*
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
                assertEquals(ARRIVED, switcher.switchTo(target, { true }, { true }) {
                    if (time == start) "com.coredoit.coredoit_android_use" else target
                })
                assertEquals(150L, time - start)
            }
        }
    }

    @Test fun doesNotLaunchForInvalidTargetsOrRevokedGrant() {
        apps.add("d")
        for (pkg in listOf("a", "d", "b")) {
            assertEquals(FAILED, switcher.switchTo(pkg, { pkg != "b" }, { errorLaunch() }) { pkg })
        }
    }

    private fun errorLaunch(): Boolean = throw AssertionError("unexpected launch")

    @Test fun deniesReentry() {
        assertEquals(ARRIVED, switcher.switchTo("b", { true }, {
            assertEquals(FAILED, switcher.switchTo("c", { true }, { errorLaunch() }) { "c" })
            true
        }) { "b" })
    }

    @Test fun unrelatedAppEvenIfAllowedStopsTransition() {
        var front = "a"
        assertEquals(FAILED, switcher.switchTo("b", { true }, { front = "c"; true }) { front })
        assertEquals(0L, time)
    }

    @Test fun startsFromAHomeScreenOrAnyOtherAppThatIsStillInFront() {
        // After android_home the launcher is in front, and still is for a moment after the launch.
        for ((target, other) in listOf("b" to "launcher", "a" to "elsewhere", "b" to "c")) {
            val start = time
            assertEquals(ARRIVED, switcher.switchTo(target, { true }, { true }) { if (time - start < 300) other else target })
            assertEquals(400L, time - start)
        }
        // Another app that comes up instead still fails at once. One that never leaves only means "late".
        var front = "launcher"
        val start = time
        assertEquals(FAILED, switcher.switchTo("c", { true }, { front = "elsewhere"; true }) { front })
        assertEquals(start, time)
        assertEquals(LATE, switcher.switchTo("c", { true }, { true }) { "launcher" })
        assertEquals(5000L, time - start)
        // Seen in front once, then gone again: not a switch.
        val again = time
        assertEquals(LATE, switcher.switchTo("c", { true }, { true }) { if (time == again + 50) "c" else "launcher" })
    }

    @Test fun anAppThatOnlyTakesLongerCanBeAskedForAgain() {
        // 6.3 seconds until it shows, like the first start of an app on a loaded device.
        val front = { if (time < 6300) "a" else "b" }
        assertEquals(LATE, switcher.switchTo("b", { true }, { true }, front))
        assertEquals(5000L, time)
        // Still in use: the app from before. The second request finds the new one coming up.
        assertEquals(FAILED, switcher.switchTo("a", { true }, { errorLaunch() }, front))
        assertEquals(ARRIVED, switcher.switchTo("b", { true }, { true }, front))
        assertEquals(6400L, time)
    }

    @Test fun lateIsOnlySaidWhileStillPermittedAndNothingElseCameUp() {
        assertEquals(LATE, switcher.switchTo("b", { true }, { true }) { null })
        assertEquals(FAILED, switcher.switchTo("b", { time < 9900 }, { true }) { "a" })
        val start = time
        assertEquals(FAILED, switcher.switchTo("b", { true }, { true }) { if (time - start < 4000) "a" else "elsewhere" })
    }

    @Test fun aCallerThatStopsWaitingLeavesTheAppInUse() {
        val waiting = AppSwitcher(apps, "a", { time }, { throw InterruptedException() })
        assertEquals(LATE, waiting.switchTo("b", { true }, { true }) { "a" })
        assertTrue(Thread.interrupted())
        assertEquals(ARRIVED, AppSwitcher(apps, "a", { time }, { time += it }).switchTo("b", { true }, { true }) { "b" })
    }

    @Test fun revocationAtFinalSample() {
        var valid = true
        assertEquals(FAILED, switcher.switchTo("b", { valid }, { true }) {
            valid = time < 100
            "b"
        })
    }

    @Test fun unstableTargetIsNotAccepted() {
        assertEquals(LATE, switcher.switchTo("b", { true }, { true }) {
            if (time == 0L) "b" else "a"
        })
    }

    @Test fun failedLaunch() {
        var looks = 0
        assertEquals(FAILED, switcher.switchTo("b", { true }, { assertEquals(1, looks); false }) { looks++; "a" })
        assertEquals(1, looks)
    }
}
