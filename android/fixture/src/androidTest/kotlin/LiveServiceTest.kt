package com.coredoit.fixture

import android.app.UiAutomation
import android.content.Intent
import android.view.accessibility.AccessibilityNodeInfo
import androidx.test.platform.app.InstrumentationRegistry
import com.coredoit.coredoit_android_use.verifySearch
import com.coredoit.coredoit_android_use.mcp.LoopbackClient
import org.junit.Test
import org.junit.Assume.assumeTrue
import kotlinx.serialization.json.*

/** Keep the actual service process alive by running in the separate fixture APK. */
class LiveServiceTest {
    @Test fun approvedDevice() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("device") == "true")
        runDashboard(false)
    }

    @Test fun privateHttps() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("privateHttps") == "true")
        assumeTrue(android.os.Build.MODEL == "IM-H842")
        runDashboard(true)
    }

    // Opt in per run, with explicit consent to publish the fixture for this test.
    @Test fun temporaryFunnel() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("publicFixture") == "allow-once")
        assumeTrue(android.os.Build.MODEL == "IM-H842")
        runDashboard(true, true)
    }

    @Test fun usbFixture() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("usbFixture") == "once")
        assumeTrue(android.os.Build.MODEL == "IM-H842")
        runDashboard(false, usb = true)
    }

    @Test fun preflightOnly() {
        assumeTrue(InstrumentationRegistry.getArguments().getString("preflight") == "true")
        assumeTrue(android.os.Build.MODEL == "IM-H842")
        runDashboard(false, checkOnly = true)
    }

    private fun runDashboard(verifyHttps: Boolean, publicTest: Boolean = false, checkOnly: Boolean = false, usb: Boolean = false) {
        val inst = InstrumentationRegistry.getInstrumentation()
        val ui = inst.getUiAutomation(UiAutomation.FLAG_DONT_SUPPRESS_ACCESSIBILITY_SERVICES)
        val app = "com.coredoit.coredoit_android_use"
        fun dashboard() {
            inst.targetContext.startActivity(Intent().setClassName(app, "$app.MainActivity")
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
            Thread.sleep(500)
            ui.waitForIdle(850, 6000)
        }
        fun nodes(): List<AccessibilityNodeInfo> {
            val root = ui.rootInActiveWindow ?: return emptyList()
            if (root.packageName != app) return emptyList()
            val list = mutableListOf<AccessibilityNodeInfo>()
            fun collect(node: AccessibilityNodeInfo) {
                list.add(node)
                for (i in 0 until node.childCount) node.getChild(i)?.let { collect(it) }
            }
            collect(root)
            return list
        }
        fun title(n: AccessibilityNodeInfo) = (n.contentDescription ?: n.text ?: "").toString()
        fun find(label: String) = nodes().filter { title(it).contains(label) }
            .sortedByDescending { it.isClickable }.firstOrNull()
        fun describe() = nodes().take(45).joinToString(" ") { node ->
            val name = listOf("com.coredoit.fixture","화면 제어 허용","세션 시작","접근성 서비스 연결됨","세션 중지").firstOrNull { title(node).contains(it) }
            if(name == null) "" else "$name:${node.className}:${node.isClickable}:${node.isChecked}:${node.isEnabled}"
        }
        fun seek(label: String): AccessibilityNodeInfo? {
            find(label)?.let { return it }
            for (action in listOf(AccessibilityNodeInfo.ACTION_SCROLL_BACKWARD,
                AccessibilityNodeInfo.ACTION_SCROLL_FORWARD)) {
                for (i in 1..3) {
                    if (nodes().none { it.isScrollable && it.performAction(action) }) break
                    Thread.sleep(450)
                    ui.waitForIdle(400, 4000)
                    find(label)?.let { return it }
                }
            }
            return null
        }
        fun press(label: String) {
            var node = seek(label) ?: error("Missing control: $label ${describe()}")
            while (!node.isClickable) node = node.parent ?: error("Not clickable: $label ${describe()}")
            check(node.isEnabled && node.performAction(AccessibilityNodeInfo.ACTION_CLICK)) { "Disabled: $label" }
            Thread.sleep(450)
            ui.waitForIdle(550, 6000)
        }
        dashboard()
        fun closeRepeatDialog() {
            if (find("아래로 스크롤") != null && find("앱 열고 시작") != null) press("닫기")
        }
        if (InstrumentationRegistry.getArguments().getString("switchFixture") == "once") {
            closeRepeatDialog()
            if (find("세션 중지") != null) {
                check(seek("com.coredoit.fixture")?.let { "com.coredoit.fixture" in title(it).lines() } == true)
                press("세션 중지")
            }
        }
        if (checkOnly) {
            val deadline = android.os.SystemClock.elapsedRealtime() + 15_000
            while (find("중지됨") == null && find("세션 중지") == null &&
                android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(250)
            check(seek("중지됨") != null) { "Stop the existing session before preflight" }
            press("외부 연결 준비 확인")
            val outcomes = mapOf("승인 페이지 열기" to "setup", "외부 연결 가능" to "enabled",
                "관리자 승인 필요" to "admin", "기기 등록 필요" to "login", "준비 확인 실패" to "error")
            val end = android.os.SystemClock.elapsedRealtime() + 45_000
            while (android.os.SystemClock.elapsedRealtime() < end) {
                val result = outcomes.entries.firstOrNull { find(it.key) != null }
                if (result != null) {
                    inst.sendStatus(0, android.os.Bundle().apply { putString("preflight", result.value) })
                    check(result.value != "error")
                    check(seek("중지됨") != null)
                    return
                }
                Thread.sleep(500)
            }
            error("Preflight did not return a state")
        }
        val readyBy = android.os.SystemClock.elapsedRealtime() + 12_000L
        while (find("접근성 서비스 연결됨") == null && android.os.SystemClock.elapsedRealtime() < readyBy) Thread.sleep(300)
        check(seek("접근성 서비스 연결됨") != null) { "Service disconnected" }
        if (InstrumentationRegistry.getArguments().getString("switchFixture") == "once") {
            check(android.os.Build.MODEL == "Lenovo TB-J606F" && !verifyHttps && !usb)
            val first = "com.coredoit.fixture"
            val second = "$first.other"
            check(seek("중지됨") != null)
            if (seek(first)?.isChecked != true) press(first)
            check(seek(first)?.let { it.isChecked && first in title(it).lines() } == true)
            if (seek("화면 제어 허용")?.isChecked != true) press("화면 제어 허용")
            press("로컬 고급 세션 시작")
            press("기기에서 스크롤 반복 실행")
            press("추가 앱 선택")
            check(seek(second)?.let { second in title(it).lines() } == true)
            press(second)
            check(seek("추가 앱 선택 (1/2)") != null)
            try {
                press("이번 세션 허용")
                press("토큰 보기")
                val key = nodes().map(::title).single { it.matches(Regex("[A-Za-z0-9_-]{22}")) }
                press("토큰 숨기기")
                val client = LoopbackClient { key }
                client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"p11","version":"1"},"capabilities":{}}""")
                client.rpc("notifications/initialized","{}",202)
                val tools = client.rpc("tools/list","{}").getValue("tools").jsonArray
                check(tools.size == 14 && tools.any { it.jsonObject["name"] == JsonPrimitive("android_switch_app") })
                val apps = client.call("list_apps").getValue("apps").jsonArray
                check(apps.map { it.jsonObject.getValue("package").jsonPrimitive.content }.toSet() == setOf(first, second))
                check(client.call("switch_app", """{"package":"unapproved.invalid"}""")["errorCode"] == JsonPrimitive("blocked_app"))
                var previous: JsonElement? = null
                for (pkg in listOf(second, first)) {
                    val result = client.call("switch_app", """{"package":"$pkg"}""")
                    check(result["outcome"] == JsonPrimitive("sent")) { "switch failed: " + result["errorCode"] }
                    ui.waitForIdle(500, 4000)
                    val screen = client.call("screen")
                    check(screen["package"] == JsonPrimitive(pkg))
                    if (previous != null) {
                        val stale = client.call("back", """{"snapshotId":$previous}""")
                        check(stale["errorCode"] == JsonPrimitive("stale_snapshot"))
                    }
                    previous = screen.getValue("snapshotId")
                }
                val initial = client.call("screen")
                val input = initial.getValue("nodes").jsonArray.singleOrNull {
                    JsonPrimitive("type") in it.jsonObject.getValue("actions").jsonArray
                }?.jsonObject ?: error("Missing fixture input")
                val typed = client.call("type", buildJsonObject {
                    put("snapshotId", initial.getValue("snapshotId"))
                    put("nodeId", input.getValue("id"))
                    put("text", "바다")
                }.toString())
                check(typed["outcome"] == JsonPrimitive("sent"))
                ui.waitForIdle(600, 5000)
                val before = client.call("screen").getValue("nodes")
                dashboard()
                press("스크롤 반복 실행")
                val slider = nodes().singleOrNull { it.rangeInfo != null || it.className == "android.widget.SeekBar" }
                    ?: error("Missing repeat slider")
                check(slider.performAction(AccessibilityNodeInfo.ACTION_SCROLL_FORWARD))
                Thread.sleep(450)
                check(find("2회 실행") != null)
                press("앱 열고 시작")
                Thread.sleep(3500)
                val after = client.call("screen")
                check(after["package"] == JsonPrimitive(first) && before != after.getValue("nodes"))
                dashboard()
                check(seek("android_repeat 성공") != null) { "Repeat did not complete" }
            } finally {
                dashboard()
                closeRepeatDialog()
                if (seek("세션 중지") != null) press("세션 중지")
            }
            return
        }
        if (verifyHttps) {
            check(seek("중지됨") != null) { "Session already active" }
            if (seek("com.coredoit.fixture")?.isChecked != true) press("com.coredoit.fixture")
            check(seek("com.coredoit.fixture")?.isChecked == true)
            check(seek("화면 제어 허용")?.isChecked == false)
            press("세션 시작")
            try {
                check(seek("세션 중지") != null)
                if (publicTest) {
                    press("외부 AI 연결")
                    press("읽기 전용으로 공개")
                } else {
                    press("Tailnet 연결")
                    press("이번 세션 연결")
                }
                seek("Tailscale")
                val end = android.os.SystemClock.elapsedRealtime() + 120_000L
                while (android.os.SystemClock.elapsedRealtime() < end) {
                    if (nodes().any { title(it).contains("https://") && title(it).contains(".ts.net/mcp") }) {
                        if (publicTest) {
                            check(find("인터넷 공개") != null)
                            val flag = java.io.File(inst.targetContext.cacheDir, "probe-finished")
                            flag.delete()
                            inst.sendStatus(0, android.os.Bundle().apply { putString("stage", "public-ready") })
                            val limit = android.os.SystemClock.elapsedRealtime() + 90_000L
                            while (!flag.exists() && android.os.SystemClock.elapsedRealtime() < limit)
                                Thread.sleep(500)
                            check(flag.delete()) { "External probe did not finish" }
                        }
                        return
                    }
                    check(find("인증서 오류") == null) { "Certificate validation failed" }
                    check(find("Funnel 권한 없음") == null) { "Funnel policy unavailable" }
                    check(find("연결 오류") == null) { "Private network failed" }
                    check(find("로그인 필요") == null) { "Registration required" }
                    Thread.sleep(1000)
                }
                error("Private HTTPS verification timed out")
            } finally {
                press("세션 중지")
            }
        }
        check(seek("중지됨") != null) { "Session already active" }
        if (usb && InstrumentationRegistry.getArguments().getString("manualApproval") == "once") {
            if (seek("com.coredoit.fixture")?.isChecked != true) press("com.coredoit.fixture")
            val writable = InstrumentationRegistry.getArguments().getString("fixtureControl") == "once"
            if (seek("화면 제어 허용")?.isChecked != writable) press("화면 제어 허용")
            val done = java.io.File(inst.targetContext.cacheDir, "approval.done")
            done.delete()
            try {
                press("세션 시작")
                check(seek("세션 중지") != null)
                inst.sendStatus(0, android.os.Bundle().apply { putString("stage", "approval-ready") })
                val end = android.os.SystemClock.elapsedRealtime() + 70000
                while (!done.exists() && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(250)
            } finally {
                done.delete()
                dashboard()
                if (seek("세션 중지") != null) press("세션 중지")
                if (writable && seek("화면 제어 허용")?.isChecked == true) press("화면 제어 허용")
            }
            return
        }
        for (control in (if (usb) listOf(true) else listOf(false, true))) {
            if (seek("com.coredoit.fixture")?.isChecked != true) press("com.coredoit.fixture")
            if (seek("화면 제어 허용")?.isChecked != control) press("화면 제어 허용")
            try {
                press("세션 시작")
                Thread.sleep(1000)
                press("토큰 보기")
                val temporary = nodes().map(::title).single { it.matches(Regex("[A-Za-z0-9_-]{22}")) }
                press("토큰 숨기기")
                if (usb) {
                    check(seek("com.coredoit.fixture")?.isChecked == true)
                    val dir = inst.targetContext.cacheDir
                    val key = java.io.File(dir, "usb-fixture.key")
                    val done = java.io.File(dir, "usb-fixture.done")
                    done.delete()
                    try {
                        ui.executeShellCommand(
                            "am start -W -f 0x10008000 -n com.coredoit.fixture/.MainActivity"
                        ).let { fd ->
                            android.os.ParcelFileDescriptor.AutoCloseInputStream(fd).use { it.readBytes() }
                        }
                        val deadline = android.os.SystemClock.elapsedRealtime() + 5000
                        while (ui.rootInActiveWindow?.packageName != "com.coredoit.fixture" &&
                            android.os.SystemClock.elapsedRealtime() < deadline) Thread.sleep(150)
                        check(ui.rootInActiveWindow?.packageName == "com.coredoit.fixture")
                        key.writeText(temporary)
                        inst.sendStatus(0, android.os.Bundle().apply { putString("stage","usb-ready") })
                        val end = android.os.SystemClock.elapsedRealtime() + 90000
                        while (!done.exists() && android.os.SystemClock.elapsedRealtime() < end) Thread.sleep(250)
                        check(done.exists())
                    } finally {
                        key.delete()
                        done.delete()
                    }
                    return
                }
                val client = LoopbackClient { temporary }
                if (control) {
                    verifySearch(client, ui)
                    val result = client.call("open_app", """{"package":"com.coredoit.fixture.other"}""")
                    check(result["errorCode"].toString() == "\"blocked_app\"")
                } else {
                    client.rpc("initialize", """{"protocolVersion":"2025-11-25","clientInfo":{"name":"device","version":"1"},"capabilities":{}}""")
                    client.rpc("notifications/initialized","{}",202)
                    val result = client.call("open_app", """{"package":"com.coredoit.fixture"}""")
                    check(result["errorCode"].toString() == "\"read_only\"")
                }
            } finally {
                dashboard()
                if (seek("세션 중지") != null) press("세션 중지")
                if (usb && seek("화면 제어 허용")?.isChecked == true) press("화면 제어 허용")
            }
        }
    }
}
