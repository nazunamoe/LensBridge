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
    val color: ColorMode = ColorMode.BT709,
    val range: ColorRange = ColorRange.LIMITED,
    /** 줌 배율. 논리 카메라에서는 배율에 따라 폰이 광각/메인/망원 렌즈를 알아서 바꾼다. */
    val zoom: Float = 1.0f,
    /** 논리 카메라 안의 특정 물리 렌즈로 고정 (null = 자동). */
    val physicalCameraId: String? = null,
) {
    val isHevc: Boolean get() = codec.equals("hevc", ignoreCase = true) || codec.equals("h265", ignoreCase = true)

    val hdr: Boolean get() = color.isHdr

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
        .put("color", color.wire)
        .put("range", range.wire)
        .put("zoom", zoom.toDouble())
        .put("physicalCameraId", physicalCameraId ?: JSONObject.NULL)

    companion object {
        /** 카메라 ID는 짧은 숫자·영문이다. 그 밖의 값은 받지 않는다 (로그·카메라 API에 그대로 넘기므로). */
        private val CAMERA_ID = Regex("[A-Za-z0-9_.-]{1,32}")
        private val CODECS = setOf("h264", "avc", "hevc", "h265")

        /** PC가 보낸 값을 그대로 믿지 않고 범위를 맞춘다 (잘못된 값으로 인코더·카메라가 죽지 않게). */
        fun fromJson(o: JSONObject): StreamConfig {
            val d = StreamConfig()
            return StreamConfig(
                cameraId = o.optString("cameraId", d.cameraId).takeIf { CAMERA_ID.matches(it) } ?: d.cameraId,
                // 인코더는 짝수 크기만 받는 경우가 많다
                width = (o.optInt("width", d.width).coerceIn(64, 8192)) and 1.inv(),
                height = (o.optInt("height", d.height).coerceIn(64, 8192)) and 1.inv(),
                fps = o.optInt("fps", d.fps).coerceIn(1, 240),
                codec = o.optString("codec", d.codec).lowercase().takeIf { it in CODECS } ?: d.codec,
                bitrateKbps = o.optInt("bitrateKbps", d.bitrateKbps).coerceIn(500, 200_000),
                stabilization = StabilizationMode.fromWire(o.optString("stabilization", d.stabilization.wire)),
                oisWithEis = o.optBoolean("oisWithEis", d.oisWithEis),
                // color가 없는 예전 플러그인은 hdr만 보낸다 (HLG)
                color = ColorMode.fromWire(o.optString("color"))
                    ?: if (o.optBoolean("hdr", false)) ColorMode.HLG else ColorMode.BT709,
                range = ColorRange.fromWire(o.optString("range")) ?: ColorRange.LIMITED,
                zoom = o.optDouble("zoom", 1.0).toFloat().takeIf { it.isFinite() }?.coerceIn(0.1f, 100f) ?: 1f,
                physicalCameraId = o.optString("physicalCameraId", "")
                    .takeIf { it.isNotEmpty() && it != "null" && CAMERA_ID.matches(it) },
            )
        }
    }
}
