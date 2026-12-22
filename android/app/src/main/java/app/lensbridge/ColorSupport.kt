package app.lensbridge

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.params.DynamicRangeProfiles
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build

/** 영상 색 공간. 와이어 값은 소문자 문자열. */
enum class ColorMode(val wire: String, val label: String) {
    BT709("bt709", "BT.709"),
    HLG("hlg", "BT.2020 HLG"),
    PQ("pq", "BT.2020 PQ");

    val isHdr: Boolean get() = this != BT709

    companion object {
        fun fromWire(value: String?): ColorMode? = entries.firstOrNull { it.wire == value }
    }
}

enum class ColorRange(val wire: String, val label: String) {
    LIMITED("limited", "Limited"),
    FULL("full", "Full");

    companion object {
        fun fromWire(value: String?): ColorRange? = entries.firstOrNull { it.wire == value }
    }
}

/** 카메라·인코더가 어떤 색 공간을 실제로 낼 수 있는지 본다. HDR은 10비트 카메라 출력 + 10비트 HEVC 인코더가 모두 있어야 한다. */
object ColorSupport {

    fun cameraModes(c: CameraCharacteristics): Set<ColorMode> {
        val out = mutableSetOf(ColorMode.BT709)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            val profiles = c.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES)
                ?.supportedProfiles.orEmpty()
            if (DynamicRangeProfiles.HLG10 in profiles) out += ColorMode.HLG
            if (DynamicRangeProfiles.HDR10 in profiles) out += ColorMode.PQ
        }
        return out
    }

    val hasTenBitEncoder: Boolean by lazy {
        MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos.any { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(MediaFormat.MIMETYPE_VIDEO_HEVC, true) } &&
                runCatching {
                    info.getCapabilitiesForType(MediaFormat.MIMETYPE_VIDEO_HEVC).profileLevels.any {
                        it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                    }
                }.getOrDefault(false)
        }
    }

    /** 이 렌즈·기기에서 mode를 못 쓰는 이유. 쓸 수 있으면 null. */
    fun whyNot(context: Context, cameraId: String, physicalId: String?, mode: ColorMode): String? {
        if (!mode.isHdr) return null
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return "Android 13 이상이 필요합니다"
        val manager = context.getSystemService(CameraManager::class.java)
        val chars = physicalId?.let { runCatching { manager.getCameraCharacteristics(it) }.getOrNull() }
            // 물리 렌즈가 목록을 따로 주지 않으면 그 렌즈가 속한 카메라의 값을 본다
            ?.takeIf { it.get(CameraCharacteristics.REQUEST_AVAILABLE_DYNAMIC_RANGE_PROFILES) != null }
            ?: runCatching { manager.getCameraCharacteristics(cameraId) }.getOrNull()
            ?: return "카메라 정보를 읽을 수 없습니다"
        if (mode !in cameraModes(chars)) return "이 렌즈는 ${mode.label} 촬영을 지원하지 않습니다"
        if (!hasTenBitEncoder) return "이 폰에 10비트 HEVC 인코더가 없습니다"
        return null
    }
}
