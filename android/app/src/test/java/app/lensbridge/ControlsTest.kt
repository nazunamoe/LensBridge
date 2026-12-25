package app.lensbridge

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.os.Looper
import android.util.Range
import android.util.Rational
import android.view.View
import android.view.ViewGroup
import android.widget.TextView
import java.io.File
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.Robolectric
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.shadows.ShadowCameraCharacteristics

/** 화면 조정(화이트밸런스·밝기·수동 노출·플래시): 값 계산과 폰 화면의 조정 판. */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [34], qualifiers = "w411dp-h914dp-xhdpi")
class ControlsTest {

    private val context: Context = RuntimeEnvironment.getApplication()

    private fun back(): ControlSupport {
        val c = ShadowCameraCharacteristics.newCameraCharacteristics()
        shadowOf(c).apply {
            set(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES, intArrayOf(0, 1, 2, 3, 5, 6))
            set(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE, true)
            set(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE, Range(-6, 6))
            set(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP, Rational(1, 3))
            set(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES,
                intArrayOf(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR))
            set(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE, Range(50, 6400))
            set(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE, Range(50_000L, 1_000_000_000L))
            set(CameraCharacteristics.FLASH_INFO_AVAILABLE, true)
        }
        return ControlSupport.of(c)
    }

    @Test
    fun supportAndLimits() {
        val s = back()
        assertEquals(WhiteBalance.entries.toSet(), s.whiteBalance)
        assertEquals(2f, s.evMax, 0.001f)
        assertEquals(30, s.shutters(30).first())
        assertEquals(60, s.shutters(60).first()) // 60fps에서 1/30초는 쓸 수 없다
        val c = ImageControls(ev = 9f, manual = true, iso = 99_999, shutter = 30, torch = true).coerced(s, 60)
        assertEquals(ImageControls(ev = 2f, manual = true, iso = 6400, shutter = 60, torch = true), c)

        // 아무것도 지원하지 않는 카메라(전면 등)
        val none = ControlSupport.of(ShadowCameraCharacteristics.newCameraCharacteristics())
        assertFalse(none.manual || none.flash || none.hasEv)
        val d = ImageControls(WhiteBalance.DAYLIGHT, 1f, true, 200, 100, true).coerced(none, 30)
        assertFalse(d.changed)
    }

    @Test
    fun messagesAndSeeding() {
        val c = ImageControls(iso = 200, shutter = 120)
        assertEquals(c.copy(whiteBalance = WhiteBalance.LOCK), c.patched(JSONObject("""{"type":"setControls","wb":"lock"}""")))
        assertEquals(c, c.patched(JSONObject("""{"wb":"이상한값","ev":"x"}""")))
        val full = ImageControls(WhiteBalance.CLOUDY, -1f, true, 800, 250, true)
        assertEquals(full, ImageControls().patched(full.toJson()))

        // 자동 노출이 ISO 100, 1/118초였으면 1/120초로 두고 ISO를 그만큼 올린다
        val seeded = c.seeded(100, 8_474_576, back(), 30)
        assertEquals(120, seeded.shutter)
        assertEquals(102, seeded.iso)
    }

    private fun views(v: View): List<View> =
        listOf(v) + if (v is ViewGroup) (0 until v.childCount).flatMap { views(v.getChildAt(it)) } else emptyList()

    private fun shot(root: View, name: String) {
        val bitmap = Bitmap.createBitmap(root.width, root.height, Bitmap.Config.ARGB_8888)
        root.draw(Canvas(bitmap))
        val dir = File("build/screenshots").apply { mkdirs() }
        File(dir, "$name.png").outputStream().use { bitmap.compress(Bitmap.CompressFormat.PNG, 100, it) }
    }

    private fun idle() = repeat(10) {
        shadowOf(Looper.getMainLooper()).idle()
        Thread.sleep(20)
    }

    /** 실제 미리보기 화면에서 조정 판을 연다. 세션은 흉내 낸 값만 준다. */
    private fun onMainScreen(block: (MainActivity, StreamSession) -> Unit) {
        val session = StreamSession(context) {}
        try {
            session.lens.value = StreamSession.LensState(id = "0", active = "2", zoom = 1f, min = 0.6f, max = 10f,
                ready = true, settings = StreamConfig(height = 1080, fps = 30))
            session.controlState.value = StreamSession.ControlState(ImageControls(), back(), 30)
            StreamService.active.value = session
            val main = Robolectric.buildActivity(MainActivity::class.java).setup().get()
            idle()
            views(main.window.decorView).first { it.contentDescription == "화면 조정" }.performClick()
            idle()
            block(main, session)
        } finally {
            StreamService.active.value = null
            session.shutdown()
        }
    }

    @Test
    fun panelFollowsSession() = onMainScreen { main, session ->
        val root = main.window.decorView
        fun shown(text: String) = views(root).any { it is TextView && it.isShown && it.text.contains(text) }
        shot(root, "controls-auto")
        assertTrue(shown("화이트밸런스") && shown("0 EV") && shown("셔터 속도와 ISO"))
        assertFalse(shown("1/60초"))

        // OBS에서 바꾼 것처럼 세션 값이 바뀌면 판도 따라간다
        session.controlState.value = StreamSession.ControlState(
            ImageControls(WhiteBalance.LOCK, 0f, true, 160, 120, true), back(), 30)
        idle()
        shot(root, "controls-manual")
        assertTrue(shown("1/120초") && shown("160") && shown("수동 노출 중에는 쓰지 않음"))
        assertTrue(views(root).any { it.contentDescription == "화이트밸런스 고정, 선택됨" })

        session.controlState.value = StreamSession.ControlState(
            ImageControls(), ControlSupport(), 30)
        idle()
        shot(root, "controls-unsupported")
        assertTrue(shown("이 렌즈는 플래시가 없습니다") && !shown("맑은 날"))

        // 송출이 끝나면 닫힌다
        session.controlState.value = StreamSession.ControlState()
        idle()
        assertFalse(shown("화이트밸런스"))
    }

    @Test
    @Config(qualifiers = "w914dp-h411dp-land-xhdpi")
    fun panelInLandscape() = onMainScreen { main, session ->
        session.controlState.value = StreamSession.ControlState(ImageControls(ev = 1f), back(), 30)
        idle()
        shot(main.window.decorView, "controls-landscape")
    }

    @Test
    fun panelSendsChanges() {
        val activity = Robolectric.buildActivity(android.app.Activity::class.java).setup().get()
        var value = ImageControls()
        lateinit var panel: ControlsPanel
        panel = ControlsPanel(activity, change = {
            value = it(value)
            panel.render(StreamSession.ControlState(value, back(), 30))
        }, close = {})
        activity.setContentView(panel)
        panel.render(StreamSession.ControlState(value, back(), 30))
        fun tap(prefix: String) = views(panel).first { it.contentDescription?.startsWith(prefix) == true }.performClick()
        tap("화이트밸런스 고정")
        tap("수동 노출")
        tap("플래시")
        assertEquals(ImageControls(WhiteBalance.LOCK, 0f, true, 400, 60, true), value)
        views(panel).first { it is TextView && it.text.toString() == "초기화" }.performClick()
        assertFalse(value.changed)
    }
}
