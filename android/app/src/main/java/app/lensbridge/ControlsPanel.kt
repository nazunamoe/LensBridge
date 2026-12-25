package app.lensbridge

import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.RippleDrawable
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Switch
import android.widget.TextView
import kotlin.math.abs
import kotlin.math.roundToInt

/**
 * 미리보기를 보면서 화이트밸런스·밝기·수동 노출·플래시를 바꾸는 판. 바꾸는 즉시 적용된다.
 * 값은 세션이 가지고 있고, 이 판은 [render]로 받은 값을 보여 주기만 한다 (OBS에서 바꿔도 같이 움직인다).
 */
class ControlsPanel(
    context: Context,
    private val change: ((ImageControls) -> ImageControls) -> Unit,
    close: () -> Unit,
) : ScrollView(context) {

    private var state = StreamSession.ControlState()
    private val wbButtons = mutableListOf<Pair<WhiteBalance, TextView>>()
    private val evBar: Slider
    private val isoBar: Slider
    private val shutterBar: Slider
    private val manualRow: SwitchRow
    private val flashRow: SwitchRow
    private val resetButton: TextView

    init {
        background = GradientDrawable().apply {
            cornerRadius = dp(20).toFloat()
            setColor(0xFA171A20.toInt()) // 뒤의 버튼이 비쳐 글자와 겹치지 않게
            setStroke(maxOf(1, dp(1)), 0x33FFFFFF)
        }
        isClickable = true // 판 위를 눌러도 뒤의 미리보기가 초점을 잡지 않게
        isVerticalScrollBarEnabled = false
        val body = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(6), dp(14), dp(12))
        }
        addView(body, LayoutParams(-1, -2))

        resetButton = button("초기화") { change { ImageControls(iso = it.iso, shutter = it.shutter) } }
        body.addView(LinearLayout(context).apply {
            gravity = Gravity.CENTER_VERTICAL
            addView(label("화면 조정", 17f, bold = true), LinearLayout.LayoutParams(0, -2, 1f))
            addView(resetButton)
            addView(button("닫기", close))
        })

        body.addView(label("화이트밸런스", 13f, SUB))
        body.addView(LinearLayout(context).apply {
            for (wb in WhiteBalance.entries) {
                val b = button(wb.label) { change { it.copy(whiteBalance = wb) } }.apply {
                    setPadding(dp(2), 0, dp(2), 0)
                    setAutoSizeTextTypeUniformWithConfiguration(9, 14, 1, TypedValue.COMPLEX_UNIT_SP)
                }
                wbButtons += wb to b
                addView(b, LinearLayout.LayoutParams(0, dp(44), 1f).apply { marginEnd = dp(4) })
            }
        }, LinearLayout.LayoutParams(-1, -2).apply { topMargin = dp(6); bottomMargin = dp(8) })

        evBar = Slider("밝기") { i ->
            val s = state.support ?: return@Slider
            change { it.copy(ev = evAt(s, i)) }
        }
        body.addView(evBar)

        manualRow = SwitchRow("수동 노출", "셔터 속도와 ISO를 직접 정합니다") { change { it.copy(manual = !it.manual) } }
        body.addView(manualRow)
        shutterBar = Slider("셔터") { i ->
            val list = state.support?.shutters(state.fps) ?: return@Slider
            change { it.copy(shutter = list[i.coerceIn(list.indices)]) }
        }
        body.addView(shutterBar)
        isoBar = Slider("ISO") { i ->
            val list = state.support?.isos() ?: return@Slider
            change { it.copy(iso = list[i.coerceIn(list.indices)]) }
        }
        body.addView(isoBar)

        flashRow = SwitchRow("플래시", "오래 켜면 폰이 뜨거워집니다") { change { it.copy(torch = !it.torch) } }
        body.addView(flashRow)
        render(state)
    }

    fun render(value: StreamSession.ControlState) {
        state = value
        val s = value.support
        val c = value.controls
        val ready = s != null

        resetButton.isEnabled = ready && c.changed
        resetButton.alpha = if (resetButton.isEnabled) 1f else 0.4f
        for ((wb, b) in wbButtons) {
            val on = c.whiteBalance == wb
            b.visibility = if (s == null || wb in s.whiteBalance) View.VISIBLE else View.GONE
            b.isEnabled = ready
            b.isSelected = on
            b.setTextColor(if (on) Color.BLACK else Color.WHITE)
            b.background = pill(if (on) ACCENT else 0x26FFFFFF)
            b.contentDescription = "화이트밸런스 ${wb.label}" + if (on) ", 선택됨" else ""
        }

        val ev = if (s != null && s.hasEv) (c.ev / s.evStep).roundToInt() else 0
        evBar.show(
            count = if (s != null && s.hasEv) ((s.evMax - s.evMin) / s.evStep).roundToInt() + 1 else 1,
            index = if (s != null && s.hasEv) ev - (s.evMin / s.evStep).roundToInt() else 0,
            text = when {
                c.manual -> "수동 노출 중에는 쓰지 않음"
                s != null && !s.hasEv -> "이 렌즈는 지원하지 않음"
                ev == 0 -> "0 EV"
                else -> "%+.1f EV".format(ev * (s?.evStep ?: 0f))
            },
            enabled = s != null && s.hasEv && !c.manual,
        )

        manualRow.show(c.manual, s?.manual == true, if (s != null && !s.manual) "이 렌즈는 지원하지 않습니다" else null)
        val bars = if (c.manual && s != null) View.VISIBLE else View.GONE
        shutterBar.visibility = bars
        isoBar.visibility = bars
        if (s != null && c.manual) {
            val shutters = s.shutters(value.fps)
            shutterBar.show(shutters.size, nearest(shutters, c.shutter), "1/${c.shutter}초", true)
            val isos = s.isos()
            isoBar.show(isos.size, nearest(isos, c.iso), "${c.iso}", true)
        }
        flashRow.show(c.torch, s?.flash == true, if (s != null && !s.flash) "이 렌즈는 플래시가 없습니다" else null)
    }

    private fun evAt(s: ControlSupport, index: Int) =
        ((s.evMin / s.evStep).roundToInt() + index) * s.evStep

    private fun nearest(list: List<Int>, value: Int) =
        list.indices.minByOrNull { abs(list[it] - value) } ?: 0

    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()

    private fun label(value: String, size: Float, color: Int = Color.WHITE, bold: Boolean = false) = TextView(context).apply {
        text = value
        textSize = size
        setTextColor(color)
        if (bold) setTypeface(Typeface.DEFAULT, Typeface.BOLD)
    }

    private fun pill(color: Int): RippleDrawable {
        fun shape(c: Int) = GradientDrawable().apply { cornerRadius = dp(12).toFloat(); setColor(c) }
        return RippleDrawable(ColorStateList.valueOf(0x40FFFFFF), shape(color), shape(Color.WHITE))
    }

    private fun button(value: String, run: () -> Unit) = label(value, 14f, bold = true).apply {
        gravity = Gravity.CENTER
        maxLines = 1
        minHeight = dp(44)
        minWidth = dp(44)
        setPadding(dp(12), 0, dp(12), 0)
        background = pill(Color.TRANSPARENT)
        setOnClickListener { run() }
    }

    /** 이름, 지금 값, 슬라이더. */
    private inner class Slider(private val name: String, moved: (Int) -> Unit) : LinearLayout(context) {
        private val value = label("", 14f, bold = true)
        private val bar = SeekBar(context).apply {
            thumbTintList = ColorStateList.valueOf(ACCENT)
            progressTintList = ColorStateList.valueOf(ACCENT)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(b: SeekBar) = Unit
                override fun onStopTrackingTouch(b: SeekBar) = render(state) // 미뤄 둔 실제 값으로 맞춘다
                override fun onProgressChanged(b: SeekBar, progress: Int, fromUser: Boolean) {
                    if (fromUser) moved(progress)
                }
            })
        }

        init {
            orientation = VERTICAL
            addView(LinearLayout(context).apply {
                addView(label(name, 13f, SUB), LayoutParams(0, -2, 1f))
                addView(value)
            })
            addView(bar, LayoutParams(-1, dp(40)))
        }

        fun show(count: Int, index: Int, text: String, enabled: Boolean) {
            value.text = text
            bar.isEnabled = enabled
            alpha = if (enabled) 1f else 0.5f
            if (bar.max != count - 1) bar.max = (count - 1).coerceAtLeast(1)
            if (!bar.isPressed) bar.progress = index
            bar.contentDescription = "$name $text"
        }
    }

    /** 줄 어디를 눌러도 켜고 꺼진다. */
    private inner class SwitchRow(private val name: String, private val hint: String, toggle: () -> Unit) : LinearLayout(context) {
        private val sub = label(hint, 12f, SUB)
        private val switch = Switch(context).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            val states = arrayOf(intArrayOf(android.R.attr.state_checked), intArrayOf())
            thumbTintList = ColorStateList(states, intArrayOf(ACCENT, 0xFFB9BEC7.toInt()))
            trackTintList = ColorStateList(states, intArrayOf(0x80FFD548.toInt(), 0x59FFFFFF))
        }

        init {
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            background = pill(Color.TRANSPARENT)
            addView(LinearLayout(context).apply {
                orientation = VERTICAL
                addView(label(name, 15f, bold = true))
                addView(sub)
            }, LayoutParams(0, -2, 1f))
            addView(switch)
            setOnClickListener { toggle() }
        }

        fun show(on: Boolean, enabled: Boolean, why: String?) {
            switch.isChecked = on
            isEnabled = enabled
            alpha = if (enabled) 1f else 0.5f
            sub.text = why ?: hint
            contentDescription = "$name, ${if (on) "켜짐" else "꺼짐"}. ${sub.text}"
        }
    }

    companion object {
        private const val ACCENT = 0xFFFFD548.toInt()
        private const val SUB = 0xFFB4BAC5.toInt()
    }
}
