package com.coredoit.coredoit_android_use.localai

import com.coredoit.coredoit_android_use.advanced.Proposal
import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

class LocalModelTest {
    @get:Rule val folder = TemporaryFolder()
    private val nodes = listOf(Node("row", "stop", "", listOf("click"), "", ""),
        Node("page", "", "", listOf("scroll"), "", ""))

    @Test fun acceptsOnlySupportedNodes() {
        assertEquals(Proposal("click", "row"), LocalModel.parse("click 0", nodes))
        assertEquals(Proposal("scroll", "page"), LocalModel.parse("scroll 1", nodes))
        assertEquals(Proposal("stop"), LocalModel.parse("stop", nodes))
        for (output in listOf("click 1", "scroll 0", "click 2", "click -1", "click 0\nclick 1",
            "type 1", "click row", "click 00", "stop".repeat(50))) {
            assertThrows(Refused::class.java) { LocalModel.parse(output, nodes) }
        }
        assertThrows(Refused::class.java) { LocalModel.parse("click 0", nodes + nodes) }
    }

    @Test fun rejectsTamperingAndRevocation() {
        val model = folder.newFile("model.task")
        model.writeText("abc")
        folder.newFile("model.sha256").writeText("ba7816bf8f01cfea414140de5dae2223b00361a396177a9cb410ff61f20015ad")
        assertEquals(model, LocalModel.verify(folder.root) {})
        assertThrows(Refused::class.java) { LocalModel.verify(folder.root) { throw Refused("cancelled") } }
        model.appendText("d")
        assertThrows(Refused::class.java) { LocalModel.verify(folder.root) {} }
    }
}
