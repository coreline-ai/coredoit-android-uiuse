package com.coredoit.fixture

import android.app.Activity
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.text.InputType
import android.text.TextWatcher
import android.text.Editable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.view.WindowInsets
import android.view.inputmethod.EditorInfo
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.window.OnBackInvokedDispatcher

class MainActivity : Activity() {
    private val canvas = 0xff0d0f12.toInt()
    private val surface = 0xff191c22.toInt()
    private val ink = 0xfff7f7f4.toInt()
    private val accent = 0xffffd400.toInt()
    private val muted = 0xffacb3c2.toInt()
    private var reversed = false
    private var detail = false

    // Counts taps and long presses apart, so either way of sending one leaves visible proof.
    private class PressItem(val name: String, val viewId: Int) {
        var short = 0
        var long = 0
        val summary get() = "$name · 짧게 $short · 길게 $long"
    }
    private val pressItems = listOf(PressItem("누르기 가", R.id.press_a), PressItem("누르기 나", R.id.press_b))
    private var lastPress = NO_PRESS

    private companion object { const val NO_PRESS = "마지막 누름: 없음" }

    private data class Entry(val label: String, val code: String)
    private val entries = List(32) { index ->
        when (index) {
            13 -> Entry("바다 연구소 · 부산", "BUSAN-02")
            1 -> Entry("바다 연구소 · 서울", "SEOUL-01")
            30 -> Entry("바다 연구소 · 제주", "JEJU-03")
            else -> Entry("바다 관측소 · 제${index + 1}지점", "STATION-${index + 1}")
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        reversed = savedInstanceState?.getBoolean("reversed") ?: false
        savedInstanceState?.getIntArray("presses")?.let { counts ->
            pressItems.forEachIndexed { index, item ->
                item.short = counts[index * 2]
                item.long = counts[index * 2 + 1]
            }
        }
        lastPress = savedInstanceState?.getString("lastPress") ?: NO_PRESS
        if (Build.VERSION.SDK_INT >= 33) {
            onBackInvokedDispatcher.registerOnBackInvokedCallback(
                OnBackInvokedDispatcher.PRIORITY_DEFAULT
            ) { goBack() }
        }
        showSearch()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        outState.putBoolean("reversed", reversed)
        outState.putIntArray("presses", pressItems.flatMap { listOf(it.short, it.long) }.toIntArray())
        outState.putString("lastPress", lastPress)
        super.onSaveInstanceState(outState)
    }

    @Deprecated("For API 29–32")
    override fun onBackPressed() = goBack()

    private fun goBack() {
        if (detail) showSearch() else finish()
    }

    private fun dp(value: Int) = (value * resources.displayMetrics.density).toInt()

    private fun plate(color: Int) = GradientDrawable().apply {
        cornerRadius = dp(12).toFloat()
        setColor(color)
    }

    private fun column() = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
    }

