package app.lensbridge

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.media.MediaCodec
import android.media.MediaCodecList
import android.media.MediaFormat
import android.util.Size

/** 선택한 렌즈의 일반 녹화 모드만 사용한다. 실제 동시 출력 가능 여부는 세션 생성 때 확인한다. */
internal fun videoModes(context: Context, config: StreamConfig): Map<Size, List<Int>> {
    val manager = context.getSystemService(CameraManager::class.java)
    val logical = manager.getCameraCharacteristics(config.cameraId)
    val camera = config.physicalCameraId?.let {
        runCatching { manager.getCameraCharacteristics(it) }.getOrNull()
    } ?: logical
    val map = camera.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP) ?: return emptyMap()
    val ranges = logical.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: return emptyMap()
    val mime = if (config.isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
    val encoders = MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos
        .filter { it.isEncoder && it.supportedTypes.any { type -> type.equals(mime, true) } }
        .mapNotNull { runCatching { it.getCapabilitiesForType(mime).videoCapabilities }.getOrNull() }
    return map.getOutputSizes(MediaCodec::class.java).orEmpty()
        .filter { it.height in 480..2160 && it.width * 9 == it.height * 16 }
        .sortedByDescending { it.width }
        .associateWith { size ->
            val duration = runCatching { map.getOutputMinFrameDuration(MediaCodec::class.java, size) }.getOrDefault(0L)
            listOf(24, 25, 30, 50, 60).filter { fps ->
                ranges.any { it.upper == fps } && duration * fps <= 1_010_000_000L &&
                    encoders.any { it.areSizeAndRateSupported(size.width, size.height, fps.toDouble()) }
            }
        }.filterValues { it.isNotEmpty() }
}
