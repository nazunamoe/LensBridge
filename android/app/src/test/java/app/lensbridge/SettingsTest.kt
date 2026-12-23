package app.lensbridge

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.util.SizeF
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Looper
import android.util.Range
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowCameraCharacteristics

/** 설정 화면을 실제로 띄워 눌러 보고, 화면을 build/screenshots 에 남긴다 (CI가 올려 준다). */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-xhdpi")
class SettingsTest {

    private val context: Context = RuntimeEnvironment.getApplication()
    private val settings = AppSettings(context)

    @Before
    fun fakeCamera() {
        val c = ShadowCameraCharacteristics.newCameraCharacteristics()
        shadowOf(c).apply {
            set(CameraCharacteristics.LENS_FACING, CameraMetadata.LENS_FACING_BACK)
            set(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION, intArrayOf(0, 1))
            set(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES, intArrayOf(0, 1, 2))
            set(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES, intArrayOf(0, 1, 2, 3))
            set(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES, arrayOf(Range(30, 30), Range(60, 60)))
            set(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE, Range(0.6f, 10f))
            set(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS, floatArrayOf(6.7f))
            set(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE, SizeF(9.8f, 7.3f))
        }
        shadowOf(context.getSystemService(CameraManager::class.java)).addCamera("0", c)
    }

    private fun <T : Activity> launch(type: Class<T>): T {
        val activity = Robolectric.buildActivity(type).setup().get()
        idle()
        return activity
    }

