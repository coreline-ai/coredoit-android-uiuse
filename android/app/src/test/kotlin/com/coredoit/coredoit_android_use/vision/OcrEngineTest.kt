package com.coredoit.coredoit_android_use.vision

import com.coredoit.coredoit_android_use.advanced.Line
import com.coredoit.coredoit_android_use.engine.contract.Refused
import org.junit.Assert.*
import org.junit.Test

class OcrEngineTest {
    private val line = Line("한글 ABC", 0, 1, 40, 30)

    @Test fun preservesCoordinatesAndBlankScreen() {
        assertEquals(listOf(line), OcrEngine.checked(listOf(line), 40, 30) { true })
        assertTrue(OcrEngine.checked(emptyList(), 40, 30) { true }.isEmpty())
    }

    @Test fun refusesUnsafeFrames() {
        for (lines in listOf(
            listOf(line.copy(text = "인 증"), line.copy(text = "번 호")),
            listOf(line.copy(text = "１２３-４５６")),
            listOf(line.copy(text = "Password:")),
            listOf(line.copy(text = "a\u200fb")),
            listOf(line.copy(left = -1)), listOf(line.copy(bottom = 31)), List(257) { line }
        )) assertThrows(Refused::class.java) { OcrEngine.checked(lines, 40, 30) { true } }
    }

    @Test fun rejectsLateRevocation() {
        var calls = 0
        val failure = assertThrows(Refused::class.java) {
            OcrEngine.checked(listOf(line), 40, 30) { ++calls == 1 }
        }
        assertEquals("cancelled", failure.code)
    }
}
