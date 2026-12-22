package app.lensbridge

import android.app.Activity
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.os.Build
import android.view.Gravity
import android.view.View
import android.view.WindowInsets
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.Switch
import android.widget.TextView
import kotlin.math.roundToInt

/**
 * 설정·기능 보기 화면의 부품: 제목 줄, 카드, 스위치 줄, 한 번에 고르는 버튼 묶음, 설명이 붙은 선택 목록.
 * 값이 바뀌면 화면을 새로 만들지 않고 [refresh]로 각 부품이 스스로 다시 그린다 (스크롤·포커스 유지).
 */
class PanelUi(private val activity: Activity) {
    private val refreshers = mutableListOf<() -> Unit>()
    private val content = LinearLayout(activity).apply { orientation = LinearLayout.VERTICAL }

    fun refresh() = refreshers.forEach { it() }

    fun clear() {
        refreshers.clear()
        content.removeAllViews()
    }

    fun dp(n: Int) = (n * activity.resources.displayMetrics.density).roundToInt()

    fun install(title: String, action: Pair<String, () -> Unit>? = null) {
        val back = text("‹", 30f, TEXT).apply {
            gravity = Gravity.CENTER
            contentDescription = "뒤로"
            background = ripple(Color.TRANSPARENT, 24)
            setOnClickListener { activity.finish() }
        }
        val header = LinearLayout(activity).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(back, LinearLayout.LayoutParams(dp(48), dp(48)))
            addView(text(title, 22f, TEXT, bold = true).apply { setPadding(dp(4), 0, 0, 0) },
                LinearLayout.LayoutParams(0, -2, 1f))
            if (action != null) addView(text(action.first, 15f, ACCENT, bold = true).apply {
                gravity = Gravity.CENTER
                minHeight = dp(48)
                setPadding(dp(16), 0, dp(16), 0)
                background = ripple(Color.TRANSPARENT, 24)
                setOnClickListener { action.second() }
            })
        }
        content.setPadding(dp(16), 0, dp(16), dp(32))
        val scroll = ScrollView(activity).apply {
            isFillViewport = true
            clipToPadding = false
            addView(content, FrameLayout.LayoutParams(-1, -2))
        }
        val column = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(header.apply { setPadding(dp(8), dp(8), dp(8), dp(4)) })
            addView(scroll, LinearLayout.LayoutParams(-1, 0, 1f))
        }
        val root = FrameLayout(activity).apply {
            setBackgroundColor(BACKGROUND)
            addView(column, FrameLayout.LayoutParams(-1, -1, Gravity.CENTER_HORIZONTAL))
            setOnApplyWindowInsetsListener { v, insets ->
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    val i = insets.getInsets(WindowInsets.Type.systemBars() or WindowInsets.Type.displayCutout())
                    v.setPadding(i.left, i.top, i.right, i.bottom)
                } else {
                    @Suppress("DEPRECATION")
                    v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                        insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                }
                insets
            }
            // 가로·태블릿에서는 줄이 너무 길어지지 않게 가운데 640dp만 쓴다
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val room = width - paddingLeft - paddingRight
                val want = if (room > dp(640)) dp(640) else FrameLayout.LayoutParams.MATCH_PARENT
                val lp = column.layoutParams as FrameLayout.LayoutParams
                if (lp.width != want) column.post {
                    lp.width = want
                    column.layoutParams = lp
                }
            }
        }
        activity.setContentView(root)
    }

    fun text(value: String, size: Float, color: Int, bold: Boolean = false) = TextView(activity).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun box(color: Int, radius: Int, stroke: Int = Color.TRANSPARENT) = GradientDrawable().apply {
        cornerRadius = dp(radius).toFloat()
        setColor(color)
        if (stroke != Color.TRANSPARENT) setStroke(dp(1).coerceAtLeast(1), stroke)
    }

    private fun ripple(color: Int, radius: Int) =
        RippleDrawable(ColorStateList.valueOf(0x33FFFFFF), box(color, radius), box(Color.WHITE, radius))

    /** 제목이 붙은 카드. */
    fun card(title: String, build: Card.() -> Unit) {
        content.addView(text(title, 14f, ACCENT, bold = true).apply {
            setPadding(dp(4), dp(22), dp(4), dp(8))
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) isAccessibilityHeading = true
        })
        val body = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            background = box(CARD, 18)
            clipToOutline = true
        }
        content.addView(body, LinearLayout.LayoutParams(-1, -2))
        Card(body).build()
    }

    inner class Card(private val body: LinearLayout) {

        private fun divider() {
            if (body.childCount == 0) return
            body.addView(View(activity).apply { setBackgroundColor(LINE) },
                LinearLayout.LayoutParams(-1, maxOf(1, dp(1) / 2)).apply { marginStart = dp(16); marginEnd = dp(16) })
        }

        private fun labels(title: String, hint: String?) = LinearLayout(activity).apply {
            orientation = LinearLayout.VERTICAL
            addView(text(title, 16f, TEXT))
            if (hint != null) addView(text(hint, 13f, SUB).apply {
                setPadding(0, dp(3), 0, 0)
                setLineSpacing(0f, 1.1f)
            })
        }

        /** 켜고 끄기. 줄 어디를 눌러도 된다. */
        fun toggle(title: String, hint: String?, get: () -> Boolean, set: (Boolean) -> Unit) {
            divider()
            val switch = Switch(activity).apply {
                isClickable = false
                isFocusable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
                val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
                thumbTintList = ColorStateList(states, intArrayOf(ACCENT, 0xFFB9BEC7.toInt()))
                trackTintList = ColorStateList(states, intArrayOf(0x80FFD548.toInt(), 0x59FFFFFF))
            }
            val row = LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(16), dp(12), dp(12), dp(12))
                background = ripple(Color.TRANSPARENT, 0)
                addView(labels(title, hint), LinearLayout.LayoutParams(0, -2, 1f))
                addView(switch, LinearLayout.LayoutParams(-2, -2).apply { marginStart = dp(12) })
                setOnClickListener {
                    set(!get())
                    refresh()
                }
            }
            body.addView(row)
            refreshers += {
                switch.isChecked = get()
                row.contentDescription = "$title, ${if (get()) "켜짐" else "꺼짐"}" + (hint?.let { ". $it" } ?: "")
            }
        }

        /** 짧은 값 몇 개 중 하나: 버튼을 나란히 놓아 한 번 눌러 바꾼다. */
        fun <T> segments(title: String, hint: String?, options: List<Pair<T, String>>, get: () -> T,
                         enabled: () -> Boolean = { true }, set: (T) -> Unit) {
            divider()
            val buttons = options.map { (value, label) ->
                value to text(label, 14f, TEXT, bold = true).apply {
                    gravity = Gravity.CENTER
                    maxLines = 1
                    minHeight = dp(44)
                    setPadding(dp(2), 0, dp(2), 0)
                    setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, android.util.TypedValue.COMPLEX_UNIT_SP)
                    setOnClickListener {
                        set(value)
                        refresh()
                    }
                }
            }
            val bar = LinearLayout(activity).apply {
                background = box(0xFF111318.toInt(), 14)
                setPadding(dp(3), dp(3), dp(3), dp(3))
                for ((_, b) in buttons) addView(b, LinearLayout.LayoutParams(0, dp(44), 1f))
            }
            body.addView(LinearLayout(activity).apply {
                orientation = LinearLayout.VERTICAL
                setPadding(dp(16), dp(14), dp(16), dp(16))
                addView(labels(title, hint))
                addView(bar, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(12) })
            })
            refreshers += {
                val on = enabled()
                bar.alpha = if (on) 1f else 0.4f
                for ((value, b) in buttons) {
                    val selected = get() == value
                    b.isEnabled = on
                    b.isSelected = selected
                    b.setTextColor(if (selected) Color.BLACK else TEXT)
                    b.background = ripple(if (selected) ACCENT else Color.TRANSPARENT, 11)
                    b.contentDescription = "$title ${b.text}" + if (selected) ", 선택됨" else ""
                }
            }
        }

        /** 설명이 필요한 선택지: 한 줄에 하나씩. [blocked]가 이유를 주면 그 이유를 보여 주고 고를 수 없게 한다. */
        fun <T> choices(title: String, hint: String?, options: List<Triple<T, String, String>>, get: () -> T,
                        blocked: (T) -> String?, set: (T) -> Unit) {
            divider()
            body.addView(labels(title, hint).apply { setPadding(dp(16), dp(14), dp(16), dp(4)) })
            for ((value, label, description) in options) {
                val mark = text("", 13f, Color.BLACK, bold = true).apply {
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                    setTextSize(android.util.TypedValue.COMPLEX_UNIT_DIP, 13f) // 글자 크기 설정이 커도 동그라미 안에 들어가게
                }
                val sub = text(description, 13f, SUB)
                val row = LinearLayout(activity).apply {
                    gravity = Gravity.CENTER_VERTICAL
                    minimumHeight = dp(56)
                    setPadding(dp(16), dp(8), dp(16), dp(8))
                    background = ripple(Color.TRANSPARENT, 0)
                    addView(mark, LinearLayout.LayoutParams(dp(22), dp(22)))
                    addView(LinearLayout(activity).apply {
                        orientation = LinearLayout.VERTICAL
                        addView(text(label, 15f, TEXT, bold = true))
                        addView(sub)
                    }, LinearLayout.LayoutParams(0, -2, 1f).apply { marginStart = dp(14) })
                    setOnClickListener {
                        set(value)
                        refresh()
                    }
                }
                body.addView(row)
                refreshers += {
                    val selected = get() == value
                    val why = blocked(value)
                    row.isEnabled = why == null || selected
                    row.alpha = if (row.isEnabled) 1f else 0.45f
                    sub.text = why ?: description
                    mark.text = if (selected) "✓" else ""
                    mark.background = if (selected) box(ACCENT, 11) else box(Color.TRANSPARENT, 11, 0xFF6B717C.toInt())
                    row.contentDescription = "$label, ${sub.text}" + if (selected) ", 선택됨" else ""
                }
            }
            body.addView(View(activity), LinearLayout.LayoutParams(-1, dp(8)))
        }

        /** 누르면 다른 화면을 열거나 동작을 하는 줄. */
        fun action(title: String, hint: String?, color: Int = TEXT, chevron: Boolean = true, run: () -> Unit) {
            divider()
            body.addView(LinearLayout(activity).apply {
                gravity = Gravity.CENTER_VERTICAL
                minimumHeight = dp(60)
                setPadding(dp(16), dp(12), dp(16), dp(12))
                background = ripple(Color.TRANSPARENT, 0)
                val l = labels(title, hint)
                (l.getChildAt(0) as TextView).setTextColor(color)
                addView(l, LinearLayout.LayoutParams(0, -2, 1f))
                if (chevron) addView(text("›", 22f, SUB))
                setOnClickListener { run() }
            })
        }

        /** 이름 : 값. */
        fun info(name: String, value: () -> String, highlight: () -> Boolean = { false }) {
            divider()
            val v = text("", 14f, TEXT).apply {
                gravity = Gravity.END
                setLineSpacing(0f, 1.1f)
            }
            body.addView(LinearLayout(activity).apply {
                setPadding(dp(16), dp(11), dp(16), dp(11))
                addView(text(name, 14f, SUB), LinearLayout.LayoutParams(0, -2, 1f))
                addView(v, LinearLayout.LayoutParams(0, -2, 1.6f).apply { marginStart = dp(12) })
            })
            refreshers += {
                v.text = value()
                v.setTextColor(if (highlight()) WARN else TEXT)
            }
        }
    }

    companion object {
        const val BACKGROUND = 0xFF0F1115.toInt()
        const val CARD = 0xFF1B1E25.toInt()
        const val LINE = 0x1FFFFFFF
        const val TEXT = 0xFFF2F4F7.toInt()
        const val SUB = 0xFFA3AAB6.toInt()
        const val ACCENT = 0xFFFFD548.toInt()
        const val WARN = 0xFFFF9855.toInt()
        const val DANGER = 0xFFFF7A72.toInt()
    }
}
