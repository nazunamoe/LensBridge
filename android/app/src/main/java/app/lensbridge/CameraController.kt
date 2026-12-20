package app.lensbridge

import android.annotation.SuppressLint
import android.content.Context
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.DynamicRangeProfiles
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.util.Log
import android.util.Range
import android.view.Surface
import org.json.JSONObject
import java.util.concurrent.Executor

/**
 * Camera2로 인코더 Surface 하나에 영상을 흘려보낸다.
 * 안정화 키(OIS / EIS)를 요청에 넣고, 실제 적용 값은 CaptureResult에서 읽어 알린다.
 */
class CameraController(
    private val context: Context,
    private val listener: Listener,
) {
    interface Listener {
        fun onStabilizationApplied(ois: Boolean, videoMode: String)
        fun onFrameMeta(meta: JSONObject)
        fun onCameraError(message: String)
    }

    private val thread = HandlerThread("lb-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val executor = Executor { handler.post(it) }

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var lastOis = Int.MIN_VALUE
    private var lastVs = Int.MIN_VALUE

    @SuppressLint("MissingPermission") // 권한은 MainActivity에서 받은 뒤에만 서비스가 시작된다
    fun open(config: StreamConfig, target: Surface, stab: ResolvedStabilization) {
        val manager = context.getSystemService(CameraManager::class.java)
        val chars = manager.getCameraCharacteristics(config.cameraId)
        val fpsRange = pickFpsRange(chars, config.fps)

        manager.openCamera(config.cameraId, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                device = camera
                try {
                    createSession(camera, config, target, stab, fpsRange)
                } catch (e: Exception) {
                    listener.onCameraError("세션 생성 실패: ${e.message}")
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                device = null
                listener.onCameraError("카메라 연결 끊김 (다른 앱이 카메라를 가져갔을 수 있음)")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                device = null
                listener.onCameraError("카메라 오류 코드 $error")
            }
        })
    }

    private fun createSession(
        camera: CameraDevice,
        config: StreamConfig,
        target: Surface,
        stab: ResolvedStabilization,
        fpsRange: Range<Int>,
    ) {
        val request = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(target)
            set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, fpsRange)
            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
            set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (stab.oisOn) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stab.videoMode)
        }

        val output = OutputConfiguration(target)
        if (config.hdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
            output.dynamicRangeProfile = DynamicRangeProfiles.HLG10
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            listOf(output),
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        s.setRepeatingRequest(request.build(), captureCallback, handler)
                    } catch (e: Exception) {
                        listener.onCameraError("반복 요청 실패: ${e.message}")
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    listener.onCameraError(
                        "세션 구성 실패: 이 해상도/fps/안정화/HDR 조합을 기기가 지원하지 않을 수 있음",
                    )
                }
            },
        )
        // 안정화·fps는 세션 생성 시점에 정해지는 HAL이 많아 세션 파라미터로도 넘긴다
        sessionConfig.sessionParameters = request.build()
        camera.createCaptureSession(sessionConfig)
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            val ois = result.get(CaptureResult.LENS_OPTICAL_STABILIZATION_MODE) ?: -1
            val vs = result.get(CaptureResult.CONTROL_VIDEO_STABILIZATION_MODE) ?: -1
            if (ois != lastOis || vs != lastVs) {
                lastOis = ois
                lastVs = vs
                listener.onStabilizationApplied(
                    ois == CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON,
                    ResolvedStabilization.videoModeName(vs),
                )
            }

            val meta = JSONObject()
                .put("type", "frame")
                .put("ptsUs", (result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) / 1000L)
                .put("exposureNs", result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
                .put("rollingShutterSkewNs", result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L)
                .put("ois", ois)
                .put("videoStab", vs)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                result.get(CaptureResult.CONTROL_ZOOM_RATIO)?.let { meta.put("zoom", it.toDouble()) }
            }
            listener.onFrameMeta(meta)
        }
    }

    /** 요청 fps에 정확히 고정되는 범위 [fps,fps]를 우선하고, 없으면 상한이 fps인 범위 중 하한이 가장 높은 것. */
    private fun pickFpsRange(chars: CameraCharacteristics, fps: Int): Range<Int> {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        ranges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
        ranges.filter { it.upper == fps }.maxByOrNull { it.lower }?.let { return it }
        ranges.filter { it.upper >= fps }.minByOrNull { it.upper }?.let {
            Log.w(TAG, "fps $fps 정확한 범위 없음, $it 사용")
            return it
        }
        Log.w(TAG, "fps $fps 지원 범위 없음, 기본값 사용")
        return ranges.maxByOrNull { it.upper } ?: Range(fps, fps)
    }

    fun close() {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        runCatching { device?.close() }
        session = null
        device = null
        lastOis = Int.MIN_VALUE
        lastVs = Int.MIN_VALUE
    }

    fun release() {
        close()
        thread.quitSafely()
    }

    companion object {
        private const val TAG = "LB.Camera"
    }
}
