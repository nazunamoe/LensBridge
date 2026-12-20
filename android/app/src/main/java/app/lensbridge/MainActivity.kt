package app.lensbridge

import android.Manifest
import android.app.Activity
import android.app.AlertDialog
import android.content.Intent
import android.content.pm.PackageManager
import android.content.res.Configuration
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.SurfaceView
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.SeekBar
import android.widget.TextView
import kotlin.math.roundToInt
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 최소 UI: 권한 요청, 서비스 시작/중지, 상태 표시, OLED 보호용 검은 화면.
 * PC 플러그인은 `am start -a app.lensbridge.START` 로 이 화면을 띄워 서비스를 자동 시작한다.
 */
class MainActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var statusView: TextView
    private lateinit var toggleButton: Button
    private lateinit var root: FrameLayout
    private lateinit var panel: View
    private var preview: Surface? = null
    private lateinit var previewView: SurfaceView
    private lateinit var lensButton: Button
    private lateinit var lensInfo: TextView
    private lateinit var zoomBar: SeekBar
    private var blackout: View? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        buildUi()

        scope.launch {
            StreamService.state.collect { state ->
                statusView.text = when (state) {
                    "waiting" -> "PC 연결 대기 중\nOBS에서 LensBridge 소스를 추가하세요"
                    "connected" -> "PC 연결됨"
                    "streaming" -> "OBS로 스트리밍 중"
                    else -> "중지됨"
                }
                toggleButton.text = if (state == "stopped") "서비스 시작" else "서비스 중지"
            }
        }

        scope.launch {
            StreamService.active.collectLatest { session ->
                renderLens(StreamSession.LensState())
                if (session != null) {
                    session.setPreview(preview)
                    session.lens.collect { renderLens(it) }
                }
            }
        }

        if (hasPermissions()) {
            if (intent?.action == ACTION_START) startStreamService()
        } else {
            requestPermissions(requiredPermissions(), REQ_PERMS)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (intent.action == ACTION_START && hasPermissions()) startStreamService()
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun buildUi() {
        statusView = TextView(this).apply {
            textSize = 18f
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 8)
        }
        toggleButton = Button(this).apply {
            setOnClickListener {
                if (StreamService.state.value == "stopped") startStreamService()
                else stopService(Intent(this@MainActivity, StreamService::class.java))
            }
        }
        val dimButton = Button(this).apply {
            text = "화면 가리기"
            setOnClickListener { showBlackout() }
        }
        previewView = SurfaceView(this).apply {
            holder.setFixedSize(1280, 720)
            holder.addCallback(object : SurfaceHolder.Callback {
                override fun surfaceCreated(h: SurfaceHolder) = Unit
                override fun surfaceChanged(h: SurfaceHolder, format: Int, w: Int, height: Int) {
                    preview = h.surface
                    StreamService.active.value?.setPreview(preview)
                }
                override fun surfaceDestroyed(h: SurfaceHolder) {
                    preview = null
                    StreamService.active.value?.setPreview(null)
                }
            })
        }
        val stage = FrameLayout(this).apply {
            addView(previewView, FrameLayout.LayoutParams(1, 1, Gravity.CENTER))
            addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                val ratio = if (resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE)
                    16f / 9 else 9f / 16
                val w = minOf(width, (height * ratio).toInt())
                val h = (w / ratio).toInt()
                if (w > 0 && (previewView.width != w || previewView.height != h))
                    previewView.layoutParams = FrameLayout.LayoutParams(w, h, Gravity.CENTER)
            }
        }
        lensInfo = TextView(this).apply { gravity = Gravity.CENTER; textSize = 16f }
        lensButton = Button(this).apply {
            text = "렌즈 선택"
            setOnClickListener { showLenses() }
        }
        zoomBar = SeekBar(this).apply {
            max = 500
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onStartTrackingTouch(bar: SeekBar) = Unit
                override fun onStopTrackingTouch(bar: SeekBar) = Unit
                override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    val session = StreamService.active.value ?: return
                    val state = session.lens.value
                    session.zoom(state.min + (state.max - state.min) * progress / bar.max)
                }
            })
        }
        val buttons = LinearLayout(this).apply {
            for (button in listOf(lensButton, dimButton, toggleButton))
                addView(button, LinearLayout.LayoutParams(0, -2, 1f))
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 16)
            addView(statusView)
            addView(stage, LinearLayout.LayoutParams(-1, 0, 1f))
            addView(lensInfo)
            addView(zoomBar)
            addView(buttons)
        }
        root = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            setOnApplyWindowInsetsListener { v, insets ->
                @Suppress("DEPRECATION")
                v.setPadding(insets.systemWindowInsetLeft, insets.systemWindowInsetTop,
                    insets.systemWindowInsetRight, insets.systemWindowInsetBottom)
                insets
            }
            addView(panel)
        }
        setContentView(root)
    }

    private fun renderLens(state: StreamSession.LensState) {
        lensButton.isEnabled = state.ready
        zoomBar.isEnabled = state.ready && state.physical == null && state.max > state.min
        if (!zoomBar.isPressed && state.max > state.min)
            zoomBar.progress = ((state.zoom - state.min) / (state.max - state.min) * zoomBar.max).roundToInt()
        val mode = if (state.physical == null) "자동" else "고정 · 줌은 자동에서 가능"
        val label = if (state.ready)
            "렌즈 ${state.active.ifBlank { state.id }} · $mode · %.2f×".format(state.zoom)
        else if (state.message.isBlank()) "OBS 송출 시작 후 미리보기가 표시됩니다" else ""
        lensInfo.text = listOf(label, state.message).filter { it.isNotBlank() }.joinToString("\n")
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
                val focal = if (c.has("focalLength")) " · %.1f mm".format(c.getDouble("focalLength")) else ""
                "$direction ${c.getString("id")} · $kind$focal"
            }
            AlertDialog.Builder(this@MainActivity).setTitle("카메라 / 렌즈")
                .setItems(labels) { _, i ->
                    val c = cameras.getJSONObject(i)
                    val id = c.getString("id")
                    if (c.has("physicalOf")) session.selectLens(c.getString("physicalOf"), id)
                    else session.selectLens(id, null)
                }.show()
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
        window.attributes = window.attributes.apply {
            screenBrightness = WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
        }
    }

    private fun startStreamService() {
        startForegroundService(Intent(this, StreamService::class.java))
    }

    private fun requiredPermissions(): Array<String> =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            arrayOf(Manifest.permission.CAMERA, Manifest.permission.POST_NOTIFICATIONS)
        } else {
            arrayOf(Manifest.permission.CAMERA)
        }

    private fun hasPermissions(): Boolean =
        checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == REQ_PERMS && hasPermissions()) startStreamService()
        else if (requestCode == REQ_PERMS) statusView.text = "카메라 권한이 필요합니다"
    }

    companion object {
        const val ACTION_START = "app.lensbridge.START"
        private const val REQ_PERMS = 1
    }
}
