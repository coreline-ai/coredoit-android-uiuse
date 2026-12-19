package com.coredoit.coredoit_android_use

import com.coredoit.coredoit_android_use.engine.contract.*
import com.coredoit.coredoit_android_use.engine.ActionConsent
import com.coredoit.coredoit_android_use.advanced.Line
import com.coredoit.coredoit_android_use.advanced.Proposal
import android.content.Intent
import android.view.WindowManager
import com.coredoit.coredoit_android_use.access.KeepPasteScope

internal object Lab {
    fun proposal(context: android.content.Context, goal: String, snapshot: Snapshot,
                 lines: List<Line>, valid: () -> Boolean): Proposal =
        com.coredoit.coredoit_android_use.localai.DeviceExperiment.propose(context, goal, snapshot, lines, valid)

    val restricted = BuildConfig.DEBUG && BuildConfig.P11_FIXTURE_PRIVATE
    val usb = BuildConfig.DEBUG && BuildConfig.P11_FIXTURE_USB
    const val target = "com.coredoit.fixture"
    const val prepare = "prepare_fixture"
    const val finish = "finish_fixture_read"
    const val extended = "p11_window_45"
    const val mode = "--dual-oauth"
    val group = PrivateWorkflow.apps
    val groupLabel = PrivateWorkflow.label
    val policy = if (restricted) ::restrictSearch else null
    fun present(item: ActionConsent.Request, valid: () -> Boolean, decide: (Boolean) -> Unit) =
        FixtureActionPrompt.show(item, valid, decide)
}

    internal fun MainActivity.preparePrivate() {
        if (!BuildConfig.DEBUG || !BuildConfig.P11_FIXTURE_PRIVATE) return
        val workflow = intent?.action == "com.coredoit.PREPARE_PRIVATE_WORKFLOW"
        val paste = if (intent?.action == "com.coredoit.PREPARE_PRIVATE_KEEP_PASTE") {
            val spec = intent?.getStringExtra("testLines")
            intent?.removeExtra("testLines")
            KeepPasteScope.parse(spec) ?: return
        } else null
        val packages = when (intent?.action) {
            "com.coredoit.PREPARE_PRIVATE_CALCULATOR" -> setOf("com.google.android.calculator",
                "com.android.calculator2", "com.lenovo.calculator", "com.zui.calculator", "com.android.calculator")
            "com.coredoit.PREPARE_PRIVATE_WORKFLOW" -> setOf(PrivateWorkflow.apps.first())
            "com.coredoit.PREPARE_PRIVATE_CLOCK" -> setOf("com.google.android.deskclock")
            "com.coredoit.PREPARE_PRIVATE_FILES" -> setOf("com.google.android.apps.nbu.files")
            "com.coredoit.PREPARE_PRIVATE_CALENDAR" -> setOf("com.google.android.calendar")
            "com.coredoit.PREPARE_PRIVATE_KEEP", "com.coredoit.PREPARE_PRIVATE_KEEP_PASTE" -> setOf(KeepPasteScope.PACKAGE)
            else -> emptySet()
        }
        if (packages.isNotEmpty()) {
            intent.action = Intent.ACTION_MAIN
            val expected = runtime.privatePreparation() ?: return
            runtime.listApps { result ->
                if (!hasWindowFocus() || isFinishing || isDestroyed || privatePrompt != null ||
                    runtime.privatePreparation() != expected) return@listApps
                val target = result.getOrNull()?.singleOrNull {
                    !it.fixed && !it.protectedApp && it.packageName in packages
                }
                if (target == null) {
                    android.widget.Toast.makeText(this, "대상 앱을 직접 선택하세요.",
                        android.widget.Toast.LENGTH_LONG).show()
                    return@listApps
                }
                if (workflow && !PrivateWorkflow.apps.all { name ->
                        result.getOrNull()?.any { it.packageName == name && !it.fixed && !it.protectedApp } == true
                    }) {
                    android.widget.Toast.makeText(this, "4개 대상 앱 설치 및 보호 상태 확인", android.widget.Toast.LENGTH_LONG).show()
                    return@listApps
                }
                val previous = expected.second?.let { "기존 대기 및 접근 권한 종료: $it\n\n" }.orEmpty()
                val warning = if (workflow) "\n\n전환 허용: " + PrivateWorkflow.label else paste?.let {
                    "\n\n시험 메모: ${it.title}\n${it.items.joinToString(" / ")}\n빈 항목에 붙여넣을 때마다 클립보드를 덮어씁니다. 키보드 기록에 남을 수 있습니다."
                }.orEmpty()
                val box = android.app.AlertDialog.Builder(this)
                    .setTitle(if (workflow) "4개 앱 전환 · 사설망 실증" else "${target.label} 무선 연결 대기")
                    .setMessage("${previous}대상: ${target.packageName}\n\n사설망에서 ${if (workflow) 10 else 30}분 동안 요청을 받습니다. 번호 승인 후 최대 10분 동안 이 앱만 읽고 제어할 수 있습니다. 클릭·입력은 실제 변경을 일으킬 수 있습니다. 화면을 끄거나 중지하면 대기도 끝납니다.$warning\n\n다음 단계: 이 화면에서 컴퓨터와 번호를 비교해 승인하세요.")
                    .setNegativeButton("취소", null)
                    .setPositiveButton(if (previous.isEmpty()) "무선 대기 시작" else "기존 대기 종료 및 전환") { _, _ ->
                        if (UsbApprovalProvider.foreground !== this ||
                            privatePrompt?.window?.decorView?.hasWindowFocus() != true) return@setPositiveButton
                        runtime.prepareApprovedApp(this, expected, target.packageName, paste, workflow) {
                            android.widget.Toast.makeText(this, if (it.isFailure)
                                "무선 대기 시작 실패 · 잠금 및 접근성 확인" else
                                "${target.label} 연결 준비 중 · 번호 확인 전에는 접근할 수 없습니다",
                                android.widget.Toast.LENGTH_LONG).show()
                        }
                    }.create()
                privatePrompt = box
                box.setOnDismissListener { if (privatePrompt === box) privatePrompt = null }
                box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
                box.show()
                box.getButton(android.app.AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
            }
            return
        }
        val search = intent?.action == "com.coredoit.PREPARE_PUBLIC_FIXTURE_SEARCH"
        val publicFixture = search || intent?.action == "com.coredoit.PREPARE_PUBLIC_FIXTURE"
        if (!publicFixture && intent?.action != "com.coredoit.PREPARE_PRIVATE_FIXTURE") return
        intent.action = Intent.ACTION_MAIN
        if (privatePrompt != null || isFinishing || isDestroyed) return
        val idle = runtime.idleEpoch() ?: return
        if (runtime.status(false).networkState != "idle") return
        val box = android.app.AlertDialog.Builder(this)
            .setTitle(if (search) "Fixture 검색 요청을 허용할까요?"
                else if (publicFixture) "Fixture 읽기 전용 연결을 공개할까요?" else "Fixture 사설망 제어를 시작할까요?")
            .setMessage(if (search)
                "최대 10분간 인터넷과 같은 Tailnet에 OAuth 및 MCP 주소를 공개합니다. ChatGPT가 Fixture 화면 읽기 및 검색창 입력·클릭, 부산 결과와 다시 검색 클릭을 요청할 수 있습니다. 각 동작을 기기에서 직접 승인해야 합니다. 화면을 끄면 종료됩니다."
                else if (publicFixture)
                "최대 10분간 인터넷과 같은 Tailnet에 OAuth 및 MCP 주소가 공개됩니다. 페어링 코드 입력과 기기 승인 후 ChatGPT가 Coredoit Fixture 화면만 읽을 수 있습니다. 입력·클릭은 허용하지 않습니다. 화면을 끄면 종료됩니다."
                else "Coredoit Fixture (com.coredoit.fixture)만 · 최대 10분\n\n같은 Tailnet에서 페어링을 승인한 컴퓨터가 화면을 읽고 입력·클릭할 수 있습니다. 필요하면 이 기기에서 Tailscale 등록 페이지가 열립니다. 인터넷 공개는 하지 않습니다. 직접 요청한 경우에만 승인하세요.")
            .setNegativeButton("취소", null)
            .setPositiveButton(if (search) "건별 승인 공개 및 코드 표시"
                else if (publicFixture) "읽기 전용 공개 및 코드 표시" else "Fixture 제어 및 Tailnet 연결") { _, _ ->
                if (UsbApprovalProvider.foreground !== this ||
                    privatePrompt?.window?.decorView?.hasWindowFocus() != true) return@setPositiveButton
                runtime.start("com.coredoit.fixture", !publicFixture, { result ->
                    if (result.isFailure) {
                        android.widget.Toast.makeText(this, "세션 시작 실패 · 접근성 및 잠금 상태 확인",
                            android.widget.Toast.LENGTH_LONG).show()
                        return@start
                    }
                    val id = idle + 1
                    if (UsbApprovalProvider.foreground !== this || runtime.preparedGrant(id, !publicFixture) == null) {
                        runtime.stopIfCurrent(id)
                        return@start
                    }
                    runtime.connectNetwork({ result ->
                        if (result.isFailure) runtime.stopIfCurrent(id)
                        else if (!publicFixture) openFixtureRegistration(id, 60)
                        else if (UsbApprovalProvider.foreground === this && privatePrompt == null) {
                            val prompt = FixtureOAuthPrompt(this, runtime, id, search)
                            privatePrompt = prompt.box
                            prompt.show { if (privatePrompt === prompt.box) privatePrompt = null }
                        } else runtime.stopIfCurrent(id)
                    }, publicFixture, id, search)
                }, idle = idle)
            }.create()
        privatePrompt = box
        box.setOnDismissListener { if (privatePrompt === box) privatePrompt = null }
        box.window?.addFlags(WindowManager.LayoutParams.FLAG_SECURE)
        box.show()
        if (publicFixture) box.markFixtureWindow(FixtureWindow.CONSENT)
        box.getButton(android.app.AlertDialog.BUTTON_POSITIVE).filterTouchesWhenObscured = true
    }
    // One foreground launch after explicit private Fixture consent. Never answer a prompt.
    private fun MainActivity.openFixtureRegistration(id: Long, remaining: Int) {
        if (isFinishing || isDestroyed || UsbApprovalProvider.foreground !== this ||
            !hasWindowFocus() || runtime.preparedGrant(id, true) == null) return
        when (runtime.status(false).networkState) {
            "starting" -> if (remaining > 0) window.decorView.postDelayed({
                openFixtureRegistration(id, remaining - 1)
            }, 500)
            "login" -> runCatching { openNetworkLogin() }.onFailure {
                android.widget.Toast.makeText(this, "관리 화면에서 브라우저 로그인을 열어 주세요.",
                    android.widget.Toast.LENGTH_LONG).show()
            }
        }
    }
