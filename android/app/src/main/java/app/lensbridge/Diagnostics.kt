package app.lensbridge

import android.content.Context
import android.os.Build
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject

/** 기능 탐지 결과(capabilities JSON)를 사람이 읽을 수 있게 묶은 것. 화면과 진단 보고서가 같이 쓴다. */
data class CapabilitySection(val title: String, val rows: List<Pair<String, String>>)

object Diagnostics {

    fun sections(caps: JSONObject): List<CapabilitySection> {
        val out = mutableListOf<CapabilitySection>()
        val device = caps.optJSONObject("device") ?: JSONObject()
        val app = caps.optJSONObject("app") ?: JSONObject()
        out += CapabilitySection("기기", listOf(
            "모델" to "${device.optString("manufacturer")} ${device.optString("model")}",
            "Android" to "${device.optString("release")} (SDK ${device.optInt("sdk")})",
            "앱 버전" to app.optString("versionName"),
        ))
        for (c in caps.optJSONArray("cameras").objects()) {
            val physical = c.optString("physicalOf")
            val rows = mutableListOf<Pair<String, String>>()
            if (c.has("fovH")) rows += "화각" to "%.0f° · %dmm 환산".format(c.optDouble("fovH"), c.optInt("focal35"))
            else if (c.has("focalLength")) rows += "초점거리" to "%.1f mm".format(c.optDouble("focalLength"))
            rows += "광학 보정 (OIS)" to yes(c.optBoolean("ois"))
            rows += "전자 보정 (EIS)" to c.optJSONArray("videoStabilization").strings().mapNotNull {
                when (it) { "on" -> "비디오"; "preview" -> "프리뷰"; "off" -> null; else -> it }
            }.joinToString(", ").ifEmpty { "없음" }
            val size = c.optJSONArray("sizes")?.optJSONArray(0)
            if (size != null) rows += "최대 영상 크기" to "${size.optInt(0)}×${size.optInt(1)}"
            val fps = c.optJSONArray("fpsRanges")
            if (fps != null && fps.length() > 0) rows += "최대 FPS" to "${(0 until fps.length()).maxOf { fps.getJSONArray(it).optInt(1) }}"
            rows += "색 공간" to c.optJSONArray("colorModes").strings()
                .mapNotNull { ColorMode.fromWire(it)?.label }.joinToString(", ").ifEmpty { "BT.709" }
            if (c.has("zoomMax")) rows += "줌 범위" to "%.1f× ~ %.1f×".format(c.optDouble("zoomMin"), c.optDouble("zoomMax"))
            val flicker = c.optJSONArray("antiFlicker").strings()
            if (flicker.isNotEmpty()) rows += "깜빡임 방지" to flicker.joinToString(", ")
            if (physical.isEmpty()) {
                rows += "화이트밸런스" to c.optJSONArray("whiteBalance").strings()
                    .mapNotNull { WhiteBalance.fromWire(it)?.label }.joinToString(", ")
                rows += "밝기 조절" to if (c.has("evMin")) "%+.1f ~ %+.1f EV".format(c.optDouble("evMin"), c.optDouble("evMax")) else "없음"
                rows += "수동 노출" to if (c.optBoolean("manualExposure")) "ISO ${c.optInt("isoMin")} ~ ${c.optInt("isoMax")}" else "없음"
                rows += "플래시" to yes(c.optBoolean("flash"))
            }
            out += CapabilitySection(cameraTitle(c, physical), rows)
        }
        val encoders = caps.optJSONArray("encoders").objects().filter { it.optBoolean("hardware") }
        if (encoders.isNotEmpty()) out += CapabilitySection("하드웨어 인코더", encoders.map {
            (if (it.optString("mime").contains("hevc")) "HEVC" else "H.264") to
                "최대 ${it.optInt("maxWidth")}×${it.optInt("maxHeight")}" +
                (if (it.optBoolean("main10")) " · 10비트" else "") + "\n${it.optString("name")}"
        })
        return out
    }

    private fun cameraTitle(c: JSONObject, physicalOf: String): String {
        val facing = when (c.optString("facing")) { "back" -> "후면"; "front" -> "전면"; else -> "외부" }
        val kind = if (c.has("focal35")) c.optInt("focal35").let {
            if (it < 20) " 초광각" else if (it <= 35) " 기본" else " 망원"
        } else ""
        return if (physicalOf.isNotEmpty()) "$facing$kind 렌즈 (ID ${c.optString("id")})"
        else "$facing 카메라 (ID ${c.optString("id")})" + if (c.optBoolean("logical")) " · 자동 렌즈" else ""
    }

    private fun yes(b: Boolean) = if (b) "지원" else "없음"

    fun capabilityText(caps: JSONObject): String = sections(caps).joinToString("\n\n") { s ->
        "[${s.title}]\n" + s.rows.joinToString("\n") { "${it.first}: ${it.second.replace("\n", " ")}" }
    }

    /** 문제를 알릴 때 보낼 보고서: 기기·설정·기능·최근 로그. 사용자가 직접 공유하거나 저장할 때만 만든다. */
    fun report(context: Context): String {
        val s = AppSettings(context)
        val state = StreamService.active.value?.lens?.value
        val caps = runCatching { capabilityText(CapabilityProbe(context).probe()) }
            .getOrElse { "기능 탐지 실패: ${it.message}" }
        val logs = DiagLog.since(-1, 0).joinToString("\n") { it.text }
        return """
            |LensBridge 진단 보고서
            |만든 시각: ${SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())}
            |펌웨어: ${Build.DISPLAY}
            |
            |[설정]
            |깜빡임 방지: ${s.antiFlicker.label}
            |색 공간: ${s.color?.label ?: "OBS 설정 따름"}
            |색 범위: ${s.range?.label ?: "OBS 설정 따름"}
            |미리보기: ${if (s.preview) "켬" else "끔"}
            |자동 검은 화면: ${if (s.blackoutMinutes == 0) "안 함" else "${s.blackoutMinutes}분"}
            |
            |[송출]
            |상태: ${StreamService.state.value}
            |설정: ${state?.settings?.toJson() ?: "없음"}
        """.trimMargin() + "\n\n$caps\n\n[최근 로그]\n$logs\n"
    }

    private fun JSONArray?.objects(): List<JSONObject> =
        if (this == null) emptyList() else (0 until length()).mapNotNull { optJSONObject(it) }

    private fun JSONArray?.strings(): List<String> =
        if (this == null) emptyList() else (0 until length()).map { optString(it) }
}
