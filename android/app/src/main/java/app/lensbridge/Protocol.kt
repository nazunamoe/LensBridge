package app.lensbridge

import org.json.JSONObject

/** 전송 프로토콜 v1 상수. docs/protocol.md 와 같이 유지할 것. */
object Protocol {
    const val VERSION = 1
    const val SOCKET_NAME = "lensbridge"

    const val CH_CONTROL = 0x43 // 'C'
    const val CH_VIDEO = 0x56 // 'V'
    const val CH_META = 0x4D // 'M'
    const val CH_AUDIO = 0x41 // 'A'

    const val FLAG_CONFIG = 1L shl 63
    const val FLAG_KEYFRAME = 1L shl 62
    const val PTS_MASK = (1L shl 62) - 1

    const val HEADER_SIZE = 12
}

/** 사용자가 고르는 안정화 모드. 와이어 값은 소문자 문자열. */
enum class StabilizationMode(val wire: String) {
    OFF("off"),
    OIS("ois"),
    PREVIEW("preview"),
    VIDEO("video");

    companion object {
        fun fromWire(value: String?): StabilizationMode =
            entries.firstOrNull { it.wire == value } ?: PREVIEW
    }
}

/** PC가 보낸 start 메시지를 파싱한 스트림 설정. */
data class StreamConfig(
    val cameraId: String = "0",
    val width: Int = 1920,
    val height: Int = 1080,
    val fps: Int = 30,
    val codec: String = "hevc",
    val bitrateKbps: Int = 30_000,
    val stabilization: StabilizationMode = StabilizationMode.PREVIEW,
    /**
     * Camera2 문서는 OIS와 비디오 안정화를 동시에 켜면 서로 간섭할 수 있으니
     * 둘 중 하나만 켜기를 권한다. 기기마다 결과가 달라서 Phase 0에서 비교하도록 옵션으로 둔다.
     */
    val oisWithEis: Boolean = true,
    val hdr: Boolean = false,
    /** 줌 배율. 논리 카메라에서는 배율에 따라 폰이 광각/메인/망원 렌즈를 알아서 바꾼다. */
    val zoom: Float = 1.0f,
    /** 논리 카메라 안의 특정 물리 렌즈로 고정 (null = 자동). */
    val physicalCameraId: String? = null,
) {
    val isHevc: Boolean get() = codec.equals("hevc", ignoreCase = true) || codec.equals("h265", ignoreCase = true)

    fun toJson(): JSONObject = JSONObject()
        .put("cameraId", cameraId)
        .put("width", width)
        .put("height", height)
        .put("fps", fps)
        .put("codec", if (isHevc) "hevc" else "h264")
        .put("bitrateKbps", bitrateKbps)
        .put("stabilization", stabilization.wire)
        .put("oisWithEis", oisWithEis)
        .put("hdr", hdr)
        .put("zoom", zoom.toDouble())
        .put("physicalCameraId", physicalCameraId ?: JSONObject.NULL)

    companion object {
        fun fromJson(o: JSONObject): StreamConfig {
            val d = StreamConfig()
            return StreamConfig(
                cameraId = o.optString("cameraId", d.cameraId),
                width = o.optInt("width", d.width),
                height = o.optInt("height", d.height),
                fps = o.optInt("fps", d.fps).coerceIn(1, 240),
                codec = o.optString("codec", d.codec),
                bitrateKbps = o.optInt("bitrateKbps", d.bitrateKbps).coerceIn(500, 200_000),
                stabilization = StabilizationMode.fromWire(o.optString("stabilization", d.stabilization.wire)),
                oisWithEis = o.optBoolean("oisWithEis", d.oisWithEis),
                hdr = o.optBoolean("hdr", d.hdr),
                zoom = o.optDouble("zoom", 1.0).toFloat().coerceIn(0.1f, 100f),
                physicalCameraId = o.optString("physicalCameraId", "")
                    .takeIf { it.isNotEmpty() && it != "null" },
            )
        }
    }
}
