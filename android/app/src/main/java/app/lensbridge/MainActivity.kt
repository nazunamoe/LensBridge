package app.lensbridge

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.Button
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch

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
            setPadding(32, 32, 32, 48)
        }
        toggleButton = Button(this).apply {
            setOnClickListener {
                if (StreamService.state.value == "stopped") startStreamService()
                else stopService(Intent(this@MainActivity, StreamService::class.java))
            }
        }
        val dimButton = Button(this).apply {
            text = "화면 끄기 (OLED 보호, 터치하면 복귀)"
            setOnClickListener { showBlackout() }
        }
        panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            addView(statusView)
            addView(toggleButton)
            addView(dimButton)
        }
        root = FrameLayout(this).apply { addView(panel) }
        setContentView(root)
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
