package app.lensbridge

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.PointF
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
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Build
import android.os.Handler
import android.os.SystemClock
import android.util.Range
import android.view.Surface
import java.util.concurrent.Executor
import kotlin.math.abs
import kotlin.math.roundToInt
import org.json.JSONObject

/** 실제로 열 카메라: 논리 카메라 ID + (선택) 그 안의 물리 렌즈 ID */
/** @param missingPhysicalId 요청한 렌즈가 이 기기에 없어 자동 렌즈로 바꿨을 때 그 렌즈 ID */
data class CameraTarget(val openId: String, val physicalId: String?, val missingPhysicalId: String? = null)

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

        /** 초점·노출 지점(출력 영상 기준 0~1, 없으면 자동)이나 AE/AF 고정 상태가 바뀌었다. */
        fun onFocusChanged(point: PointF?, locked: Boolean) {}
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

    // ---- 깜빡임 방지 (카메라 스레드에서만 바꾼다)
    private var antiFlicker = AntiFlicker.AUTO
    private var antiFlickerModes = IntArray(0)

    // ---- 화면 조정: 화이트밸런스·노출 보정·수동 노출·플래시 (카메라 스레드에서만 바꾼다)
    private var controls = ImageControls()
    private var support = ControlSupport()
    private var awbLocked = false
    private var awbLockPendingMs = 0L // 색이 자리 잡으면 고정하려고 기다리는 중 (0이면 아님)
    /** 자동 노출이 마지막으로 쓴 (ISO, 노출 시간 ns). 수동으로 바꿀 때 이 값에서 시작한다. */
    @Volatile
    var autoExposure: Pair<Int, Long>? = null
        private set

    // ---- 초점·노출 (카메라 스레드에서만 바꾼다)
    private var outputAspect = 16f / 9f
    private var maxAfRegions = 0
    private var maxAeRegions = 0
    private var canFocus = false // 고정 초점 렌즈(전면 등)는 AF가 없다
    private var legacyCrop: Rect? = null // API 29 크롭 줌일 때 지금 보이는 센서 영역
    /** 사용자가 고른 지점 (출력 영상 기준 0~1). null이면 화면 전체 자동. */
    private var focusPoint: PointF? = null
    /** 사용자가 AE/AF 고정을 원함 */
    private var wantLock = false
    private val guard = LockGuard() // 고정이 지켜지는지 보고, 안 지키는 기기면 직접 붙잡는다
    private var guardLogMs = 0L
    private var canSetFocusOff = false
    private var afScanning = false // 지점에 한 번 맞추는 중 (AF_MODE_AUTO + 트리거)
    private var afScanStartMs = 0L
    private var aeLocked = false
    private var aeLockPendingMs = 0L // 노출이 자리 잡으면 고정하려고 기다리는 중 (0이면 아님)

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
        maxAfRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        maxAeRegions = chars.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        canFocus = (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f &&
            chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)?.contains(CameraMetadata.CONTROL_AF_MODE_AUTO) == true
        antiFlickerModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_ANTIBANDING_MODES) ?: IntArray(0)
        support = ControlSupport.of(chars)
        canSetFocusOff = chars.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES)
            ?.contains(CameraMetadata.CONTROL_AF_MODE_OFF) == true
        if (config.height > 0) outputAspect = config.width.toFloat() / config.height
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
            afAutoMode = false
            afScanning = false
            aeLocked = false
            aeLockPendingMs = 0L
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
            set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            set(
                CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE,
                if (stab.oisOn) CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_ON
                else CameraMetadata.LENS_OPTICAL_STABILIZATION_MODE_OFF,
            )
            set(CaptureRequest.CONTROL_VIDEO_STABILIZATION_MODE, stab.videoMode)
            applyAntiFlicker(this)
        }
        // 색 고정은 새 세션의 자동 화이트밸런스가 자리 잡은 뒤에 다시 건다
        awbLocked = false
        awbLockPendingMs = 0L
        guard.end()
        applyControls(builder)
        // 렌즈를 고정하면 렌즈 자동 전환(줌 배율)과 충돌하므로 줌은 1배로 둔다
        defaultAfRegions = builder.get(CaptureRequest.CONTROL_AF_REGIONS)
        defaultAeRegions = builder.get(CaptureRequest.CONTROL_AE_REGIONS)
        if (physicalId == null) applyZoom(builder, requestedZoom)
        applyMetering(builder) // 지점만 넣는다 (고정은 세션이 시작된 뒤 노출이 자리 잡으면)

        val outputs = listOfNotNull(surface, view).map { target ->
            OutputConfiguration(target).apply {
                if (physicalId != null) setPhysicalCameraId(physicalId)
                if (config.hdr && Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU)
                    dynamicRangeProfile = if (config.color == ColorMode.PQ) DynamicRangeProfiles.HDR10
                    else DynamicRangeProfiles.HLG10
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
                        resumeFocus() // 렌즈를 바꿔도 고른 지점·고정을 이어 간다
                        if (controls.whiteBalance == WhiteBalance.LOCK) awbLockPendingMs = SystemClock.elapsedRealtime()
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

    // ---------------------------------------------------------------- 초점·노출

    /** AF를 지점 한 번 맞추기(AUTO)로 두는가. 아니면 연속 AF(CONTINUOUS_VIDEO). */
    private var afAutoMode = false
    /** 템플릿 기본 영역 (자동으로 되돌릴 때 쓴다) */
    private var defaultAfRegions: Array<MeteringRectangle>? = null
    private var defaultAeRegions: Array<MeteringRectangle>? = null

    /**
     * 지점에 초점·노출을 맞춘다 (출력 영상 기준 0~1). point가 null이면 화면 전체 자동으로 되돌린다.
     * lock이면 맞춘 뒤 초점을 그 자리에 두고, 노출이 자리 잡으면 고정한다.
     */
    fun setFocus(point: PointF?, lock: Boolean) {
        handler.post {
            if (closed) return@post
            focusPoint = point?.let { PointF(it.x.coerceIn(0f, 1f), it.y.coerceIn(0f, 1f)) }
            wantLock = lock
            guard.end()
            aeLocked = false
            aeLockPendingMs = 0L
            if (focusPoint == null && !lock) {
                afScanning = false
                afAutoMode = false
                updateRepeating(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            } else {
                startFocusScan()
            }
            DiagLog.i(TAG, "초점·노출: " + (focusPoint?.let { "지점 %.2f, %.2f".format(it.x, it.y) } ?: "자동") +
                if (lock) " + 고정" else "")
            notifyFocus()
        }
    }

    /** 카메라를 새로 열 때 이전 카메라의 지점·고정을 넘겨받는다 (세션이 구성되면 다시 맞춘다). */
    fun restoreFocus(point: PointF?, lock: Boolean) {
        handler.post {
            focusPoint = point
            wantLock = lock
        }
    }

    /** 지금 초점·밝기 그대로 고정하거나 푼다 (고른 지점은 그대로). */
    fun setLock(lock: Boolean) {
        handler.post {
            if (closed || lock == wantLock) return@post
            wantLock = lock
            afScanning = false
            aeLockPendingMs = 0L
            guard.end()
            if (lock) {
                beginGuard()
                // 연속 AF에서 트리거를 보내면 지금 렌즈 위치에서 초점이 잠긴다. 노출은 바로 고정.
                aeLocked = true
                updateRepeating(CameraMetadata.CONTROL_AF_TRIGGER_START)
            } else {
                aeLocked = false
                afAutoMode = false
                updateRepeating(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            }
            DiagLog.i(TAG, if (lock) "AE/AF 고정" else "AE/AF 고정 해제")
            notifyFocus()
        }
    }

    /** 세션을 새로 만든 뒤(렌즈 전환 등) 고른 지점·고정을 다시 적용한다. 고정은 새 렌즈 노출이 자리 잡은 뒤. */
    private fun resumeFocus() {
        if (focusPoint != null || wantLock) startFocusScan()
    }

    /** 지점에 한 번 초점을 맞추고(AUTO + 트리거), 고정을 원하면 노출이 자리 잡을 때 고정한다. */
    private fun startFocusScan() {
        val now = SystemClock.elapsedRealtime()
        guard.end()
        aeLocked = false
        aeLockPendingMs = if (wantLock) now else 0L
        if (canFocus) {
            afScanning = true
            afScanStartMs = now
            afAutoMode = true
            updateRepeating(CameraMetadata.CONTROL_AF_TRIGGER_START)
        } else {
            afScanning = false
            updateRepeating(null)
        }
    }

    /** 지금 상태로 반복 요청을 다시 건다. trigger가 있으면 그 AF 트리거를 한 번 보낸다. */
    private fun updateRepeating(trigger: Int?) {
        val b = requestBuilder ?: return
        val s = session ?: return
        b.set(
            CaptureRequest.CONTROL_AF_MODE,
            when {
                guard.active && canFocus && guard.focus == LockGuard.Focus.DISTANCE -> CameraMetadata.CONTROL_AF_MODE_OFF
                canFocus && (afAutoMode || guard.active && guard.focus == LockGuard.Focus.SINGLE) ->
                    CameraMetadata.CONTROL_AF_MODE_AUTO
                else -> CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_VIDEO
            },
        )
        if (guard.active && guard.focus == LockGuard.Focus.DISTANCE)
            guard.distance?.let { b.set(CaptureRequest.LENS_FOCUS_DISTANCE, it) }
        applyMetering(b)
        applyControls(b)
        b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
        try {
            s.setRepeatingRequest(b.build(), captureCallback, handler)
            if (trigger != null && canFocus) {
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
                s.capture(b.build(), captureCallback, handler)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
        } catch (e: Exception) {
            DiagLog.w(TAG, "초점·노출 요청 실패: ${e.message}")
        }
    }

    /** 캡처 결과로 지점 맞추기가 끝났는지, 노출이 자리 잡았는지 본다. */
    private fun handleFocusResult(request: CaptureRequest, result: CaptureResult) {
        val now = SystemClock.elapsedRealtime()
        if (afScanning && request.get(CaptureRequest.CONTROL_AF_MODE) == CameraMetadata.CONTROL_AF_MODE_AUTO) {
            val st = result.get(CaptureResult.CONTROL_AF_STATE)
            val locked = st == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                st == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
            // 트리거 직후 결과에는 이전 상태가 남아 있을 수 있어 잠깐은 보지 않는다
            if ((locked && now - afScanStartMs > AF_MIN_SCAN_MS) || now - afScanStartMs > AF_SCAN_TIMEOUT_MS) {
                afScanning = false
                if (!wantLock) {
                    // 그 지점 기준으로 연속 AF를 이어 간다
                    afAutoMode = false
                    updateRepeating(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                }
            }
        }
        if (aeLockPendingMs != 0L) {
            val ae = result.get(CaptureResult.CONTROL_AE_STATE)
            val settled = ae == CameraMetadata.CONTROL_AE_STATE_CONVERGED ||
                ae == CameraMetadata.CONTROL_AE_STATE_FLASH_REQUIRED
            val waited = now - aeLockPendingMs
            if ((settled && waited > AE_SETTLE_MIN_MS) || waited > AE_SETTLE_MAX_MS) {
                aeLockPendingMs = 0L
                aeLocked = true
                beginGuard()
                updateRepeating(null)
            }
        }
        if (guard.active && aeLocked && request.get(CaptureRequest.CONTROL_AE_LOCK) == true) checkLock(now, result)
    }

    private fun beginGuard() {
        val now = SystemClock.elapsedRealtime()
        guard.begin(now)
        guardLogMs = now + 1_500
    }

    /** 고정한 뒤에도 노출·초점이 움직이면 고정한 순간의 값을 직접 지정한다. */
    private fun checkLock(now: Long, result: CaptureResult) {
        val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
        val time = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
        val distance = result.get(CaptureResult.LENS_FOCUS_DISTANCE)
        val aeState = result.get(CaptureResult.CONTROL_AE_STATE)
        val afState = result.get(CaptureResult.CONTROL_AF_STATE)
        val exposure = if (iso == null || time == null || controls.manual) null
            else LockGuard.Exposure(iso, time, result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST))
        val afLocked = if (!canFocus || afAutoMode) null
            else afState == CameraMetadata.CONTROL_AF_STATE_FOCUSED_LOCKED ||
                afState == CameraMetadata.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED
        if (guard.onResult(now, exposure, support.manual && canSetFocusOff, afLocked, distance)) {
            DiagLog.w(TAG, "카메라가 고정을 지키지 않아 직접 붙잡음: 노출 ${if (guard.frozen != null) "값 지정" else "AE_LOCK"}, 초점 ${guard.focus}")
            updateRepeating(null)
        }
        if (guardLogMs != 0L && now >= guardLogMs) {
            guardLogMs = 0L
            DiagLog.i(TAG, "고정 상태: AE $aeState, AF $afState, ISO $iso, 노출 ${time?.div(1000)}µs, 초점 $distance, " +
                "방법 ${if (guard.frozen != null) "값 지정" else "AE_LOCK"}/${guard.focus}")
        }
    }

    // ---------------------------------------------------------------- 화면 조정

    /** 카메라를 열기 전이나 세션을 새로 만들기 전에 값을 넘겨받는다 (세션을 만들 때 적용된다). */
    fun restoreControls(value: ImageControls) {
        handler.post { controls = value }
    }

    /** 송출 중에 바로 바꾼다 (세션은 그대로, 반복 요청만). 값은 이미 이 카메라에 맞춰져 있다. */
    fun setControls(value: ImageControls) {
        handler.post {
            if (closed || value == controls) return@post
            val old = controls
            controls = value
            if (value.whiteBalance != old.whiteBalance) {
                awbLocked = false
                awbLockPendingMs = 0L
                if (value.whiteBalance == WhiteBalance.LOCK) {
                    // 자동으로 맞춰진 색이면 바로 붙잡고, 다른 모드였으면 자동이 자리 잡기를 기다린다
                    if (old.whiteBalance == WhiteBalance.AUTO && requestBuilder != null) awbLocked = true
                    else awbLockPendingMs = SystemClock.elapsedRealtime()
                }
            }
            if (guard.active) guard.rebaseExposure(SystemClock.elapsedRealtime()) // 밝기를 바꾸면 새 밝기에서 다시 붙잡는다
            if (old.manual && !value.manual && wantLock) {
                // 자동 노출로 돌아가면 먼저 노출을 맞춘 뒤 다시 고정한다
                aeLocked = false
                aeLockPendingMs = SystemClock.elapsedRealtime()
            }
            updateRepeating(null)
        }
    }

    private fun applyControls(b: CaptureRequest.Builder) {
        val manual = controls.manual && support.manual
        val frozen = guard.frozen.takeIf { !manual && aeLocked }
        b.set(CaptureRequest.CONTROL_AE_MODE,
            if (manual || frozen != null) CameraMetadata.CONTROL_AE_MODE_OFF else CameraMetadata.CONTROL_AE_MODE_ON)
        if (manual) {
            val frameNs = 1_000_000_000L / (openedFps?.upper ?: 30).coerceAtLeast(1)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, controls.iso.coerceIn(support.isoMin, support.isoMax))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, (1_000_000_000L / controls.shutter.coerceAtLeast(1))
                .coerceAtMost(frameNs).coerceIn(support.exposureMinNs, support.exposureMaxNs))
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, frameNs) // 셔터가 짧아도 FPS는 그대로
        }
        if (frozen != null) {
            b.set(CaptureRequest.SENSOR_SENSITIVITY, frozen.iso)
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, frozen.timeNs)
            b.set(CaptureRequest.SENSOR_FRAME_DURATION, 1_000_000_000L / (openedFps?.upper ?: 30).coerceAtLeast(1))
            frozen.boost?.let { b.set(CaptureRequest.CONTROL_POST_RAW_SENSITIVITY_BOOST, it) }
        }
        if (support.hasEv) b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION,
            (controls.ev.coerceIn(support.evMin, support.evMax) / support.evStep).roundToInt())
        if (controls.whiteBalance in support.whiteBalance) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, controls.whiteBalance.cameraMode)
            if (WhiteBalance.LOCK in support.whiteBalance) b.set(CaptureRequest.CONTROL_AWB_LOCK, awbLocked)
        }
        if (support.flash) b.set(CaptureRequest.FLASH_MODE,
            if (controls.torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF)
    }

    /** 자동 노출 값을 기억해 두고, 색이 자리 잡으면 고정한다. */
    private fun handleControlsResult(request: CaptureRequest, result: CaptureResult) {
        if (request.get(CaptureRequest.CONTROL_AE_MODE) != CameraMetadata.CONTROL_AE_MODE_OFF) {
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exposure = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            // 일부 기기는 센서 ISO 위에 디지털 증폭을 더 얹는다 (100 = 1배)
            val boost = result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST) ?: 100
            if (iso != null && exposure != null) autoExposure = (iso.toLong() * boost / 100).toInt() to exposure
        }
        if (awbLockPendingMs != 0L) {
            val waited = SystemClock.elapsedRealtime() - awbLockPendingMs
            val settled = result.get(CaptureResult.CONTROL_AWB_STATE) == CameraMetadata.CONTROL_AWB_STATE_CONVERGED
            if ((settled && waited > AE_SETTLE_MIN_MS) || waited > AE_SETTLE_MAX_MS) {
                awbLockPendingMs = 0L
                awbLocked = true
                updateRepeating(null)
            }
        }
    }

    private fun notifyFocus() {
        listener.onFocusChanged(focusPoint?.let { PointF(it.x, it.y) }, wantLock)
    }

    private fun applyMetering(b: CaptureRequest.Builder) {
        val p = focusPoint
        val region = p?.let { arrayOf(meteringRect(it)) }
        if (maxAfRegions > 0) b.set(CaptureRequest.CONTROL_AF_REGIONS, region ?: defaultAfRegions)
        if (maxAeRegions > 0) b.set(CaptureRequest.CONTROL_AE_REGIONS, region ?: defaultAeRegions)
    }

    /**
     * 출력 영상 기준 지점(0~1)을 센서 영역 좌표로. 출력(16:9 등)은 보이는 센서 영역 가운데를 잘라 쓴다.
     * CONTROL_ZOOM_RATIO를 쓰면 영역 좌표는 줌이 적용된 화면 기준이라 활성 영역 전체로 보면 된다.
     */
    private fun meteringRect(p: PointF): MeteringRectangle {
        val array = activeArray ?: return MeteringRectangle(0, 0, 0, 0, 0)
        val full = Rect(0, 0, array.width(), array.height())
        val base = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && zoomRange != null) full
        else legacyCrop?.let { Rect(it.left - array.left, it.top - array.top, it.right - array.left, it.bottom - array.top) } ?: full
        var vw = base.width().toFloat()
        var vh = vw / outputAspect
        if (vh > base.height()) {
            vh = base.height().toFloat()
            vw = vh * outputAspect
        }
        val cx = base.left + (base.width() - vw) / 2 + p.x * vw
        val cy = base.top + (base.height() - vh) / 2 + p.y * vh
        val half = vw / 16 // 보이는 폭의 1/8 크기 사각형
        val l = (cx - half).toInt().coerceIn(0, full.right - 1)
        val t = (cy - half).toInt().coerceIn(0, full.bottom - 1)
        val r = (cx + half).toInt().coerceIn(l + 1, full.right)
        val btm = (cy + half).toInt().coerceIn(t + 1, full.bottom)
        return MeteringRectangle(l, t, r - l, btm - t, MeteringRectangle.METERING_WEIGHT_MAX - 1)
    }

    /** 이 렌즈가 지원하지 않는 값이면 템플릿 기본값을 그대로 둔다. */
    private fun applyAntiFlicker(b: CaptureRequest.Builder) {
        if (antiFlicker.cameraMode in antiFlickerModes)
            b.set(CaptureRequest.CONTROL_AE_ANTIBANDING_MODE, antiFlicker.cameraMode)
    }

    /** 송출 중에도 바로 바꾼다 (세션은 그대로, 반복 요청만). 카메라를 열기 전에 부르면 열 때 적용된다. */
    fun setAntiFlicker(value: AntiFlicker) {
        handler.post {
            if (closed) return@post
            antiFlicker = value
            val b = requestBuilder ?: return@post
            val s = session ?: return@post
            if (value.cameraMode !in antiFlickerModes) {
                listener.onCameraNotice("이 렌즈는 깜빡임 방지 '${value.label}'을(를) 지원하지 않습니다")
                return@post
            }
            try {
                applyAntiFlicker(b)
                s.setRepeatingRequest(b.build(), captureCallback, handler)
                DiagLog.i(TAG, "깜빡임 방지: ${value.label}")
            } catch (e: Exception) {
                DiagLog.w(TAG, "깜빡임 방지 변경 실패: ${e.message}")
            }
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
        legacyCrop = Rect(left, top, left + w, top + h)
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
            handleFocusResult(request, result)
            handleControlsResult(request, result)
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
                // 렌즈가 바뀌면 같은 밝기라도 ISO·셔터가 달라진다
                if (active != lastActivePhysical && guard.active) guard.rebaseExposure(SystemClock.elapsedRealtime())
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
        private const val AF_MIN_SCAN_MS = 150L // 트리거 직후 이전 AF 상태를 무시하는 시간
        private const val AF_SCAN_TIMEOUT_MS = 3_000L // 지점 맞추기를 이만큼 기다리면 끝난 것으로 본다
        private const val AE_SETTLE_MIN_MS = 400L // 지점을 바꾼 뒤 노출이 새로 맞춰질 시간
        private const val AE_SETTLE_MAX_MS = 1_500L

        /**
         * 요청(cameraId, physicalId)을 실제로 열 대상으로 바꾼다.
         * - physicalId 없음 → cameraId 그대로
         * - physicalId가 cameraId에 속한 렌즈 → 그 논리 카메라 + 물리 렌즈 지정
         * - 속하지 않음 → cameraId의 자동 렌즈. 폰을 바꿔 끼우면 PC에 저장된 렌즈 ID가 새 폰에서는
         *   다른 카메라(예: 전면)의 ID일 수 있어서, 엉뚱한 카메라를 열지 않고 요청한 카메라를 자동 렌즈로 연다.
         */
        fun resolveTarget(manager: CameraManager, cameraId: String, physicalId: String?): CameraTarget {
            if (physicalId.isNullOrEmpty()) return CameraTarget(cameraId, null)
            val physicals = runCatching { manager.getCameraCharacteristics(cameraId).physicalCameraIds }
                .getOrDefault(emptySet())
            return if (physicalId in physicals) CameraTarget(cameraId, physicalId)
            else CameraTarget(cameraId, null, missingPhysicalId = physicalId)
        }
    }
}
