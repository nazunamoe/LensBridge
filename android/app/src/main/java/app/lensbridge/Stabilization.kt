package app.lensbridge

import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata
import android.os.Build

/**
 * 요청한 안정화 모드를 이 카메라가 실제로 지원하는 값으로 바꾼다.
 * 지원하지 않으면 한 단계 낮춘다: video → preview → ois → off.
 */
data class ResolvedStabilization(
    val oisOn: Boolean,
    /** CONTROL_VIDEO_STABILIZATION_MODE 값: 0=OFF, 1=ON, 2=PREVIEW_STABILIZATION */
    val videoMode: Int,
    val effective: StabilizationMode,
) {
    companion object {
        const val VS_OFF = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_OFF
        const val VS_ON = CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_ON
        /** CameraMetadata.CONTROL_VIDEO_STABILIZATION_MODE_PREVIEW_STABILIZATION (API 33) */
        const val VS_PREVIEW = 2

        fun videoModeName(mode: Int): String = when (mode) {
            VS_OFF -> "off"
            VS_ON -> "video"
            VS_PREVIEW -> "preview"
            else -> "unknown"
        }

        fun resolve(
            chars: CameraCharacteristics,
            requested: StabilizationMode,
            oisWithEis: Boolean,
        ): ResolvedStabilization {
            val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
            val vsModes = chars.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)

            val hasOis = oisModes.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON)
            val hasVideo = vsModes.contains(VS_ON)
            val hasPreview = Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU && vsModes.contains(VS_PREVIEW)

            fun withEis(mode: Int, effective: StabilizationMode) =
                ResolvedStabilization(oisOn = hasOis && oisWithEis, videoMode = mode, effective = effective)

            val oisOnly = ResolvedStabilization(hasOis, VS_OFF, if (hasOis) StabilizationMode.OIS else StabilizationMode.OFF)

            return when (requested) {
                StabilizationMode.OFF -> ResolvedStabilization(false, VS_OFF, StabilizationMode.OFF)
                StabilizationMode.OIS -> oisOnly
                StabilizationMode.PREVIEW -> when {
                    hasPreview -> withEis(VS_PREVIEW, StabilizationMode.PREVIEW)
                    else -> oisOnly
                }
                StabilizationMode.VIDEO -> when {
                    hasVideo -> withEis(VS_ON, StabilizationMode.VIDEO)
                    hasPreview -> withEis(VS_PREVIEW, StabilizationMode.PREVIEW)
                    else -> oisOnly
                }
            }
        }
    }
}
