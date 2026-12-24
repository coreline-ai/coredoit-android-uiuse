package com.coredoit.coredoit_android_use.session

import com.coredoit.coredoit_android_use.advanced.Feature
import org.junit.Assert.*
import org.junit.Test

class ApprovalTextTest {
    @Test fun anAutonomousSessionNeverPromisesAQuestionItWillNotAsk() {
        val text = approvalScope(true, setOf(Feature.IMAGE, Feature.TEXT, Feature.SWITCH))
        assertFalse(text, text.contains("이 기기에서 확인"))
        assertTrue(text, text.contains("누르기·입력·스크롤을 확인 없이"))
        assertTrue(text, text.contains("화면 이미지를 확인 없이"))
        assertTrue(text, text.contains("전송·구매·삭제"))
        // Without image sharing it does not claim to send any.
        assertFalse(approvalScope(true, emptySet()).contains("이미지"))
    }

    @Test fun otherSessionsSayWhatIsAskedEachTime() {
        val browse = approvalScope(false, setOf(Feature.BROWSE, Feature.IMAGE))
        assertTrue(browse, browse.contains("누르기·입력·앱 열기는 할 때마다"))
        assertTrue(browse, browse.contains("화면 이미지는 보낼 때마다"))
        assertTrue(browse, browse.contains("위치를 누를 때도 매번"))
        assertFalse(browse, browse.contains("확인 없이"))
        val read = approvalScope(false, emptySet())
        assertEquals("화면의 글자를 읽기만 합니다.", read)
        assertFalse(approvalScope(false, setOf(Feature.IMAGE)).contains("위치를 누를"))
    }

    @Test fun theNumberIsReadDigitByDigitAndMinutesRoundUp() {
        assertEquals("4 8 2 9 1 3", spokenNumber("482 913"))
        assertEquals(10, minutesLeft(600_000))
        assertEquals(9, minutesLeft(540_000))
        assertEquals(1, minutesLeft(1))
        assertEquals(0, minutesLeft(0))
        assertEquals(0, minutesLeft(-5))
    }
}
