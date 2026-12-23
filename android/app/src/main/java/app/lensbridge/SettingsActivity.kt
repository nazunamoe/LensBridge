package app.lensbridge

import android.app.Activity
import android.app.AlertDialog
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.WindowManager
import android.widget.Toast
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** 설정 화면. 바꾸는 즉시 저장되고, 송출 중이면 세션이 바로 적용한다. */
class SettingsActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private val settings by lazy { AppSettings(this) }
    private lateinit var ui: PanelUi
    private var lens = StreamSession.LensState()
    private var colorNote = ""
    private var blocked: Map<ColorMode, String?> = emptyMap()
    private var blockedFor: Pair<String, String?>? = null // blocked를 확인한 렌즈

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON) // 송출 중 설정을 열어도 화면이 꺼지지 않게
        ui = PanelUi(this)
        ui.install("설정")
        build()
        ui.refresh()

        scope.launch {
            StreamService.active.collectLatest { session ->
                if (session == null) {
                    update(StreamSession.LensState(), "")
                } else {
                    session.lens.combine(session.colorNote) { l, n -> l to n }.collectLatest { (l, n) -> update(l, n) }
                }
            }
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    /** 렌즈가 바뀌면 고를 수 있는 색도 달라진다. */
    private suspend fun update(state: StreamSession.LensState, note: String) {
        val id = state.settings?.cameraId ?: "0"
        val physical = state.settings?.physicalCameraId
        lens = state
        colorNote = note
        if (blockedFor != id to physical) {
            blocked = withContext(Dispatchers.IO) {
                ColorMode.entries.associateWith { ColorSupport.whyNot(applicationContext, id, physical, it) }
            }
            blockedFor = id to physical
        }
        ui.refresh()
    }

    private fun build() {
        ui.card("카메라") {
            segments("깜빡임 방지", "실내 조명 때문에 줄무늬나 깜빡임이 보일 때 고르세요. 한국은 60 Hz입니다.",
                AntiFlicker.entries.map { it to it.label }, { settings.antiFlicker }) { settings.antiFlicker = it }
        }

        ui.card("색") {
            info("지금 보내는 색", ::currentColor) { colorNote.isNotEmpty() && lens.settings != null }
            choices<ColorMode?>("색 공간", "송출 중 바꾸면 영상이 1초쯤 끊깁니다.", listOf(
                Triple(null, "OBS 설정 따름", "OBS 소스 속성에서 고른 색을 씁니다"),
                Triple(ColorMode.BT709, "BT.709", "일반 영상(SDR). 방송·유튜브 대부분"),
                Triple(ColorMode.HLG, "BT.2020 HLG", "넓은 색과 밝기(HDR), 10비트 HEVC"),
                Triple(ColorMode.PQ, "BT.2020 PQ", "HDR10 방식, 10비트 HEVC"),
            ), { settings.color }, { mode -> mode?.let { blocked[it] } }) { settings.color = it }
            segments("색 범위", "OBS에서 검정이 뜨거나 뭉개지면 바꿔 보세요. HDR에서는 항상 Limited입니다.",
                listOf<Pair<ColorRange?, String>>(null to "OBS 따름", ColorRange.LIMITED to "Limited", ColorRange.FULL to "Full"),
                { settings.range }, { settings.color?.isHdr != true }) { settings.range = it }
        }

        ui.card("화면") {
            toggle("미리보기", "끄면 발열과 배터리 사용이 줄어듭니다. 송출 중 바꾸면 영상이 잠깐 끊깁니다.",
                { settings.preview }) { settings.preview = it }
            segments("자동으로 화면 가리기", "송출 중 화면을 만지지 않으면 검게 바꿉니다. 누르면 돌아옵니다.",
                AppSettings.BLACKOUT_CHOICES.map { it to if (it == 0) "안 함" else "${it}분" },
                { settings.blackoutMinutes }) { settings.blackoutMinutes = it }
            toggle("정보 표시", "FPS, 비트레이트, 지연, 온도, 색을 미리보기 위에 보여 줍니다.",
                { settings.infoOverlay }) { settings.infoOverlay = it }
            toggle("상태 바 표시", null, { settings.statusBar }) { settings.statusBar = it }
        }

        ui.card("진단") {
            action("카메라 기능 보기", "렌즈별 손떨림 보정, 색 공간, 줌 범위") {
                startActivity(Intent(this@SettingsActivity, CapabilityActivity::class.java))
            }
            action("진단 로그 공유", "기기 정보, 설정, 최근 로그를 다른 앱으로 보냅니다", run = ::shareReport)
            action("진단 로그 파일로 저장", null, run = ::saveReport)
        }

        ui.card("앱") {
            info("버전", ::version)
            info("프로토콜", { "v${Protocol.VERSION}" })
            action("설정 초기화", null, PanelUi.DANGER, chevron = false, run = ::confirmReset)
        }
    }

    private fun currentColor(): String {
        val cfg = lens.settings ?: return "송출 중이 아님"
        val source = if (settings.color == null) "OBS 설정" else "폰 설정"
        return "${cfg.color.label} · ${cfg.range.label}\n" + colorNote.ifEmpty { source }
    }

    private fun version(): String = runCatching {
        packageManager.getPackageInfo(packageName, 0).let { "${it.versionName} (${it.longVersionCode})" }
    }.getOrDefault("알 수 없음")

    private fun confirmReset() {
        AlertDialog.Builder(this, android.R.style.Theme_Material_Dialog_Alert)
            .setTitle("설정을 초기화할까요?")
            .setMessage("이 화면의 설정이 모두 처음 값으로 돌아갑니다. OBS 쪽 설정은 그대로입니다.")
            .setNegativeButton("취소", null)
            .setPositiveButton("초기화") { _, _ ->
                settings.reset()
                ui.refresh()
            }.show()
    }

    // ---------------------------------------------------------------- 진단 로그

    private fun shareReport() {
        scope.launch {
            // 인텐트로 넘길 수 있는 크기를 넘지 않게 앞부분(기기 정보)과 최근 로그를 남긴다
            val report = withContext(Dispatchers.IO) { Diagnostics.report(applicationContext) }
            val text = if (report.length <= MAX_SHARE) report
            else report.take(MAX_SHARE / 2) + "\n…(중간 생략)…\n" + report.takeLast(MAX_SHARE / 2)
            val send = Intent(Intent.ACTION_SEND).setType("text/plain")
                .putExtra(Intent.EXTRA_SUBJECT, "LensBridge 진단 로그").putExtra(Intent.EXTRA_TEXT, text)
            startActivity(Intent.createChooser(send, "진단 로그 공유"))
        }
    }

    private fun saveReport() {
        val name = "LensBridge-log-" + SimpleDateFormat("yyyyMMdd-HHmmss", Locale.US).format(Date()) + ".txt"
        val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).addCategory(Intent.CATEGORY_OPENABLE)
            .setType("text/plain").putExtra(Intent.EXTRA_TITLE, name)
        try {
            @Suppress("DEPRECATION") // androidx 없이 쓰는 방법
            startActivityForResult(intent, REQ_SAVE)
        } catch (e: ActivityNotFoundException) {
            Toast.makeText(this, "저장할 수 있는 파일 앱이 없습니다", Toast.LENGTH_SHORT).show()
        }
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        val uri: Uri = data?.data ?: return
        if (requestCode != REQ_SAVE || resultCode != RESULT_OK) return
        scope.launch {
            val saved = withContext(Dispatchers.IO) {
                runCatching {
                    contentResolver.openOutputStream(uri, "wt")!!.use {
                        it.write(Diagnostics.report(applicationContext).toByteArray())
                    }
                }
            }
            Toast.makeText(this@SettingsActivity,
                if (saved.isSuccess) "저장했습니다" else "저장하지 못했습니다: ${saved.exceptionOrNull()?.message}",
                Toast.LENGTH_SHORT).show()
        }
    }

    companion object {
        private const val REQ_SAVE = 10
        private const val MAX_SHARE = 100_000
    }
}
