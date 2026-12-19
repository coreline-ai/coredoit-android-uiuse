package com.coredoit.coredoit_android_use.access

import com.coredoit.coredoit_android_use.engine.contract.*
import org.junit.Assert.*
import org.junit.Test

class KeepPasteScopeTest {
    private val app = KeepPasteScope.PACKAGE
    private val title = Node("0.1", "작업", "", listOf("type"), "", "$app:id/editable_title")
    private val row = title.copy(id = "0.2", text = "", resource = "$app:id/description")
    private val frame = Screen(app, 1, 2, listOf(title, row), false)
    private val scope = checkNotNull(KeepPasteScope.parse("작업|항목1|항목2"))
    private val edit = Command("type", "s", row.id, "항목1")

    @Test fun acceptsApprovedTextOnlyOnce() {
        assertFalse(scope.claim(frame, edit.copy(value = "항목3"), true))
        assertFalse(scope.claim(frame, edit.copy(action = "click"), true))
        assertFalse(scope.claim(frame, edit, false))
        assertTrue(scope.claim(frame, edit, true))
        assertFalse(scope.claim(frame, edit, true))
    }
    @Test fun requiresOneMatchingEditorAndEmptySibling() {
        for (bad in listOf(frame.copy(packageName = "elsewhere"), frame.copy(truncated = true),
            frame.copy(nodes = listOf(row)), frame.copy(nodes = listOf(title, title, row)),
            frame.copy(nodes = listOf(title.copy(text = "다른 메모"), row)),
            frame.copy(nodes = listOf(title.copy(id = "1.1"), row)),
            frame.copy(nodes = listOf(title, row.copy(text = "기존"))),
            frame.copy(nodes = listOf(title, row, row.copy(id = "0.3", text = edit.value))))) {
            assertFalse(scope.claim(bad, edit, true))
        }
    }
    @Test fun rejectsUnsafeOrAmbiguousPreviews() {
        for (spec in listOf(null, "제목", "제목| ", "제목|1|1", "제목|a\nb", "제목|a\u202eb",
            "제목|" + "x".repeat(49))) assertNull(KeepPasteScope.parse(spec))
    }
}
