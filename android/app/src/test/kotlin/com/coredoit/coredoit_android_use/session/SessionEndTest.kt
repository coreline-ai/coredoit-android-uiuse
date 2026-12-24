package com.coredoit.coredoit_android_use.session

import com.coredoit.coredoit_android_use.session.SessionEnd.Reason
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SessionEndTest {
    private var now = 1_000L
    private val ending = SessionEnd({ now })

    @Test fun theFirstReasonStaysWhenCleanupFollows() {
        ending.begin("앱", 10)
        ending.end(Reason.SCREEN_OFF)
        now += 750
        ending.end(Reason.USER)
        ending.drop()
        assertEquals(mapOf("endReason" to "SCREEN_OFF", "endLabel" to "앱", "endMinutes" to 10, "endedAt" to 1_000L),
            ending.last())
    }

    @Test fun nothingIsReportedWithoutASession() {
        ending.end(Reason.SCREEN_OFF)
        assertTrue(ending.last().isEmpty())
    }

    @Test fun aNewSessionClearsTheOldReasonAndAFailedStartLeavesNone() {
        ending.begin("앱", 10)
        ending.end(Reason.AI)
        ending.begin("다른 앱", 120)
        assertTrue(ending.last().isEmpty())
        ending.drop()
        ending.end(Reason.SCREEN_OFF)
        assertTrue(ending.last().isEmpty())
    }

    @Test fun anEndTellsTheOwnerOnceAndNeverAfterTheirOwnStop() {
        val told = mutableListOf<String>()
        val ending = SessionEnd({ 5L }) { reason, label, minutes -> told += "$reason $label $minutes" }
        ending.begin("앱", 30)
        ending.end(Reason.EXPIRED)
        ending.end(Reason.USER)
        ending.begin("앱", 10)
        ending.drop()
        ending.end(Reason.AI)
        assertEquals(listOf("EXPIRED 앱 30"), told)
        assertNull(endNotice(Reason.USER, 10))
        assertEquals("정해진 시간 30분이 지나 끝났습니다", endNotice(Reason.EXPIRED, 30)!!.first)
        for (reason in Reason.entries - Reason.USER) {
            val (title, text) = endNotice(reason, 10)!!
            assertTrue(reason.name, title.endsWith("끝났습니다") || title.endsWith("끝냈습니다"))
            assertTrue(reason.name, text.isNotBlank())
        }
    }
}
