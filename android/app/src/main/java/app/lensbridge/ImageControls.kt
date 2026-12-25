package app.lensbridge

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import kotlin.math.abs
import kotlin.math.ln
import kotlin.math.roundToInt
import org.json.JSONArray
import org.json.JSONObject

/** 화이트밸런스. LOCK은 자동으로 맞춘 지금 색을 그대로 붙잡아 둔다. */
enum class WhiteBalance(val wire: String, val label: String, val cameraMode: Int) {
    AUTO("auto", "자동", CameraMetadata.CONTROL_AWB_MODE_AUTO),
    LOCK("lock", "고정", CameraMetadata.CONTROL_AWB_MODE_AUTO),
    INCANDESCENT("incandescent", "백열등", CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT),
    FLUORESCENT("fluorescent", "형광등", CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT),
    DAYLIGHT("daylight", "맑은 날", CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT),
    CLOUDY("cloudy", "흐린 날", CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT);

    companion object {
        fun fromWire(value: String?): WhiteBalance? = entries.firstOrNull { it.wire == value }
    }
}

/** 지금 카메라가 할 수 있는 조정. 물리 렌즈를 고정해도 요청은 논리 카메라가 받으므로 논리 카메라 기준이다. */
data class ControlSupport(
    val whiteBalance: Set<WhiteBalance> = setOf(WhiteBalance.AUTO),
    val evMin: Float = 0f, val evMax: Float = 0f, val evStep: Float = 0f,
    val manual: Boolean = false,
    val isoMin: Int = 0, val isoMax: Int = 0,
    val exposureMinNs: Long = 0, val exposureMaxNs: Long = 0,
    val flash: Boolean = false,
) {
    val hasEv: Boolean get() = evStep > 0f && evMax > evMin

    /** 고를 수 있는 셔터 속도 (1/n초의 n). 한 프레임보다 길면 FPS가 떨어지므로 뺀다. */
    fun shutters(fps: Int): List<Int> =
        SHUTTERS.filter { it >= fps && 1_000_000_000L / it in exposureMinNs..exposureMaxNs }
            .ifEmpty { listOf(fps.coerceAtLeast(1)) }

    fun isos(): List<Int> = (listOf(isoMin) + ISOS.filter { it in isoMin..isoMax } + isoMax).distinct().sorted()

    /** capabilities 메시지에 넣는다. OBS 플러그인이 읽기 쉽게 스칼라 값으로도 준다. */
    fun putTo(o: JSONObject) {
        o.put("whiteBalance", JSONArray(whiteBalance.map { it.wire }))
        o.put("wbModes", whiteBalance.joinToString(",") { it.wire })
        if (hasEv) o.put("evMin", evMin.toDouble()).put("evMax", evMax.toDouble()).put("evStep", evStep.toDouble())
        o.put("manualExposure", manual)
        if (manual) o.put("isoMin", isoMin).put("isoMax", isoMax)
            .put("exposureMinNs", exposureMinNs).put("exposureMaxNs", exposureMaxNs)
        o.put("flash", flash)
    }

    companion object {
        private val SHUTTERS = listOf(24, 25, 30, 40, 48, 50, 60, 80, 100, 120, 160, 200, 240, 320, 400, 500, 640,
            800, 1000, 1600, 2000, 4000, 8000)
        private val ISOS = listOf(50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000,
            2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800)

        fun of(c: CameraCharacteristics): ControlSupport {
            val awb = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: IntArray(0)
            val awbLock = c.get(CameraCharacteristics.CONTROL_AWB_LOCK_AVAILABLE) == true
            val modes = WhiteBalance.entries.filter {
                when (it) {
                    WhiteBalance.AUTO -> true
                    WhiteBalance.LOCK -> awbLock
                    else -> it.cameraMode in awb
                }
            }.toSet()
            val evRange = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)
            val step = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.toFloat()
                ?.takeIf { it.isFinite() && it > 0f } ?: 0f
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val iso = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)
            val exposure = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            val manual = iso != null && exposure != null &&
                CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR in caps
            return ControlSupport(
                whiteBalance = modes,
                evMin = (evRange?.lower ?: 0) * step, evMax = (evRange?.upper ?: 0) * step, evStep = step,
                manual = manual,
                isoMin = iso?.lower ?: 0, isoMax = iso?.upper ?: 0,
                exposureMinNs = exposure?.lower ?: 0, exposureMaxNs = exposure?.upper ?: 0,
                flash = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true,
            )
        }
    }
}

/**
 * 화면 조정: 화이트밸런스, 밝기(노출 보정), 수동 노출, 플래시.
 * 폰 화면과 OBS 양쪽에서 바꾸며 마지막에 바꾼 쪽이 이긴다. 렌즈·해상도를 바꿔도 이어 간다.
 */
data class ImageControls(
    val whiteBalance: WhiteBalance = WhiteBalance.AUTO,
    val ev: Float = 0f,
    val manual: Boolean = false,
    val iso: Int = 400,
    /** 셔터 속도: 1/n초의 n */
    val shutter: Int = 60,
    val torch: Boolean = false,
) {
    /** PC가 보낸 메시지에 들어 있는 항목만 바꾼다. 이상한 값은 버린다. */
    fun patched(o: JSONObject): ImageControls = copy(
        whiteBalance = WhiteBalance.fromWire(o.optString("wb")) ?: whiteBalance,
        ev = if (o.has("ev")) o.optDouble("ev").toFloat().takeIf { it.isFinite() }?.coerceIn(-20f, 20f) ?: ev else ev,
        manual = o.optBoolean("manual", manual),
        iso = o.optInt("iso", iso).coerceIn(1, 1_000_000),
        shutter = o.optInt("shutter", shutter).coerceIn(1, 1_000_000),
        torch = o.optBoolean("torch", torch),
    )

    /** 이 카메라·FPS에서 쓸 수 있는 값으로 맞춘다. */
    fun coerced(s: ControlSupport, fps: Int): ImageControls {
        val shutters = s.shutters(fps)
        return copy(
            whiteBalance = whiteBalance.takeIf { it in s.whiteBalance } ?: WhiteBalance.AUTO,
            ev = if (s.hasEv) ev.coerceIn(s.evMin, s.evMax) else 0f,
            manual = manual && s.manual,
            iso = if (s.manual) iso.coerceIn(s.isoMin, s.isoMax) else iso,
            shutter = if (s.manual) shutter.coerceIn(shutters.first(), shutters.last()) else shutter,
            torch = torch && s.flash,
        )
    }

    /** 수동으로 바꿀 때 지금 밝기에서 이어지도록 자동 노출이 쓰던 값으로 시작한다. */
    fun seeded(autoIso: Int, autoExposureNs: Long, s: ControlSupport, fps: Int): ImageControls {
        if (autoIso <= 0 || autoExposureNs <= 0) return this
        val want = 1e9 / autoExposureNs
        val n = s.shutters(fps).minByOrNull { abs(ln(it / want)) } ?: return this
        // 셔터를 맞추면서 달라진 만큼 ISO로 메운다
        return copy(iso = (autoIso * (n / want)).roundToInt().coerceAtLeast(1), shutter = n)
    }

    fun toJson(): JSONObject = JSONObject()
        .put("wb", whiteBalance.wire).put("ev", ev.toDouble()).put("manual", manual)
        .put("iso", iso).put("shutter", shutter).put("torch", torch)

    /** 기본값에서 바꾼 것이 있는가 (폰 화면의 버튼 색). */
    val changed: Boolean get() = whiteBalance != WhiteBalance.AUTO || abs(ev) > 0.01f || manual || torch
}
