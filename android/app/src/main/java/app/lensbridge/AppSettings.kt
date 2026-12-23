package app.lensbridge

import android.content.Context
import android.content.SharedPreferences
import android.hardware.camera2.CameraMetadata

/** 형광등·LED 조명 깜빡임(줄무늬) 방지. 한국은 60 Hz 전원을 쓴다. */
enum class AntiFlicker(val key: String, val label: String, val cameraMode: Int) {
    AUTO("auto", "자동", CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_AUTO),
    HZ60("60", "60 Hz", CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_60HZ),
    HZ50("50", "50 Hz", CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_50HZ),
    OFF("off", "끔", CameraMetadata.CONTROL_AE_ANTIBANDING_MODE_OFF),
}

/**
 * 폰에 저장하는 설정. 설정 화면이 쓰고, 미리보기 화면과 송출 세션이 읽는다.
 * 해상도·FPS·비트레이트처럼 OBS가 정하는 값은 여기에 두지 않는다 (둘이 다르면 헷갈리므로).
 * 색만 예외로, 기본은 "OBS 설정 따름"(null)이고 폰에서 고르면 폰 값이 이긴다.
 */
class AppSettings(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("lensbridge", Context.MODE_PRIVATE)

    var antiFlicker: AntiFlicker
        get() = prefs.getString(ANTI_FLICKER, null).let { v -> AntiFlicker.entries.firstOrNull { it.key == v } } ?: AntiFlicker.AUTO
        set(v) = prefs.edit().putString(ANTI_FLICKER, v.key).apply()

    /** null이면 OBS 설정을 따른다. */
    var color: ColorMode?
        get() = ColorMode.fromWire(prefs.getString(COLOR, null))
        set(v) = prefs.edit().putString(COLOR, v?.wire).apply()

    /** null이면 OBS 설정을 따른다. */
    var range: ColorRange?
        get() = ColorRange.fromWire(prefs.getString(RANGE, null))
        set(v) = prefs.edit().putString(RANGE, v?.wire).apply()

    var preview: Boolean
        get() = prefs.getBoolean(PREVIEW, true)
        set(v) = prefs.edit().putBoolean(PREVIEW, v).apply()

    /** 송출 중 이 시간(분) 동안 화면을 만지지 않으면 검은 화면으로. 0이면 안 함. */
    var blackoutMinutes: Int
        get() = prefs.getInt(BLACKOUT, 0).takeIf { it in BLACKOUT_CHOICES } ?: 0
        set(v) = prefs.edit().putInt(BLACKOUT, v).apply()

    var infoOverlay: Boolean
        get() = prefs.getBoolean(INFO, false)
        set(v) = prefs.edit().putBoolean(INFO, v).apply()

    var statusBar: Boolean
        get() = prefs.getBoolean(STATUS_BAR, false)
        set(v) = prefs.edit().putBoolean(STATUS_BAR, v).apply()

    /** 설정 화면에서 바꾸는 값만 지운다 (권한을 물었는지, 렌즈별 미리보기 기록 같은 내부 기록은 남긴다). */
    fun reset() {
        prefs.edit().apply { USER_KEYS.forEach { remove(it) } }.apply()
    }

    companion object {
        const val ANTI_FLICKER = "antiFlicker"
        const val COLOR = "colorMode"
        const val RANGE = "colorRange"
        const val PREVIEW = "previewEnabled"
        const val BLACKOUT = "blackoutMinutes"
        const val INFO = "infoOverlay"
        const val STATUS_BAR = "showStatusBar"
        private val USER_KEYS = listOf(ANTI_FLICKER, COLOR, RANGE, PREVIEW, BLACKOUT, INFO, STATUS_BAR)
        val BLACKOUT_CHOICES = listOf(0, 1, 3, 5, 10)
    }
}
