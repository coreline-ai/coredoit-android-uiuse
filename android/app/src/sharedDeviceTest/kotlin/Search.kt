package com.coredoit.coredoit_android_use

import android.app.UiAutomation
import android.content.Intent
import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.mcp.LoopbackClient
import kotlinx.serialization.json.*
import org.junit.Assert.*

fun UiAutomation.awaitPackage(expected: String) {
    val deadline = android.os.SystemClock.elapsedRealtime() + 6000
    while (android.os.SystemClock.elapsedRealtime() < deadline) {
        if (rootInActiveWindow?.packageName?.toString() == expected) {
            waitForIdle(500, 4000)
            if (rootInActiveWindow?.packageName?.toString() == expected) return
        }
        Thread.sleep(100)
    }
    error("Expected test package did not become active")
}

fun verifySearch(client: LoopbackClient, automation: UiAutomation) {
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        fun JsonObject.value(key: String) = getValue(key).jsonPrimitive.content
        fun stable(): JsonObject {
            var previous: JsonObject? = null
            val frame = (1..10).firstNotNullOf { attempt ->
                if (previous != null) Thread.sleep(250)
                automation.waitForIdle(250, 6000)
                val current = client.call("screen")
                if (current["errorCode"] != null) {
                    if (attempt == 10 || current.value("errorCode") != "stale_snapshot")
                        error(current.value("errorCode"))
                    previous = null
                    return@firstNotNullOf null
                }
                val same = previous?.get("nodes") == current["nodes"] &&
                    previous?.get("revision") == current["revision"]
                previous = current
                current.takeIf { same }
            }
            assertEquals("com.coredoit.fixture",frame.value("package"))
            assertFalse(frame.toString().contains("/test_password"))
            return frame
        }
        fun JsonObject.nodes() = getValue("nodes").jsonArray.map { it.jsonObject }
        fun JsonObject.supports(action: String) = JsonPrimitive(action) in getValue("actions").jsonArray
        fun input(frame: JsonObject, node: JsonObject, action: String, value: String = "") {
            val args = buildJsonObject {
                put("snapshotId",frame.value("snapshotId"))
                put("nodeId",node.value("id"))
                if (action == "type") put("text",value)
                if (action == "scroll" || action == "swipe") put("direction",value)
            }
            val result = client.call(action,args.toString())
            assertEquals(action + " " + result["errorCode"], "sent", result.value("outcome"))
        }
        fun waitFor(text: String) {
            val result = client.call("wait",buildJsonObject { put("text",text) }.toString())
            check(result["errorCode"] == null) { "wait " + result["errorCode"] }
            assertTrue(result.nodes().any { it.value("text") == text })
        }
        fun click(text: String) {
            val frame = stable()
            input(frame, frame.nodes().single { it.value("text") == text }, "click")
        }
        client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"emulator","version":"1"},"capabilities":{}}""")
            client.rpc("notifications/initialized","{}",202)
            assertEquals(13, client.rpc("tools/list","{}").getValue("tools").jsonArray.size)
            assertEquals("com.coredoit.fixture", client.call("status").value("package"))
            assertEquals("com.coredoit.fixture", client.call("list_apps").getValue("apps")
                .jsonArray.single().jsonObject.value("package"))
            instrumentation.targetContext.startActivity(Intent().setClassName(
                "com.coredoit.fixture", "com.coredoit.fixture.MainActivity"
            ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            automation.awaitPackage("com.coredoit.fixture")
            val rounds = InstrumentationRegistry.getArguments().getString("rounds")?.toInt() ?: 2
            val live = InstrumentationRegistry.getArguments().getString("device") == "true"
            var swiped = false
            repeat(rounds) { index ->
                if (index > 0) {
                    click("다시 검색")
                    click("정렬 전환")
                }
                val initial = stable()
                assertTrue(initial.nodes().any { it.value("text") == if (index % 2 == 0) "기본 순서" else "역순" })
                input(initial, initial.nodes().single { it.supports("type") }, "type", "바다")
                stable()
                waitFor("검색 결과")
                var moves = 0
                while (true) {
                    val frame = stable()
                    val row = frame.nodes().singleOrNull { it.value("text") == "바다 연구소 · 부산" }
                    if (row != null && row.supports("click")) {
                        input(frame, row, "click")
                        break
                    }
                    check(++moves <= 12)
                    if (live && !swiped && moves == 2) {
                        input(frame, frame.nodes().single { it.supports("swipe") }, "swipe", "up")
                        val after = stable()
                        assertTrue(frame["nodes"] != after["nodes"])
                        swiped = true
                    } else {
                        input(frame, frame.nodes().single { it.supports("scroll") }, "scroll", "forward")
                    }
                }
                stable()
                waitFor("BUSAN-02")
                assertTrue(client.call("find", """{"text":"BUSAN-02"}""").nodes()
                    .any { it.value("text") == "BUSAN-02" })
            }
            run {
                val detail = stable()
                input(detail, detail.nodes().single { it.value("text") == "다시 검색" }, "long_click")
                stable()
                waitFor("길게 누름 확인")
                if (live) check(swiped) { "Missing swipe coverage" }
                fun navigate(action: String) {
                    val frame = stable()
                    val result = client.call(action, buildJsonObject {
                        put("snapshotId", frame.value("snapshotId"))
                    }.toString())
                    assertEquals(action, "sent", result.value("outcome"))
                    automation.waitForIdle(950, 6000)
                }
                navigate("back")
                stable()
                waitFor("관측 지점 검색")
                navigate("home")
                val deadline = android.os.SystemClock.elapsedRealtime() + 6000
                while (automation.rootInActiveWindow?.packageName?.toString()
                        .let { it == null || it == "com.coredoit.fixture" }) {
                    check(android.os.SystemClock.elapsedRealtime() < deadline) { "Home did not become active" }
                    Thread.sleep(100)
                }
                automation.waitForIdle(500, 5000)
                assertFalse(client.call("screen").containsKey("nodes"))
                val open = client.call("open_app", """{"package":"com.coredoit.fixture"}""")
                assertEquals("sent", open.value("outcome"))
                automation.awaitPackage("com.coredoit.fixture")
                stable()
            }
}
