package app.lensbridge

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Rect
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
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.abs
import org.json.JSONObject

/** 실제로 열 카메라: 논리 카메라 ID + (선택) 그 안의 물리 렌즈 ID */
data class CameraTarget(val openId: String, val physicalId: String?)

/**
 * Camera2로 인코더 Surface 하나에 영상을 흘려보낸다.
 * - 안정화 키(OIS / EIS)를 요청에 넣고, 실제 적용 값은 CaptureResult에서 읽어 알린다.
 * - 줌: CONTROL_ZOOM_RATIO (API 30+, 논리 카메라는 배율에 따라 렌즈 자동 전환), 없으면 크롭 디지털 줌.
 * - 물리 렌즈 고정: 논리 카메라를 열고 출력을 특정 물리 렌즈로 지정. 기기가 거부하면 고정 없이 다시 연다.
 */
class CameraController(
    private val context: Context,
    private val listener: Listener,
    private val handler: Handler,
    private val initialPreview: Surface?,
) {
    interface Listener {
        fun onStabilizationApplied(ois: Boolean, videoMode: String)
        fun onFrameMeta(meta: JSONObject)
        fun onLensChanged(info: JSONObject)
        fun onCameraNotice(message: String)
        fun onCameraError(message: String)

        /** 미리보기와 함께 출력하는 세션이 몇 프레임 뒤 멈췄다 (일부 기기의 물리 렌즈 고정에서 발생). */
        fun onPreviewStall() {}
    }

    /** 마지막 캡처 결과 시각. 미리보기 동시 출력 세션이 멈췄는지 보는 데 쓴다. */
    @Volatile
    private var lastResultMs = 0L

    private var preview = initialPreview
    /** 물리 렌즈 고정이 거부돼 다시 시도할 때 되돌릴 미리보기 (렌즈 전환 때마다 바뀐다). */
    private var basePreview = initialPreview
    @Volatile
    private var closed = false
    private val executor = Executor { handler.post(it) }

    @Volatile
    private var device: CameraDevice? = null
    @Volatile
    private var openedId: String? = null
    // 세션만 다시 만들 때(렌즈 전환) 쓰는 값. 카메라 스레드에서만 바꾼다.
    private var openedSurface: Surface? = null
    private var openedStab: ResolvedStabilization? = null
    private var openedFps: Range<Int>? = null
    private var stepStartMs = 0L
    private var session: CameraCaptureSession? = null
    private var requestBuilder: CaptureRequest.Builder? = null
    private var fixedPhysicalId: String? = null

    private var zoomRange: Range<Float>? = null
    private var activeArray: Rect? = null
    private var maxDigitalZoom = 1f
    private var requestedZoom = 1f

    private var lastOis = Int.MIN_VALUE
    private var lastVs = Int.MIN_VALUE
    private var lastActivePhysical: String? = null
    private var lastZoom = Float.NaN

    /**
     * openCamera는 카메라 서비스가 이전 카메라를 다 닫을 때까지 호출 스레드를 붙잡을 수 있어서
     * 이 컨트롤러의 handler(카메라 전용 스레드)에서 연다. 호출한 쪽은 바로 돌아간다.
     */
    fun open(config: StreamConfig, target: CameraTarget, surface: Surface, stab: ResolvedStabilization) {
        handler.post {
            if (closed) return@post
            try {
                openNow(config, target, surface, stab)
            } catch (e: Exception) {
                if (!closed) listener.onCameraError("카메라 열기 실패: ${e.message}")
            }
        }
    }

    @SuppressLint("MissingPermission") // 권한은 MainActivity에서 받은 뒤에만 서비스가 시작된다
    private fun openNow(config: StreamConfig, target: CameraTarget, surface: Surface, stab: ResolvedStabilization) {
        val manager = context.getSystemService(CameraManager::class.java)
        val chars = manager.getCameraCharacteristics(target.openId)
        val fpsRange = pickFpsRange(chars, config.fps)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            zoomRange = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        }
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        maxDigitalZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        requestedZoom = config.zoom
        openedSurface = surface
        openedStab = stab
        openedFps = fpsRange

        stepStartMs = SystemClock.elapsedRealtime()
        manager.openCamera(target.openId, executor, object : CameraDevice.StateCallback() {
            override fun onOpened(camera: CameraDevice) {
                if (closed) { camera.close(); return }
                DiagLog.i(TAG, "카메라 ${target.openId} 열림 (${SystemClock.elapsedRealtime() - stepStartMs}ms)")
                device = camera
                openedId = target.openId
                try {
                    createSession(camera, config, surface, stab, fpsRange, target.physicalId)
                } catch (e: Exception) {
                    listener.onCameraError("세션 생성 실패: ${e.message}")
                }
            }

            override fun onDisconnected(camera: CameraDevice) {
                camera.close()
                if (closed) return
                device = null
                listener.onCameraError("카메라 연결 끊김 (다른 앱이 카메라를 가져갔을 수 있음)")
            }

            override fun onError(camera: CameraDevice, error: Int) {
                camera.close()
                if (closed) return
                device = null
                listener.onCameraError("카메라 오류 코드 $error")
            }
        })
    }

    /** 이 컨트롤러가 연 카메라 안에서 렌즈만 바꿀 수 있는가 (같은 논리 카메라가 열려 있음). */
    fun canSwitchWithin(target: CameraTarget): Boolean =
        !closed && device != null && openedId == target.openId

    /**
     * 카메라를 연 채로 세션만 새로 만들어 렌즈(물리 ID)·줌·미리보기를 바꾼다.
     * 카메라를 닫았다 여는 것보다 훨씬 빠르고, 카메라 서비스의 닫기 대기로 멈추는 일이 없다.
     * 새 세션을 만들면 이전 세션은 카메라가 알아서 닫는다.
     */
    fun switchLens(config: StreamConfig, target: CameraTarget, newPreview: Surface?) {
        handler.post {
            val camera = device
            val surface = openedSurface
            val stab = openedStab
            val fps = openedFps
            if (closed) return@post
            if (camera == null || surface == null || stab == null || fps == null) {
                listener.onCameraError("렌즈 전환: 카메라가 열려 있지 않음")
                return@post
            }
            preview = newPreview
            basePreview = newPreview
            requestedZoom = config.zoom
            session = null
            requestBuilder = null
            // 새 세션의 첫 결과에서 렌즈 정보를 다시 알리도록
            lastOis = Int.MIN_VALUE
            lastVs = Int.MIN_VALUE
            lastActivePhysical = null
            lastZoom = Float.NaN
            stepStartMs = SystemClock.elapsedRealtime()
            try {
                createSession(camera, config, surface, stab, fps, target.physicalId)
            } catch (e: Exception) {
                listener.onCameraError("렌즈 전환 실패: ${e.message}")
            }
        }
    }

    private fun createSession(
        camera: CameraDevice,
        config: StreamConfig,
        surface: Surface,
        stab: ResolvedStabilization,
        fpsRange: Range<Int>,
        physicalId: String?,
    ) {
        val view = preview?.takeIf { it.isValid }
        try {
            configure(camera, config, surface, stab, fpsRange, physicalId, view)
        } catch (e: Exception) {
            retry(camera, config, surface, stab, fpsRange, physicalId, view, e.message)
        }
    }

    private fun retry(
        camera: CameraDevice, config: StreamConfig, surface: Surface, stab: ResolvedStabilization,
        fpsRange: Range<Int>, physicalId: String?, view: Surface?, reason: String?,
    ) {
        if (closed) return
        when {
            view != null -> {
                preview = null
                listener.onCameraNotice("미리보기 조합 미지원 · 송출 전용으로 재시도합니다")
                createSession(camera, config, surface, stab, fpsRange, physicalId)
            }
            physicalId != null -> retryWithoutPhysical(camera, config, surface, stab, fpsRange, physicalId)
            else -> listener.onCameraError("세션 구성 실패: " + (reason ?: "해상도/FPS/보정/HDR 조합 확인"))
        }
    }

    private fun configure(
        camera: CameraDevice, config: StreamConfig, surface: Surface, stab: ResolvedStabilization,
        fpsRange: Range<Int>, physicalId: String?, view: Surface?,
    ) {
        val builder = camera.createCaptureRequest(CameraDevice.TEMPLATE_RECORD).apply {
            addTarget(surface)
            if (view != null) addTarget(view)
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
        // 렌즈를 고정하면 렌즈 자동 전환(줌 배율)과 충돌하므로 줌은 1배로 둔다
        if (physicalId == null) applyZoom(builder, requestedZoom)

        val outputs = listOfNotNull(surface, view).map { target ->
            OutputConfiguration(target).apply {
                if (physicalId != null) setPhysicalCameraId(physicalId)
                if (config.hdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    dynamicRangeProfile = DynamicRangeProfiles.HLG10
            }
        }

        val sessionConfig = SessionConfiguration(
            SessionConfiguration.SESSION_REGULAR,
            outputs,
            executor,
            object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (closed) { s.close(); return }
                    session = s
                    DiagLog.i(TAG, "세션 구성 완료 (${SystemClock.elapsedRealtime() - stepStartMs}ms, 렌즈 ${physicalId ?: "자동"}, 미리보기 ${if (view != null) "있음" else "없음"})")
                    requestBuilder = builder
                    fixedPhysicalId = physicalId
                    try {
                        if (physicalId == null) applyZoom(builder, requestedZoom)
                        lastResultMs = SystemClock.elapsedRealtime()
                        s.setRepeatingRequest(builder.build(), captureCallback, handler)
                        if (view != null) watchStall(s, lastResultMs)
                    } catch (e: Exception) {
                        session = null
                        requestBuilder = null
                        s.close()
                        retry(camera, config, surface, stab, fpsRange, physicalId, view, e.message)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    retry(camera, config, surface, stab, fpsRange, physicalId, view, null)
                }
            },
        )
        sessionConfig.sessionParameters = builder.build()
        camera.createCaptureSession(sessionConfig)
    }

    /**
     * 일부 기기(vivo/MediaTek에서 확인)는 물리 렌즈를 고정하고 미리보기와 인코더에 함께 출력하면
     * 인코더가 입력을 받지 않아 버퍼 수만큼(24프레임) 찍고 카메라가 멈춘다. 시작 뒤 잠깐 동안
     * 캡처 결과가 끊기는지 보고, 끊기면 알린다 (세션 쪽에서 미리보기 없이 다시 시작한다).
     */
    private fun watchStall(s: CameraCaptureSession, startedMs: Long) {
        handler.postDelayed({
            if (closed || session !== s) return@postDelayed
            val now = SystemClock.elapsedRealtime()
            when {
                now - lastResultMs > STALL_MS -> {
                    DiagLog.w(TAG, "미리보기 동시 출력 중 멈춤 감지 (${now - lastResultMs}ms 동안 프레임 없음)")
                    listener.onPreviewStall()
                }
                now - startedMs < STALL_WATCH_MS -> watchStall(s, startedMs)
            }
        }, STALL_CHECK_MS)
    }

    private fun retryWithoutPhysical(
        camera: CameraDevice,
        config: StreamConfig,
        surface: Surface,
        stab: ResolvedStabilization,
        fpsRange: Range<Int>,
        physicalId: String,
    ) {
        listener.onCameraNotice(
            "이 기기는 렌즈 $physicalId 고정을 허용하지 않아 자동 렌즈(줌 배율)로 대체합니다",
        )
        preview = basePreview
        try {
            createSession(camera, config, surface, stab, fpsRange, null)
        } catch (e: Exception) {
            listener.onCameraError("세션 재생성 실패: ${e.message}")
        }
    }

    /** 줌 적용. 실제 적용된 배율을 돌려준다. */
    private fun applyZoom(builder: CaptureRequest.Builder, zoom: Float): Float {
        val range = zoomRange
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && range != null) {
            val z = zoom.coerceIn(range.lower, range.upper)
            builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
            return z
        }
        // 구형 방식: 센서 영역을 잘라 디지털 줌 (1배 미만 불가)
        val array = activeArray ?: return 1f
        val z = zoom.coerceIn(1f, maxOf(1f, maxDigitalZoom))
        val w = (array.width() / z).toInt()
        val h = (array.height() / z).toInt()
        val left = array.left + (array.width() - w) / 2
        val top = array.top + (array.height() - h) / 2
        builder.set(CaptureRequest.SCALER_CROP_REGION, Rect(left, top, left + w, top + h))
        return z
    }

    /** 스트리밍 중 줌 변경. 세션을 다시 만들지 않고 반복 요청만 바꾼다. */
    fun setZoom(zoom: Float) {
        handler.post {
            if (closed) return@post
            requestedZoom = zoom
            val builder = requestBuilder ?: return@post
            val s = session ?: return@post
            if (fixedPhysicalId != null) {
                listener.onCameraNotice("렌즈가 고정되어 있어 줌을 바꿀 수 없습니다 (자동 렌즈로 바꾸면 줌 가능)")
                return@post
            }
            try {
                applyZoom(builder, zoom)
                s.setRepeatingRequest(builder.build(), captureCallback, handler)
            } catch (e: Exception) {
                listener.onCameraError("줌 변경 실패: ${e.message}")
            }
        }
    }

    private val captureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(
            session: CameraCaptureSession,
            request: CaptureRequest,
            result: TotalCaptureResult,
        ) {
            if (closed || session !== this@CameraController.session) return
            lastResultMs = SystemClock.elapsedRealtime()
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

            val zoom = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                result.get(CaptureResult.CONTROL_ZOOM_RATIO) ?: 1f
            } else {
                val crop = result.get(CaptureResult.SCALER_CROP_REGION)
                if (crop != null && crop.width() > 0) (activeArray?.width() ?: crop.width()).toFloat() / crop.width() else 1f
            }
            // 논리 카메라가 지금 어느 물리 렌즈로 찍고 있는지 (줌에 따라 바뀜)
            val active = fixedPhysicalId ?: result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)
            if (active != lastActivePhysical || lastZoom.isNaN() || abs(zoom - lastZoom) > 0.01f) {
                lastActivePhysical = active
                lastZoom = zoom
                listener.onLensChanged(
                    JSONObject()
                        .put("type", "lens")
                        .put("activePhysicalId", active ?: JSONObject.NULL)
                        .put("fixed", fixedPhysicalId != null)
                        .put("zoom", zoom.toDouble()),
                )
            }

            val meta = JSONObject()
                .put("type", "frame")
                .put("ptsUs", (result.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L) / 1000L)
                .put("exposureNs", result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L)
                .put("rollingShutterSkewNs", result.get(CaptureResult.SENSOR_ROLLING_SHUTTER_SKEW) ?: 0L)
                .put("ois", ois)
                .put("videoStab", vs)
                .put("zoom", zoom.toDouble())
            if (active != null) meta.put("physicalId", active)
            listener.onFrameMeta(meta)
        }
    }

    /** 요청 fps에 정확히 고정되는 범위 [fps,fps]를 우선하고, 없으면 상한이 fps인 범위 중 하한이 가장 높은 것. */
    private fun pickFpsRange(chars: CameraCharacteristics, fps: Int): Range<Int> {
        val ranges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES) ?: emptyArray()
        ranges.firstOrNull { it.lower == fps && it.upper == fps }?.let { return it }
        ranges.filter { it.upper == fps }.maxByOrNull { it.lower }?.let { return it }
        ranges.filter { it.upper >= fps }.minByOrNull { it.upper }?.let {
            DiagLog.w(TAG, "fps $fps 정확한 범위 없음, $it 사용")
            return it
        }
        DiagLog.w(TAG, "fps $fps 지원 범위 없음, 기본값 사용")
        return ranges.maxByOrNull { it.upper } ?: Range(fps, fps)
    }

    /** 바로 닫힘 상태로 표시하고, 실제 닫기(카메라 서비스 응답을 기다림)는 카메라 스레드에서 한다. */
    fun close() {
        closed = true
        handler.post(::closeNow)
    }

    private fun closeNow() {
        runCatching { session?.stopRepeating() }
        runCatching { session?.close() }
        runCatching { device?.close() }
        session = null
        device = null
        openedId = null
        requestBuilder = null
        fixedPhysicalId = null
        lastOis = Int.MIN_VALUE
        lastVs = Int.MIN_VALUE
        lastActivePhysical = null
        lastZoom = Float.NaN
    }

    fun release() {
        close()
    }

    companion object {
        private const val TAG = "LB.Camera"
        private const val STALL_CHECK_MS = 1000L // 확인 간격 (첫 확인은 시작 1초 뒤)
        private const val STALL_MS = 1500L // 이만큼 프레임이 없으면 멈춘 것으로 본다
        private const val STALL_WATCH_MS = 10_000L // 시작 뒤 이 시간 동안만 지켜본다

        /**
         * 요청(cameraId, physicalId)을 실제로 열 대상으로 바꾼다.
         * - physicalId 없음 → cameraId 그대로
         * - physicalId가 cameraId(또는 다른 논리 카메라)에 속한 렌즈 → 그 논리 카메라 + 물리 렌즈 지정
         * - physicalId 자체가 바로 열리는 카메라 → 그 카메라를 직접
         */
        fun resolveTarget(manager: CameraManager, cameraId: String, physicalId: String?): CameraTarget {
            if (physicalId.isNullOrEmpty()) return CameraTarget(cameraId, null)
            val openable = manager.cameraIdList.toList()
            fun physicalsOf(id: String): Set<String> =
                runCatching { manager.getCameraCharacteristics(id).physicalCameraIds }.getOrDefault(emptySet())

            if (physicalId in physicalsOf(cameraId)) return CameraTarget(cameraId, physicalId)
            openable.firstOrNull { physicalId in physicalsOf(it) }?.let { return CameraTarget(it, physicalId) }
            if (physicalId in openable) return CameraTarget(physicalId, null)
            throw IllegalArgumentException("렌즈 $physicalId 를 찾을 수 없습니다")
        }
    }
}
