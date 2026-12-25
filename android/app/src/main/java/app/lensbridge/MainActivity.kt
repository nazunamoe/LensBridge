package app.lensbridge

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.ColorStateList
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.graphics.drawable.LayerDrawable
import android.graphics.drawable.StateListDrawable
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.ViewOutlineProvider
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/**
 * 카메라 미리보기와 송출 설정 오버레이.
 * PC 플러그인은 `am start -a app.lensbridge.START` 로 이 화면을 띄워 서비스를 자동 시작한다.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var statusView: TextView
    private lateinit var toggleButton: TextView
    private lateinit var root: FrameLayout
    private lateinit var resolution: TextView
    private lateinit var rate: TextView
    private lateinit var quality: TextView
    private val stops = mutableListOf<Pair<Float, TextView>>()
    private val accent = Color.rgb(255, 213, 72)
    private var preview: Surface? = null
    private lateinit var previewView: SurfaceView
    private lateinit var previewOffCover: TextView
    private lateinit var lensButton: TextView
    private lateinit var lensInfo: TextView
    private lateinit var zoomBar: SeekBar
    private var blackout: View? = null
    private lateinit var infoView: TextView
    private var resumed = false
    private val autoBlackout = Runnable { showBlackout() }
    private lateinit var aeAfButton: TextView
    private lateinit var adjustButton: TextView
    private lateinit var controlsPanel: ControlsPanel
    private lateinit var focusRing: TextView
    private val hideRing = Runnable { if (!focusLocked) focusRing.visibility = View.GONE }
    private var focusLocked = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()
        applySystemBars()

        scope.launch {
            StreamService.state.collect { state ->
                statusView.text = when (state) {
                    "waiting" -> "●  USB 대기"
                    "connected" -> "PC 연결됨"
                    "streaming" -> "●  OBS"
                    else -> "중지됨"
                }
                statusView.setTextColor(if (state == "streaming") Color.rgb(97, 242, 167) else Color.WHITE)
                toggleButton.text = if (state == "stopped") "시작" else "중지"
                scheduleBlackout()
            }
        }

        scope.launch {
            StreamService.active.collectLatest { session ->
                renderLens(StreamSession.LensState())
                renderControls(StreamSession.ControlState())
                renderInfo()
                if (session != null) {
                    // 아직 Surface가 없으면 surfaceChanged에서 붙인다
                    if (settings.preview) preview?.let { session.setPreview(it) }
                    launch { session.stats.collect { renderInfo() } }
                    launch { session.controlState.collect { renderControls(it) } }
                    session.lens.collect {
                        renderLens(it)
                        renderInfo()
                    }
                }
            }
        }

        if (hasPermissions()) {
            if (intent?.action == ACTION_START) startStreamService()
            askMicrophoneOnce()
        } else {
            requestPermissions(requiredPermissions(), REQ_PERMS)
        }
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (hasFocus) applySystemBars() // 대화상자를 닫거나 앱으로 돌아오면 다시 숨긴다
    }

    private val settings by lazy { AppSettings(this) }

    /** 상태 바: 기본은 숨김 (설정에서 켤 수 있다). 숨겨도 위에서 쓸어내리면 잠깐 보인다. */
    @Suppress("DEPRECATION")
    private fun applySystemBars() {
        val show = settings.statusBar
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            window.insetsController?.let { c ->
                c.systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
                if (show) c.show(WindowInsets.Type.statusBars()) else c.hide(WindowInsets.Type.statusBars())
            }
        } else if (show) {
            window.clearFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        } else {
            window.addFlags(WindowManager.LayoutParams.FLAG_FULLSCREEN)
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        applySettings()
    }

    override fun onPause() {
        resumed = false
        root.removeCallbacks(autoBlackout)
        super.onPause()
    }

    /** 설정 화면에서 돌아왔을 때 바뀐 값을 반영한다. */
    private fun applySettings() {
        applySystemBars()
        // 미리보기 켜고 끄기: Surface는 그대로 두고 세션에만 붙이거나 뗀다 (같은 값이면 세션이 무시한다)
        StreamService.active.value?.setPreview(preview.takeIf { settings.preview })
        renderLens(StreamService.active.value?.lens?.value ?: StreamSession.LensState())
        renderInfo()
        scheduleBlackout()
    }

    override fun dispatchTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN) scheduleBlackout()
        return super.dispatchTouchEvent(event)
    }

    /** 송출 중 정한 시간 동안 만지지 않으면 화면을 가린다. 설정 화면이 떠 있는 동안에는 세지 않는다. */
    private fun scheduleBlackout() {
        root.removeCallbacks(autoBlackout)
        val minutes = settings.blackoutMinutes
        if (resumed && minutes > 0 && blackout == null && StreamService.state.value == "streaming")
            root.postDelayed(autoBlackout, minutes * 60_000L)
    }

    private fun renderInfo() {
        val session = StreamService.active.value
        val state = session?.lens?.value
        val cfg = state?.settings
        val show = settings.infoOverlay && cfg != null
        infoView.visibility = if (show) View.VISIBLE else View.GONE
        if (!show) return
        val s = session.stats.value
        infoView.text = listOfNotNull(
            "${sizeName(cfg.height)}  %.0f fps  %.1f Mbps".format(s.fps, s.mbps),
            "${if (cfg.isHevc) "HEVC" else "H.264"}  ${cfg.color.label}  ${cfg.range.label}",
            listOfNotNull(s.totalMs?.let { "OBS까지 $it ms" }, s.phoneMs?.let { "폰 $it ms" })
                .joinToString("  ").takeIf { it.isNotEmpty() }?.let { "지연  $it" },
            "보정  " + listOfNotNull("OIS".takeIf { s.ois }, when (s.eis) {
                "video" -> "비디오 EIS"; "preview" -> "프리뷰 EIS"; else -> null
            }).joinToString(" + ").ifEmpty { "없음" } + "  렌즈 ${state.active.ifBlank { state.id }}",
            listOfNotNull(s.tempC?.let { "%.1f°C".format(it) },
                if (s.battery >= 0) "배터리 ${s.battery}%" + (if (s.charging) " 충전 중" else "") else null)
                .joinToString("  ").takeIf { it.isNotEmpty() },
        ).joinToString("\n")
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_START && hasPermissions()) startStreamService()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun dp(n: Int) = (n * resources.displayMetrics.density).roundToInt()

    private fun chip(label: String, action: (() -> Unit)? = null) = TextView(this).apply {
        text = label
        textSize = 13f
        setTypeface(Typeface.DEFAULT, Typeface.BOLD)
        gravity = Gravity.CENTER
        minHeight = dp(48)
        minWidth = dp(48)
        setPadding(dp(6), 0, dp(6), 0)
        setTextColor(Color.WHITE)
        setShadowLayer(dp(2).toFloat(), 0f, dp(1).toFloat() / 2, 0xB3000000.toInt()) // 밝은 장면에서도 글자가 보이게
        background = StateListDrawable().apply {
            addState(intArrayOf(android.R.attr.state_pressed), glass(pressed = true))
            addState(intArrayOf(), glass(pressed = false))
        }
        elevation = dp(3).toFloat()
        outlineProvider = ViewOutlineProvider.BACKGROUND
        if (action != null) setOnClickListener { action() }
    }

    /**
     * 리퀴드 글래스에 착안한 버튼 배경: 젖빛 틴트 + 위쪽 반사광 + 밝은 테두리.
     * 미리보기(SurfaceView)는 별도 하드웨어 레이어라 실제 배경 블러를 걸 수 없어서, 틴트를 충분히 진하게 해
     * 블러를 건 것처럼 뒤 영상이 묻히고 글자가 잘 보이게 한다.
     */
    private fun glass(pressed: Boolean): LayerDrawable {
        val r = dp(22).toFloat()
        return LayerDrawable(
            arrayOf(
                GradientDrawable().apply { // 젖빛 틴트 (블러 대신 뒤 영상을 가린다)
                    cornerRadius = r
                    setColor(if (pressed) 0xC24A4F58.toInt() else 0xA6252A31.toInt())
                },
                GradientDrawable( // 위쪽 반사광
                    GradientDrawable.Orientation.TOP_BOTTOM,
                    intArrayOf(0x47FFFFFF, 0x0FFFFFFF, 0x00FFFFFF, 0x0AFFFFFF),
                ).apply { cornerRadius = r },
                GradientDrawable().apply { // 유리 가장자리
                    cornerRadius = r
                    setColor(Color.TRANSPARENT)
                    setStroke(maxOf(1, dp(1)), if (pressed) 0x80FFFFFF.toInt() else 0x52FFFFFF)
                },
            ),
        ).apply { setLayerInset(1, dp(1), dp(1), dp(1), dp(1)) }
    }

    private fun row(vararg items: View) = LinearLayout(this).apply {
        gravity = Gravity.CENTER
        clipChildren = false
        clipToPadding = false
        for (item in items) addView(item, LinearLayout.LayoutParams(0, -2, 1f).apply {
            marginStart = dp(2)
            marginEnd = dp(2)
        })
    }

    private fun strip(top: Boolean) = LinearLayout(this).apply {
        orientation = LinearLayout.VERTICAL
        val edge = if (top) GradientDrawable.Orientation.TOP_BOTTOM else GradientDrawable.Orientation.BOTTOM_TOP
        // 버튼마다 유리 틴트가 있으니 가장자리 그늘은 옅게
        background = GradientDrawable(edge, intArrayOf(0x99000000.toInt(), 0x00000000))
        setPadding(dp(8), dp(8), dp(8), dp(8))
        clipToPadding = false // 버튼 그림자가 잘리지 않게
        clipChildren = false
    }

    private fun buildUi() {
        statusView = chip("대기")
        toggleButton = chip("시작") {
            if (StreamService.state.value != "stopped")
                stopService(Intent(this, StreamService::class.java))
            else if (hasPermissions()) startStreamService()
            else requestPermissions(requiredPermissions(), REQ_PERMS)
        }
        val dimButton = chip("화면 가리기") { showBlackout() }
        val settingsButton = chip("설정") { startActivity(Intent(this, SettingsActivity::class.java)) }
        aeAfButton = chip("AE/AF") { StreamService.active.value?.toggleAeAfLock() }
        aeAfButton.contentDescription = "초점과 노출 고정"
        resolution = chip("해상도") { showModes(false) }
        rate = chip("FPS") { showModes(true) }
        quality = chip("화질") { showQuality() }
        adjustButton = chip("조정") { showControls(controlsPanel.visibility != View.VISIBLE) }
        adjustButton.contentDescription = "화면 조정"
        controlsPanel = ControlsPanel(this, change = { c -> StreamService.active.value?.adjust(c) },
            close = { showControls(false) }).apply { visibility = View.GONE }
        previewView = SurfaceView(this).apply {
            holder.setFixedSize(1280, 720)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) = Unit
                override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) {
                    preview = h.surface
                    if (settings.preview) StreamService.active.value?.setPreview(preview)
                }
                override fun surfaceDestroyed(h: SurfaceHolder) {
                    // 이 화면의 Surface일 때만 뗀다. 다른 화면이 이미 붙인 미리보기를 끊지 않게.
                    preview = null
                    StreamService.active.value?.clearPreview(h.surface)
                }
            })
        }
        // 미리보기를 끈 렌즈에서는 SurfaceView에 마지막 프레임이 남아 멈춘 것처럼 보이므로 덮는다.
        // SurfaceView를 숨기면 Surface가 사라져 카메라를 다시 열게 되니 숨기지 않는다.
        previewOffCover = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 15f
            setTextColor(Color.WHITE)
            setBackgroundColor(Color.BLACK)
            visibility = View.GONE
        }
        val stage = FrameLayout(this).apply {
            addView(previewView, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
            addView(previewOffCover, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT))
            focusRing = TextView(context).apply {
                gravity = Gravity.CENTER
                textSize = 11f
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                setTextColor(accent)
                setShadowLayer(4f, 0f, 1f, Color.BLACK)
                background = GradientDrawable().apply {
                    cornerRadius = dp(6).toFloat()
                    setStroke(dp(2), accent)
                }
                visibility = View.GONE
            }
            addView(focusRing, FrameLayout.LayoutParams(dp(76), dp(76)))
            // 탭: 그 지점에 초점·노출, 길게: 맞추고 고정, 두 번 탭: 자동으로
            val gestures = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
                override fun onDown(e: MotionEvent) = true
                override fun onSingleTapConfirmed(e: MotionEvent): Boolean = focusAt(e, lock = false)
                override fun onLongPress(e: MotionEvent) {
                    focusAt(e, lock = true)
                }
                override fun onDoubleTap(e: MotionEvent): Boolean {
                    val session = StreamService.active.value ?: return false
                    session.resetFocus()
                    focusRing.visibility = View.GONE
                    Toast.makeText(this@MainActivity, "초점·노출 자동", Toast.LENGTH_SHORT).show()
                    return true
                }
            })
            setOnTouchListener { _, e -> gestures.onTouchEvent(e) }
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val ratio = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                    16f / 9 else 9f / 16
                val w = minOf(width, (height * ratio).toInt())
                val h = (w / ratio).toInt()
                if (w > 0 && (previewView.width != w || previewView.height != h))
                    previewView.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
            }
        }
        lensInfo = TextView(this).apply {
            gravity = Gravity.CENTER
            textSize = 13f
            setTextColor(Color.WHITE)
            setShadowLayer(6f, 0f, 1f, Color.BLACK)
            setPadding(0, dp(4), 0, dp(4))
        }
        lensButton = chip("렌즈") { showLenses() }
        val presets = LinearLayout(this).apply {
            gravity = Gravity.CENTER
            for (value in listOf(0.5f, 1f, 2f, 3f, 5f)) {
                val button = chip(if (value < 1f) "0.5×" else "${value.toInt()}×") {
                    val session = StreamService.active.value ?: return@chip
                    session.zoom(value.coerceAtLeast(session.lens.value.min))
                }
                stops.add(value to button)
                addView(button, LinearLayout.LayoutParams(0, dp(48), 1f))
            }
        }
        zoomBar = SeekBar(this).apply {
            contentDescription = "카메라 줌"
            thumbTintList = ColorStateList.valueOf(accent)
            progressTintList = ColorStateList.valueOf(accent)
            max = 10
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val session = StreamService.active.value ?: return
                    val state = session.lens.value
                    // 0.1 단위: 칸 하나가 0.1배
                    session.zoom(((state.min + progress * ZOOM_STEP) * 10).roundToInt() / 10f)
                }
            })
        }
        val settingsRow = row(resolution, rate, quality, adjustButton)
        val actions = row(statusView, aeAfButton, dimButton, settingsButton, toggleButton)
        val top = strip(true).apply { addView(settingsRow) }
        val bottom = strip(false).apply {
            addView(lensInfo)
            addView(row(lensButton, presets).apply {
                presets.layoutParams = LinearLayout.LayoutParams(0, -2, 2.7f)
            })
            addView(zoomBar, LinearLayout.LayoutParams(-1, dp(44)))
            addView(actions)
        }
        infoView = TextView(this).apply {
            textSize = 12f
            typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
            fontFeatureSettings = "tnum" // 숫자 폭을 같게 해서 값이 바뀔 때 흔들리지 않게
            setTextColor(Color.WHITE)
            setLineSpacing(0f, 1.15f)
            setPadding(dp(10), dp(8), dp(10), dp(8))
            background = GradientDrawable().apply {
                cornerRadius = dp(12).toFloat()
                setColor(0x99000000.toInt())
            }
            visibility = View.GONE
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
            // Move the service controls beside the format controls on wide screens.
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val wide = width - paddingLeft - paddingRight >= dp(600)
                placeControls()
                if (wide != (actions.parent === top)) {
                    (actions.parent as LinearLayout).removeView(actions)
                    top.orientation = if (wide) LinearLayout.HORIZONTAL else LinearLayout.VERTICAL
                    if (wide) {
                        settingsRow.layoutParams = LinearLayout.LayoutParams(0, -2, 1f)
                        top.addView(actions, LinearLayout.LayoutParams(0, -2, 1f))
                    } else {
                        settingsRow.layoutParams = LinearLayout.LayoutParams(-1, -2)
                        bottom.addView(actions, LinearLayout.LayoutParams(-1, -2))
                    }
                }
            }
            addView(stage, FrameLayout.LayoutParams(-1, -1))
            addView(top, FrameLayout.LayoutParams(-1, -2, Gravity.TOP))
            addView(bottom, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM))
            addView(infoView, FrameLayout.LayoutParams(-2, -2, Gravity.TOP or Gravity.START).apply { marginStart = dp(12) })
            addView(controlsPanel, FrameLayout.LayoutParams(-1, -2, Gravity.BOTTOM).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) })
            // 위쪽 버튼 줄 바로 아래에 둔다 (가로·세로에 따라 줄 높이가 달라진다)
            top.addOnLayoutChangeListener { v, _, _, _, _, _, _, _, _ -> infoView.translationY = (v.height + dp(4)).toFloat() }
        }
        setContentView(root)
    }

    private fun showControls(show: Boolean) {
        controlsPanel.visibility = if (show) View.VISIBLE else View.GONE
    }

    /** 세로에서는 아래쪽, 가로에서는 오른쪽에 두어 영상을 보면서 조정할 수 있게 한다. */
    private fun placeControls() {
        val w = root.width - root.paddingLeft - root.paddingRight
        val wide = w >= dp(600)
        val lp = controlsPanel.layoutParams as FrameLayout.LayoutParams
        val want = if (wide) dp(350) else FrameLayout.LayoutParams.MATCH_PARENT
        if (lp.width == want) return
        controlsPanel.post {
            controlsPanel.layoutParams = FrameLayout.LayoutParams(want, -2,
                if (wide) Gravity.END or Gravity.CENTER_VERTICAL else Gravity.BOTTOM).apply { setMargins(dp(8), dp(8), dp(8), dp(8)) }
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (controlsPanel.visibility == View.VISIBLE) {
            showControls(false)
            return
        }
        @Suppress("DEPRECATION")
        super.onBackPressed()
    }

    private fun renderControls(state: StreamSession.ControlState) {
        controlsPanel.render(state)
        adjustButton.isEnabled = state.support != null
        adjustButton.alpha = if (state.support != null) 1f else 0.6f
        adjustButton.setTextColor(if (state.controls.changed) accent else Color.WHITE)
        if (state.support == null) showControls(false)
    }

    private fun renderLens(state: StreamSession.LensState) {
        val cfg = state.settings
        previewOffCover.visibility = if (state.previewOff || !settings.preview) View.VISIBLE else View.GONE
        previewOffCover.text = if (!settings.preview) "미리보기를 꺼 두었습니다\n설정 → 화면에서 켤 수 있습니다"
        else "이 렌즈는 폰 미리보기를 볼 수 없습니다 (기기 제한)\nOBS 송출은 계속됩니다"
        for (button in listOf(resolution, rate, quality, lensButton, aeAfButton)) {
            button.isEnabled = state.ready
            button.alpha = if (state.ready) 1f else 0.6f
        }
        resolution.text = cfg?.let { sizeName(it.height) } ?: "해상도"
        rate.text = cfg?.let { "${it.fps} FPS" } ?: "FPS"
        quality.text = cfg?.let { bitrateLabel(it.bitrateKbps) } ?: "화질"
        quality.contentDescription = "전송 화질 ${quality.text}"
        resolution.contentDescription = "해상도 ${resolution.text}"
        rate.contentDescription = "목표 프레임 ${rate.text}"
        quality.setTextColor(if (state.throttled) Color.rgb(255, 152, 85) else accent)
        lensButton.text = if (state.ready) "렌즈 ${state.active.ifBlank { state.id }} ▾" else "렌즈"
        aeAfButton.text = if (state.aeAfLocked) "AE/AF 고정" else "AE/AF"
        aeAfButton.setTextColor(if (state.aeAfLocked) accent else Color.WHITE)
        // 고정이 풀리면(버튼·OBS·두 번 탭) 표시를 숨기고, 다른 곳에서 고정하면 표시 글자만 맞춘다
        if (focusLocked != state.aeAfLocked) {
            focusLocked = state.aeAfLocked
            focusRing.text = if (focusLocked) "AE/AF\n고정" else ""
            focusRing.removeCallbacks(hideRing)
            if (!focusLocked) focusRing.postDelayed(hideRing, 1500)
        }
        val canZoom = state.ready && state.physical == null && state.max > state.min
        zoomBar.isEnabled = canZoom
        zoomBar.visibility = if (canZoom) View.VISIBLE else View.GONE
        if (state.max > state.min) {
            val steps = ((state.max - state.min) / ZOOM_STEP).roundToInt().coerceAtLeast(1)
            if (zoomBar.max != steps) zoomBar.max = steps
            if (!zoomBar.isPressed) zoomBar.progress = ((state.zoom - state.min) / ZOOM_STEP).roundToInt().coerceIn(0, steps)
        }
        for ((value, button) in stops) {
            val z = if (value < 1f) state.min else value
            button.visibility = if (canZoom && z in state.min..state.max && (value >= 1f || z < 1f))
                View.VISIBLE else View.GONE
            if (value < 1f) button.text = "%.1f×".format(z)
            button.setTextColor(if (kotlin.math.abs(state.zoom - z) < 0.04f) accent else Color.WHITE)
        }
        val mode = if (state.physical == null) "자동" else "렌즈 고정"
        val label = if (state.ready && cfg != null)
            "${if (cfg.isHevc) "HEVC" else "H.264"}   ·   $mode   ·   %.1f×".format(state.zoom)
        else if (state.message.isNotBlank()) "" else if (cfg != null) "영상 설정 적용 중…" else "OBS에서 LensBridge 소스를 연결하세요"
        lensInfo.text = listOf(label, if (state.throttled) "발열로 화질 제한 중" else "", state.message)
            .filter { it.isNotBlank() }.joinToString("\n")
    }

    /** 미리보기에서 누른 곳으로 초점·노출을 맞춘다 (lock이면 맞춘 뒤 고정). */
    private fun focusAt(e: MotionEvent, lock: Boolean): Boolean {
        val session = StreamService.active.value ?: return false
        if (!session.lens.value.ready || previewOffCover.visibility == View.VISIBLE) return false
        val pv = previewView
        val u = (e.x - pv.left) / pv.width
        val v = (e.y - pv.top) / pv.height
        if (pv.width <= 0 || u !in 0f..1f || v !in 0f..1f) return false
        @Suppress("DEPRECATION")
        val rotation = (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) display?.rotation
        else windowManager.defaultDisplay.rotation) ?: Surface.ROTATION_0
        session.focusAtView(u, v, rotation * 90, lock)
        // 누른 곳에 표시. 고정이면 그대로 두고(고정 상태는 세션에서 받아 focusLocked에 반영), 아니면 잠시 뒤 숨긴다.
        focusRing.text = if (lock) "AE/AF\n고정" else ""
        focusRing.translationX = e.x - dp(76) / 2f
        focusRing.translationY = e.y - dp(76) / 2f
        focusRing.visibility = View.VISIBLE
        focusRing.removeCallbacks(hideRing)
        if (!lock) focusRing.postDelayed(hideRing, 1500)
        return true
    }

    private fun sizeName(h: Int) = if (h == 2160) "4K" else "${h}p"
    private fun bitrateLabel(kbps: Int) = if (kbps % 1000 == 0) "${kbps / 1000} Mbps"
        else "%.1f Mbps".format(kbps / 1000.0)

    private fun choices(title: String, labels: List<String>, selected: Int, applyChoice: (Int) -> Unit) {
        if (labels.isEmpty()) {
            Toast.makeText(this, "선택 가능한 설정이 없습니다", Toast.LENGTH_SHORT).show()
            return
        }
        val dialog = AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle(title)
            .setSingleChoiceItems(labels.toTypedArray(), selected) { d, i ->
                d.dismiss()
                applyChoice(i)
            }.create()
        dialog.window?.setGravity(Gravity.BOTTOM)
        dialog.show()
    }

    private fun showQuality() {
        val session = StreamService.active.value ?: return
        val state = session.lens.value
        val cfg = state.settings ?: return
        val recommended = recommendedBitrateKbps(cfg)
        val levels = (listOf(5, 10, 15, 20, 30, 40, 60, 80, 100).map { it * 1000 } + cfg.bitrateKbps + recommended)
            .distinct().sorted().filter { !state.throttled || it <= cfg.bitrateKbps }
        val labels = levels.map { if (it == recommended) "${bitrateLabel(it)}  · 추천" else bitrateLabel(it) }
        val codec = if (cfg.isHevc) "HEVC" else "H.264"
        choices("전송 화질 · 추천 ${bitrateLabel(recommended)} (${sizeName(cfg.height)} ${cfg.fps}fps $codec)", labels,
            levels.indexOf(cfg.bitrateKbps)) { session.quality(levels[it]) }
    }

    /**
     * 지금 해상도·FPS·코덱에서 USB 송출에 알맞은 비트레이트. 1080p30 H.264 = 15 Mbps를 기준으로
     * 화소 수는 0.75제곱, FPS는 0.7제곱으로 늘린다 (해상도·프레임이 늘어도 프레임 사이 중복이 커서
     * 필요한 비트가 비례해서 늘지는 않는다). HEVC는 같은 화질에 약 30% 적게 든다. 5 Mbps 단위로 맞춘다.
     * 예 (H.264): 1080p30 15, 1080p60 25, 1440p60 35, 4K30 40, 4K60 70 Mbps. HEVC 1080p60 15, 4K60 50.
     */
    private fun recommendedBitrateKbps(cfg: StreamConfig): Int {
        val pixels = cfg.width.toDouble() * cfg.height / (1920.0 * 1080.0)
        val fps = cfg.fps.coerceAtLeast(15) / 30.0
        val mbps = 15.0 * Math.pow(pixels, 0.75) * Math.pow(fps, 0.7) * (if (cfg.isHevc) 0.7 else 1.0)
        return ((mbps / 5).roundToInt() * 5).coerceIn(5, 100) * 1000
    }

    private fun showModes(fpsOnly: Boolean) {
        val session = StreamService.active.value ?: return
        val cfg = session.lens.value.settings ?: return
        scope.launch {
            val modes = withContext(Dispatchers.IO) {
                runCatching { videoModes(applicationContext, cfg) }.getOrDefault(emptyMap())
            }
            if (isFinishing || isDestroyed || StreamService.active.value !== session) return@launch
            val current = Size(cfg.width, cfg.height)
            if (fpsOnly) {
                val rates = modes[current].orEmpty()
                choices("목표 프레임 · ${sizeName(cfg.height)}", rates.map { "$it FPS" },
                    rates.indexOf(cfg.fps)) { session.videoMode(cfg.width, cfg.height, rates[it], cfg) }
            } else {
                val sizes = modes.keys.toList()
                fun target(size: Size): Int {
                    val rates = modes.getValue(size)
                    return rates.lastOrNull { it <= cfg.fps } ?: rates.first()
                }
                choices("송출 해상도", sizes.map {
                    "${sizeName(it.height)}   ·   ${it.width}×${it.height}   ·   ${target(it)} FPS"
                }, sizes.indexOf(current)) {
                    val size = sizes[it]
                    session.videoMode(size.width, size.height, target(size), cfg)
                }
            }
        }
    }

    /** " · 초광각 · 화각 106° · 15mm 환산". 화각을 모르면 초점거리만. */
    private fun fovLabel(c: JSONObject): String {
        if (!c.has("fovH") || !c.has("focal35")) {
            return if (c.has("focalLength")) " · %.1f mm".format(c.getDouble("focalLength")) else ""
        }
        val eq = c.getInt("focal35")
        val kind = when {
            eq < 20 -> "초광각"
            eq <= 35 -> "기본"
            else -> "망원"
        }
        return " · $kind · 화각 %.0f° · ${eq}mm 환산".format(c.getDouble("fovH"))
    }

    private fun showLenses() {
        val session = StreamService.active.value ?: return
        scope.launch {
            val cameras = withContext(Dispatchers.IO) {
                runCatching { CapabilityProbe(applicationContext).probe().getJSONArray("cameras") }.getOrNull()
            }
            if (cameras == null) {
                lensInfo.text = "렌즈 목록을 읽지 못했습니다"
                return@launch
            }
            if (isFinishing || isDestroyed || StreamService.active.value !== session) return@launch
            val labels = Array(cameras.length()) { i ->
                val c = cameras.getJSONObject(i)
                val direction = when (c.optString("facing")) {
                    "back" -> "후면"
                    "front" -> "전면"
                    else -> "외부"
                }
                val kind = if (c.has("physicalOf")) "고정" else "자동"
                "$direction ${c.getString("id")} · $kind${fovLabel(c)}"
            }
            val state = session.lens.value
            val index = labels.indices.indexOfFirst { i ->
                val c = cameras.getJSONObject(i)
                if (state.physical == null) !c.has("physicalOf") && c.getString("id") == state.id
                else c.optString("physicalOf") == state.id && c.getString("id") == state.physical
            }
            choices("카메라 / 렌즈", labels.toList(), index) { i ->
                val c = cameras.getJSONObject(i)
                val id = c.getString("id")
                if (c.has("physicalOf")) session.selectLens(c.getString("physicalOf"), id)
                else session.selectLens(id, null)
            }
        }
    }

    private fun showBlackout() {
        if (blackout != null) return
        val v = View(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnClickListener { hideBlackout() }
        }
        root.addView(v, FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT)
        blackout = v
        window.attributes = window.attributes.apply { screenBrightness = 0.01f }
    }

    private fun hideBlackout() {
        blackout?.let { root.removeView(it) }
        blackout = null
        scheduleBlackout()
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    private fun startStreamService() {
        startForegroundService(Intent(this, StreamService::class.java))
    }

    // 마이크는 선택 (OBS에서 '폰 마이크'를 켤 때만 쓴다). 카메라와 같이 한 번 묻는다.
    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.RECORD_AUDIO)
        }

    /** 이미 카메라 권한이 있는 기존 설치: 마이크 권한은 한 번만 묻는다 (거절하면 다시 묻지 않음). */
    private fun askMicrophoneOnce() {
        if (checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) return
        val prefs = getSharedPreferences("lensbridge", MODE_PRIVATE)
        if (prefs.getBoolean(PREF_ASKED_MIC, false)) return
        prefs.edit().putBoolean(PREF_ASKED_MIC, true).apply()
        requestPermissions(arrayOf(Manifest.permission.RECORD_AUDIO), REQ_MIC)
    }

    private fun hasPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && hasPermissions()) startStreamService()
        else if (requestCode == REQ_PERMS) statusView.text = "카메라 권한이 필요합니다"
        // 마이크를 허용했고 서비스가 이미 돌고 있으면, 서비스 종류에 마이크를 더하도록 다시 알린다
        if (requestCode == REQ_MIC && hasPermissions() && StreamService.state.value != "stopped" &&
            checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        ) startStreamService()
    }

    companion object {
        const val ACTION_START = "app.lensbridge.START"
        private const val REQ_PERMS = 1
        private const val REQ_MIC = 2
        private const val PREF_ASKED_MIC = "askedMicrophone"
        private const val ZOOM_STEP = 0.1f // 줌 슬라이더 한 칸
    }
}