    private fun LinearLayout.row(view: View) {
        addView(view, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT).apply {
            bottomMargin = dp(10)
        })
    }

    private fun label(value: String, size: Float, color: Int = ink) = TextView(this).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (size >= 20) setTypeface(typeface, Typeface.BOLD)
    }

    private fun button(viewId: Int, value: String, action: () -> Unit) = Button(this).apply {
        id = viewId
        text = value
        background = plate(accent)
        setTextColor(canvas)
        setOnClickListener { action() }
    }

    private fun page(content: LinearLayout) = ScrollView(this).apply {
        id = R.id.result_scroll
        setBackgroundColor(canvas)
        if (Build.VERSION.SDK_INT < 30) {
            // Android 10 uses the system-fitted content area.
            setPadding(dp(18), dp(20), dp(18), dp(20))
        } else setOnApplyWindowInsetsListener { _, insets ->
            val bars = insets.getInsets(WindowInsets.Type.systemBars() or
                WindowInsets.Type.displayCutout() or WindowInsets.Type.ime())
            setPadding(dp(18) + bars.left, dp(20) + bars.top,
                dp(18) + bars.right, dp(20) + bars.bottom)
            insets
        }
        addView(content)
    }

    private fun field(viewId: Int, title: String, password: Boolean) = EditText(this).apply {
        id = viewId
        hint = title
        setSingleLine()
        inputType = InputType.TYPE_CLASS_TEXT or if (password)
            InputType.TYPE_TEXT_VARIATION_PASSWORD else InputType.TYPE_TEXT_FLAG_NO_SUGGESTIONS
        imeOptions = EditorInfo.IME_ACTION_DONE
        setTextColor(ink)
        setHintTextColor(muted)
        setPadding(dp(14), dp(14), dp(14), dp(14))
        background = plate(surface)
        isSaveEnabled = false
        importantForAutofill = View.IMPORTANT_FOR_AUTOFILL_NO
    }

    /**
     * Its own page: an image is refused while a password field is on screen. The items are side by
     * side, so a floating or split keyboard can cover one and leave the other.
     */
    private fun showPress() {
        detail = true
        val last = label(lastPress, 20f).apply { id = R.id.press_result }
        val items = LinearLayout(this)
        for (item in pressItems) items.addView(label(item.summary, 17f).apply {
            id = item.viewId
            background = plate(surface)
            gravity = Gravity.CENTER
            minHeight = dp(96)
            isFocusable = true
            fun record(result: String) {
                text = item.summary
                lastPress = "마지막 누름: ${item.name} · $result"
                last.text = lastPress
            }
            setOnClickListener { record("짧게 ${++item.short}회") }
            setOnLongClickListener {
                record("길게 ${++item.long}회")
                true
            }
        }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f).apply { marginEnd = dp(10) })
        val content = column()
        content.row(label("COREDOIT   /   FIXTURE", 13f, accent))
        content.row(last)
        content.row(items)
        content.row(field(R.id.press_input, "키보드 열기", false))
        content.row(button(R.id.press_done, "검색 화면으로") { showSearch() })
        setContentView(page(content))
    }

    private fun showSearch() {
        detail = false
        val content = column()
        val scroll = page(content)
        val search = field(R.id.search_query, "검색어 입력", false)
        val status = label("", 16f)
        status.id = R.id.result_status
        val order = label("", 14f, muted)
        val results = column()

        fun render() {
            results.removeAllViews()
            val query = search.text.toString().trim()
            order.text = if (reversed) "역순" else "기본 순서"
            val ordered = if (reversed) entries.asReversed() else entries
            val matches = ordered.filter { query.isNotEmpty() && it.label.contains(query) }
            status.text = when {
                query.isEmpty() -> "‘바다’를 입력해 검색하세요."
                matches.isEmpty() -> "일치하는 항목이 없습니다."
                else -> "검색 결과"
            }
            // Only before a search: the result list keeps its place and its order.
            if (query.isEmpty()) results.row(button(R.id.open_press, "누르기·키보드 시험") { showPress() })
            for (entry in matches) {
                results.row(label(entry.label, 17f).apply {
                    if (entry.code == "BUSAN-02") id = R.id.busan_row
                    background = plate(surface)
                    gravity = Gravity.CENTER_VERTICAL
                    setPadding(dp(16), dp(18), dp(16), dp(18))
                    isFocusable = true
                    setOnClickListener { showDetail(entry) }
                })
            }
            scroll.scrollTo(0, 0)
        }

        content.row(label("COREDOIT   /   FIXTURE", 13f, accent))
        content.row(label("관측 지점 검색", 24f))
        content.row(search)
        content.row(field(R.id.test_password, "비밀번호 테스트 전용", true))
        content.row(button(R.id.toggle_order, "정렬 전환") {
            reversed = !reversed
            render()
        })
        content.row(order)
        content.row(status)
        content.row(results)
        search.addTextChangedListener(object : TextWatcher {
            override fun afterTextChanged(s: Editable?) = render()
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
        })
        render()
        setContentView(scroll)
    }

    private fun showDetail(entry: Entry) {
        detail = true
        if (Build.VERSION.SDK_INT >= 30) {
            window.insetsController?.hide(WindowInsets.Type.ime())
        } else {
            getSystemService(android.view.inputmethod.InputMethodManager::class.java)
                ?.hideSoftInputFromWindow(window.decorView.windowToken, 0)
        }
        val content = column()
        content.row(label("COREDOIT   /   FIXTURE", 13f, accent))
        content.row(label(entry.label, 24f))
        content.row(label(entry.code, 20f).apply { id = R.id.detail_code })
        content.row(button(R.id.reset_search, "다시 검색") { showSearch() }.apply {
            setOnLongClickListener {
                text = "길게 누름 확인"
                true
            }
        })
        setContentView(page(content))
    }
}
