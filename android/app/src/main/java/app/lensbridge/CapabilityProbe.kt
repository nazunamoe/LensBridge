package app.lensbridge

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.atan
import kotlin.math.hypot
import kotlin.math.roundToInt

/**
 * 카메라·인코더가 실제로 무엇을 지원하는지 모아 capabilities 메시지를 만든다.
 * OBS 속성 창은 이 결과로 선택지를 채운다.
 */
class CapabilityProbe(private val context: Context) {

    fun probe(): JSONObject {
        val manager = context.getSystemService(CameraManager::class.java)
        val cameras = JSONArray()

        for (id in manager.cameraIdList) {
            val chars = manager.getCameraCharacteristics(id)
            val parent = describeCamera(id, chars, physicalOf = null)
            cameras.put(parent)
            // 논리 카메라 뒤에 숨은 물리 카메라(광각·망원)도 개별로 기록한다
            for (pid in physicalIds(chars)) {
                val entry = runCatching { describeCamera(pid, manager.getCameraCharacteristics(pid), id) }
                    .getOrElse { JSONObject().put("id", pid).put("physicalOf", id).put("facing", parent.optString("facing")) }
                cameras.put(entry)
            }
        }

        return JSONObject()
            .put("type", "capabilities")
            .put("protocol", Protocol.VERSION)
            .put("liveLens", true)
            .put("liveReconfig", true) // 해상도·FPS 등을 재연결 없이 바꿀 수 있음
            .put("colorModes", true) // start/reconfigure의 color·range를 이해함
            .put("imageControls", true) // setControls(화이트밸런스·밝기·수동 노출·플래시)를 이해함
            .put("pcLatency", true) // PC가 잰 지연(latency 메시지)을 폰 화면에 보여 줌
            .put("device", JSONObject()
                .put("manufacturer", Build.MANUFACTURER)
                .put("model", Build.MODEL)
                .put("sdk", Build.VERSION.SDK_INT)
                .put("release", Build.VERSION.RELEASE))
            .put("app", appInfo())
            .put("cameras", cameras)
            .put("encoders", describeEncoders())
            .put("audio", JSONObject()
                .put("permission", context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) ==
                    PackageManager.PERMISSION_GRANTED)
                .put("sampleRate", AudioCapture.SAMPLE_RATE)
                .put("channels", AudioCapture.CHANNELS)
                .put("format", AudioCapture.FORMAT))
    }

    /** 폰에 깔린 앱이 어느 빌드인지 OBS 로그에 남기기 위해 (CI 빌드는 versionCode=실행 번호, versionName에 커밋). */
    private fun appInfo(): JSONObject {
        val info = context.packageManager.getPackageInfo(context.packageName, 0)
        return JSONObject()
            .put("versionName", info.versionName ?: "")
            .put("versionCode", info.longVersionCode)
            .put("logEpoch", DiagLog.epoch)
    }

    /** 물리 렌즈 목록을 못 읽는 카메라가 하나 있어도 나머지는 보여 준다. */
    private fun physicalIds(c: CameraCharacteristics): Set<String> =
        runCatching { c.physicalCameraIds }.getOrDefault(emptySet())

    private fun describeCamera(id: String, c: CameraCharacteristics, physicalOf: String?): JSONObject {
        val o = JSONObject().put("id", id)
        if (physicalOf != null) o.put("physicalOf", physicalOf)

        o.put("facing", when (c.get(CameraCharacteristics.LENS_FACING)) {
            CameraMetadata.LENS_FACING_BACK -> "back"
            CameraMetadata.LENS_FACING_FRONT -> "front"
            CameraMetadata.LENS_FACING_EXTERNAL -> "external"
            else -> "unknown"
        })

        val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        o.put("logical", caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA))
        o.put("physicalIds", JSONArray(physicalIds(c).toList()))

        val ois = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        o.put("ois", ois.contains(CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON))

        val vs = c.get(CameraCharacteristics.CONTROL_AVAILABLE_VIDEO_STABILIZATION_MODES) ?: IntArray(0)
        o.put("videoStabilization", JSONArray(vs.map {
            when (it) {
                ResolvedStabilization.VS_OFF -> "off"
                ResolvedStabilization.VS_ON -> "on"
                ResolvedStabilization.VS_PREVIEW -> "preview"
                else -> "mode$it"
            }
        }))

        val fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        o.put("fpsRanges", JSONArray(fps.map { JSONArray(listOf(it.lower, it.upper)) }))

        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val sizes = map?.getOutputSizes(MediaCodec::class.java)
            ?.sortedByDescending { it.width * it.height }
            ?: emptyList()
        o.put("sizes", JSONArray(sizes.map { JSONArray(listOf(it.width, it.height)) }))

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            o.put("tenBit", caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_DYNAMIC_RANGE_TEN_BIT))
        } else {
            o.put("tenBit", false)
        }

        val colors = ColorSupport.cameraModes(c)
        o.put("colorModes", JSONArray(colors.map { it.wire }))
        o.put("hlg", ColorMode.HLG in colors) // obs_data로 읽기 쉬운 스칼라 값
        o.put("pq", ColorMode.PQ in colors)
        val flicker = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0)
        o.put("antiFlicker", JSONArray(AntiFlicker.entries.filter { it.cameraMode in flicker }.map { it.label }))

        ControlSupport.of(c).putTo(o)

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            c.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let {
                o.put("zoomRange", JSONArray(listOf(it.lower.toDouble(), it.upper.toDouble())))
                // 배열을 다루기 번거로운 클라이언트(OBS obs_data)용 스칼라 값
                o.put("zoomMin", it.lower.toDouble())
                o.put("zoomMax", it.upper.toDouble())
            }
        }

        o.put("timestampSource", when (c.get(CameraCharacteristics.SENSOR_INFO_TIMESTAMP_SOURCE)) {
            CameraMetadata.SENSOR_INFO_TIMESTAMP_SOURCE_REALTIME -> "realtime"
            else -> "unknown"
        })

        c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.let { f ->
            o.put("focalLengths", JSONArray(f.map { it.toDouble() }))
            f.firstOrNull()?.let { o.put("focalLength", it.toDouble()) }
            // 화각: 16:9 영상은 4:3 센서의 가로 폭을 그대로 쓰므로 가로 화각이 영상 화각이다.
            // 35mm 환산: 풀프레임 대각선(43.27mm) 대비 센서 대각선 비율.
            val size = c.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
            val focal = f.firstOrNull()
            if (size != null && focal != null && focal > 0f && size.width > 0f) {
                val fovH = Math.toDegrees(2 * atan(size.width / (2.0 * focal)))
                val diagonal = hypot(size.width.toDouble(), size.height.toDouble())
                o.put("fovH", (fovH * 10).roundToInt() / 10.0)
                o.put("focal35", (focal * 43.27 / diagonal).roundToInt())
            }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val oisData = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_OIS_DATA_MODES) ?: IntArray(0)
            o.put("oisSamples", oisData.contains(CameraMetadata.STATISTICS_OIS_DATA_MODE_ON))
        } else {
            o.put("oisSamples", false)
        }

        o.put("hardwareLevel", when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "legacy"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "limited"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "full"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "level3"
            CameraMetadata.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "external"
            else -> "unknown"
        })
        return o
    }

    private fun describeEncoders(): JSONArray {
        val out = JSONArray()
        val types = listOf(MediaFormat.MIMETYPE_VIDEO_HEVC, MediaFormat.MIMETYPE_VIDEO_AVC)
        for (info in MediaCodecList(MediaCodecList.REGULAR_CODECS).codecInfos) {
            if (!info.isEncoder) continue
            for (type in info.supportedTypes) {
                if (types.none { it.equals(type, ignoreCase = true) }) continue
                val caps = info.getCapabilitiesForType(type)
                val video = caps.videoCapabilities
                val main10 = caps.profileLevels.any {
                    it.profile == MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10
                }
                out.put(JSONObject()
                    .put("name", info.name)
                    .put("mime", type)
                    .put("hardware", info.isHardwareAccelerated)
                    .put("maxWidth", video.supportedWidths.upper)
                    .put("maxHeight", video.supportedHeights.upper)
                    .put("maxBitrate", video.bitrateRange.upper)
                    .put("main10", main10)
                    .put("cbr", caps.encoderCapabilities.isBitrateModeSupported(
                        MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)))
            }
        }
        return out
    }
}