    /** IO 스레드 작업이 끝나 메인 스레드로 돌아올 때까지 */
    private fun idle() = repeat(20) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(25)
    }

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    /** contentDescription이나 글자가 prefix로 시작하는, 눌리는 뷰 */
    private fun Activity.clickable(prefix: String): View {
        val all = views(window.decorView)
        return all.firstOrNull { it.isClickable && it.contentDescription?.startsWith(prefix) == true }
            ?: all.firstOrNull { it is TextView && it.text.startsWith(prefix) }.let { v ->
                generateSequence(v) { it.parent as? View }.firstOrNull { it.isClickable }
            } ?: error("'$prefix' 없음")
    }

    private fun Activity.hasText(text: String) = views(window.decorView).any { it is TextView && it.text.contains(text) }

    /** 스크롤 안쪽까지 전체를 한 장으로 */
    private fun shot(activity: Activity, name: String, full: Boolean = true) {
        val root = activity.window.decorView
        val w = root.width
        var h = root.height
        if (full) {
            root.measure(View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                View.MeasureSpec.makeMeasureSpec(FULL_HEIGHT, View.MeasureSpec.EXACTLY))
            root.layout(0, 0, w, FULL_HEIGHT)
            h = FULL_HEIGHT
        }
        val bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    @Test
    fun tappingChangesAndSavesSettings() {
        val a = launch(SettingsActivity::class.java)
        shot(a, "settings-default")

        a.clickable("깜빡임 방지 60 Hz").performClick()
        assertEquals(AntiFlicker.HZ60, settings.antiFlicker)

        assertTrue(settings.preview)
        a.clickable("미리보기,").performClick()
        assertFalse(settings.preview)

        a.clickable("자동으로 화면 가리기 5분").performClick()
        assertEquals(5, settings.blackoutMinutes)

        a.clickable("정보 표시,").performClick()
        assertTrue(settings.infoOverlay)

        assertNull(settings.color)
        a.clickable("BT.709,").performClick()
        assertEquals(ColorMode.BT709, settings.color)
        a.clickable("색 범위 Full").performClick()
        assertEquals(ColorRange.FULL, settings.range)
        a.clickable("OBS 설정 따름,").performClick()
        assertNull(settings.color)
        shot(a, "settings-changed")
    }

    @Test
    fun unsupportedHdrIsBlockedWithReason() {
        val a = launch(SettingsActivity::class.java)
        val hlg = a.clickable("BT.2020 HLG")
        assertFalse(hlg.isEnabled)
        assertTrue(a.hasText("이 렌즈는 BT.2020 HLG 촬영을 지원하지 않습니다"))
        assertNotNull(ColorSupport.whyNot(context, "0", null, ColorMode.HLG))
        assertNull(ColorSupport.whyNot(context, "0", null, ColorMode.BT709))
    }

    @Test
    fun resetRestoresDefaultsButKeepsInternalRecords() {
        settings.prefs.edit().putBoolean("askedMicrophone", true).commit()
        settings.antiFlicker = AntiFlicker.HZ50
        settings.color = ColorMode.HLG
        settings.blackoutMinutes = 10
        settings.reset()
        assertEquals(AntiFlicker.AUTO, settings.antiFlicker)
        assertNull(settings.color)
        assertEquals(0, settings.blackoutMinutes)
        assertTrue(settings.prefs.getBoolean("askedMicrophone", false))
    }

    @Test
    fun capabilityScreenShowsCamera() {
        val a = launch(CapabilityActivity::class.java)
        shot(a, "capability")
        assertTrue(a.hasText("후면 카메라 (ID 0)"))
        assertTrue(a.hasText("비디오, 프리뷰"))
        assertTrue(Diagnostics.report(context).contains("[최근 로그]"))
    }

    @Test
    fun mainScreenOpensSettingsAndHidesPreview() {
        settings.preview = false
        val a = launch(MainActivity::class.java)
        assertTrue(a.hasText("미리보기를 꺼 두었습니다"))
        shot(a, "main-preview-off", full = false)
        views(a.window.decorView).first { it is TextView && it.text.toString() == "설정" }.performClick()
        val next: Intent = shadowOf(a).nextStartedActivityForResult?.intent ?: shadowOf(a).nextStartedActivity
        assertEquals(SettingsActivity::class.java.name, next.component?.className)
    }

    /** 송출 중인 세션을 흉내 내어 정보 표시와 "지금 보내는 색"을 본다. */
    @Test
    fun infoOverlayWhileStreaming() {
        settings.infoOverlay = true
        val session = StreamSession(context) {}
        try {
            session.lens.value = StreamSession.LensState(id = "0", active = "2", zoom = 1f, min = 0.6f, max = 10f,
                ready = true, settings = StreamConfig(height = 1080, fps = 60, color = ColorMode.HLG))
            session.stats.value = StreamSession.Stats(fps = 59.9f, mbps = 24.6f, phoneMs = 31, totalMs = 58,
                tempC = 36.4f, battery = 82, charging = true, ois = true, eis = "preview")
            StreamService.active.value = session
            val main = launch(MainActivity::class.java)
            shot(main, "main-info", full = false)
            for (t in listOf("60 fps", "BT.2020 HLG", "OBS까지 58 ms", "OIS + 프리뷰 EIS", "36.4°C"))
                assertTrue(t, main.hasText(t))

            val s = launch(SettingsActivity::class.java)
            assertTrue(s.hasText("BT.2020 HLG · Limited"))
            session.colorNote.value = "BT.2020 HLG은(는) HEVC에서만 됩니다 · BT.709로 보냅니다"
            idle()
            assertTrue(s.hasText("HEVC에서만"))
            shot(s, "settings-note", full = false)
        } finally {
            StreamService.active.value = null
            session.shutdown()
        }
    }

    /** 가로 화면·큰 글자에서도 잘리지 않는지 눈으로 볼 수 있게 남긴다. */
    @Test
    @Config(qualifiers = "w914dp-h411dp-land-xhdpi")
    fun landscape() = shot(launch(SettingsActivity::class.java), "settings-landscape")

    @Test
    fun largeFont() {
        RuntimeEnvironment.setFontScale(1.5f)
        shot(launch(SettingsActivity::class.java), "settings-large-font")
    }

    /** 설정 화면이 뒤의 미리보기를 멈추지 않으려면(=OBS 영상이 끊기지 않으려면) 창이 반투명으로 선언돼 있어야 한다. */
    @Test
    fun panelsKeepPreviewAliveBehind() {
        for (type in listOf(SettingsActivity::class.java, CapabilityActivity::class.java)) {
            val a = launch(type)
            val attrs = a.obtainStyledAttributes(intArrayOf(android.R.attr.windowIsTranslucent))
            assertTrue(attrs.getBoolean(0, false))
            attrs.recycle()
        }
    }

    @Test
    fun colorMessageParsing() {
        assertEquals(ColorMode.PQ, StreamConfig.fromJson(JSONObject("""{"color":"pq"}""")).color)
        assertEquals(ColorMode.HLG, StreamConfig.fromJson(JSONObject("""{"hdr":true}""")).color) // 예전 플러그인
        assertEquals(ColorMode.BT709, StreamConfig.fromJson(JSONObject("""{"color":"bt709","hdr":true}""")).color)
        assertEquals(ColorMode.BT709, StreamConfig.fromJson(JSONObject("""{"color":"이상한값"}""")).color)
        val full = StreamConfig.fromJson(JSONObject("""{"range":"full"}"""))
        assertEquals(ColorRange.FULL, full.range)
        assertEquals(full, StreamConfig.fromJson(full.toJson()))
    }

    companion object {
        private const val FULL_HEIGHT = 3600
    }
}
