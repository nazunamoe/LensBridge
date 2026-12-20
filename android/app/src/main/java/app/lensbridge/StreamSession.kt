package app.lensbridge

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.LocalSocket
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import android.view.Surface
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONObject

/**
 * PC 한 대와의 세션. control 메시지를 처리하고, 인코더 출력을 video 채널로,
 * 프레임 메타를 meta 채널로 보낸다. PC는 한 번에 하나만 붙는다(새 control이 오면 이전 것은 끊는다).
 */
class StreamSession(
    private val context: Context,
    private val events: Events,
) : CameraController.Listener, VideoEncoder.PacketSink {

    data class LensState(
        val id: String = "", val physical: String? = null, val active: String = "",
        val zoom: Float = 1f, val min: Float = 1f, val max: Float = 1f,
        val message: String = "", val ready: Boolean = false,
        val settings: StreamConfig? = null, val throttled: Boolean = false,
        val previewOff: Boolean = false, // 이 렌즈는 미리보기 없이 송출 중 (폰 화면에 안내를 덮는다)
    )
    val lens = MutableStateFlow(LensState())
    private val thread = HandlerThread("lb-session").apply { start() }
    private val handler = Handler(thread.looper)
    // 카메라 열기·닫기는 카메라 서비스 응답을 기다리며 몇 초씩 막힐 수 있어 세션 스레드와 분리한다.
    // 한 스레드에서 순서대로 처리하므로 이전 카메라가 다 닫힌 뒤에 다음 카메라가 열린다.
    private val cameraThread = HandlerThread("lb-camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private var preview: Surface? = null
    private var lastGood: StreamConfig? = null
    private var pending: JSONObject? = null
    private var changingFormat = false
    private var recovering = false
    private var closed = false

    fun interface Events {
        fun onStateChanged(state: String)
    }

    // 카메라 상태는 세션 핸들러에서만 변경하고 인코더 출력은 별도 락으로 보호한다.
    private val videoLock = Any()
    private val metaLock = Any()
    private var control: ControlConnection? = null
    private var videoSocket: LocalSocket? = null
    private var videoOut: DataOutputStream? = null
    private var videoNeedsKeyframe = true
    private var metaSocket: LocalSocket? = null
    private var metaOut: OutputStream? = null

    private var encoder: VideoEncoder? = null
    @Volatile
    private var camera: CameraController? = null
    private var current: StreamConfig? = null
    private var thermalThrottled = false

    /** 미리보기와 함께 출력하면 멈추는 렌즈("카메라ID/물리ID"). 이 렌즈에서는 미리보기 없이 송출한다. */
    private val previewStalls = mutableSetOf<String>()
    private fun lensKey(config: StreamConfig) = config.cameraId + "/" + (config.physicalCameraId ?: "")

    // ---------------------------------------------------------------- 채널 연결

    // 이전 연결의 늦은 종료 콜백이 새 세션을 정리하지 않도록 연결을 구분한다.
    private fun enqueue(socket: LocalSocket, needsControl: Boolean, attach: (LocalSocket) -> Unit) {
        val accepted = handler.post {
            try {
                if (closed || (needsControl && control == null)) socket.close() else attach(socket)
            } catch (e: IOException) {
                Log.w(TAG, "채널 연결 실패", e)
                runCatching { socket.close() }
            }
        }
        if (!accepted) runCatching { socket.close() }
    }

    fun attachControl(socket: LocalSocket) {
        enqueue(socket, false, ::connect)
    }

    private fun connect(socket: LocalSocket) {
        val old = control
        control = null
        old?.close()
        stopStream()

        closeVideo()
        closeMeta()
        lateinit var conn: ControlConnection
        conn = ControlConnection(socket, { msg ->
            handler.post {
                if (!closed && control === conn) {
                    runCatching { handle(msg) }.onFailure { onCameraError(it.message ?: "제어 오류") }
                }
            }
        }) { ended ->
            handler.post {
                if (control === ended) {
                    control = null
                    stopStream()
                    closeVideo()
                    closeMeta()
                    events.onStateChanged("waiting")
                }
            }
        }
        control = conn
        conn.start()
        events.onStateChanged("connected")
    }

    fun attachVideo(socket: LocalSocket) {
        enqueue(socket, true, ::connectVideo)
    }

    private fun connectVideo(socket: LocalSocket) {
        closeVideo()
        val out = DataOutputStream(BufferedOutputStream(socket.outputStream, 1 shl 16))
        synchronized(videoLock) {
            val config = encoder?.configData
            videoSocket = socket
            videoOut = out
            videoNeedsKeyframe = true
            if (config != null) writePacketLocked(0, Protocol.FLAG_CONFIG, config)
        }
        encoder?.requestKeyframe()
    }

    fun attachMeta(socket: LocalSocket) {
        enqueue(socket, true, ::connectMeta)
    }

    private fun connectMeta(socket: LocalSocket) {
        closeMeta()
        synchronized(metaLock) {
            metaSocket = socket
            metaOut = BufferedOutputStream(socket.outputStream, 1 shl 14)
        }
    }

    // ---------------------------------------------------------------- control 메시지

    private fun handle(msg: JSONObject) {
        when (msg.optString("type")) {
            "hello" -> send(CapabilityProbe(context).probe())
            "start" -> startStream(StreamConfig.fromJson(msg))
            "stop" -> {
                stopStream()
                send(JSONObject().put("type", "stopped"))
            }
            "requestKeyframe" -> encoder?.requestKeyframe()
            "setZoom" -> changeZoom(msg.optDouble("zoom").toFloat())
            "setLens" -> {
                val cfg = StreamConfig.fromJson(msg)
                changeLens(cfg.cameraId, cfg.physicalCameraId, cfg.zoom)
            }
            "setBitrate" -> changeBitrate(msg.optInt("bitrateKbps", 0))
            "ping" -> send(
                JSONObject()
                    .put("type", "pong")
                    .put("t", msg.opt("t"))
                    .put("deviceUs", SystemClock.elapsedRealtimeNanos() / 1000L),
            )
            else -> send(JSONObject().put("type", "error").put("message", "알 수 없는 메시지: ${msg.optString("type")}"))
        }
    }

    private fun send(message: JSONObject) {
        control?.send(message)
    }

    // ---------------------------------------------------------------- 스트림 시작/정지

    fun setPreview(surface: Surface?) {
        handler.post {
            if (closed || preview === surface) return@post
            preview = surface
            current?.let { openCamera(it) }
        }
    }

    /** surface가 지금 쓰는 미리보기일 때만 뗀다 (먼저 닫히는 이전 화면이 새 화면의 미리보기를 끊지 않게). */
    fun clearPreview(surface: Surface) {
        handler.post {
            if (closed || preview !== surface) return@post
            preview = null
            current?.let { openCamera(it) }
        }
    }

    fun selectLens(id: String, physical: String?) {
        handler.post { changeLens(id, physical, 1f) }
    }

    fun zoom(value: Float) {
        handler.post { changeZoom(value) }
    }

    fun quality(kbps: Int) {
        handler.post { if (lens.value.ready) changeBitrate(kbps) }
    }

    private fun changeBitrate(kbps: Int, thermal: Boolean = false) {
        val cfg = current ?: return
        when {
            kbps !in 500..200_000 -> onCameraNotice("비트레이트 범위를 확인하세요")
            thermalThrottled && kbps > cfg.bitrateKbps -> onCameraNotice("발열로 화질을 제한하고 있습니다")
            encoder?.setBitrate(kbps) != true -> onCameraNotice("인코더가 화질 변경을 거부했습니다")
            else -> {
                if (thermal) thermalThrottled = true
                current = cfg.copy(bitrateKbps = kbps)
                lastGood = lastGood?.copy(bitrateKbps = kbps)
                pending?.put("bitrateKbps", kbps)
                lens.value = lens.value.copy(settings = current, throttled = thermalThrottled)
                send(JSONObject().put("type", "notice").put("message", "비트레이트 ${kbps} kbps"))
            }
        }
    }

    fun videoMode(width: Int, height: Int, fps: Int, expected: StreamConfig) {
        handler.post {
            val cfg = current ?: return@post
            if (!lens.value.ready || cfg.cameraId != expected.cameraId ||
                cfg.physicalCameraId != expected.physicalCameraId) return@post
            val next = cfg.copy(width = width, height = height, fps = fps)
            if (next != cfg) replaceEncoder(next)
        }
    }

    // Keep the control/video sockets and codec. New parameter sets precede the first keyframe.
    private fun replaceEncoder(config: StreamConfig) {
        changingFormat = true
        lens.value = lens.value.copy(ready = false, message = "영상 설정 적용 중…")
        camera?.release()
        camera = null
        pending = null
        encoder?.let(::stopEncoderAfterCamera)
        encoder = null
        try {
            synchronized(videoLock) { videoNeedsKeyframe = true }
            val enc = VideoEncoder(config, this)
            encoder = enc
            enc.start()
            openCamera(config)
        } catch (e: Exception) {
            onCameraError("영상 설정 실패: ${e.message}")
        }
    }

    private fun changeZoom(value: Float) {
        if (!value.isFinite() || value <= 0) return
        if (current?.physicalCameraId != null) {
            onCameraNotice("자동 렌즈에서 줌을 조절할 수 있습니다")
            return
        }
        current = current?.copy(zoom = value)
        camera?.setZoom(value)
    }

    private fun changeLens(id: String, physical: String?, zoom: Float) {
        val cfg = current ?: return
        if (changingFormat) return
        if (cfg.cameraId == id && cfg.physicalCameraId == physical) {
            if (physical == null) changeZoom(zoom)
            return
        }
        recovering = false
        openCamera(cfg.copy(cameraId = id, physicalCameraId = physical, zoom = zoom))
    }

    private fun startStream(config: StreamConfig) {
        stopStream()
        try {
            val enc = VideoEncoder(config, this)
            encoder = enc
            enc.start()
            synchronized(videoLock) { videoNeedsKeyframe = true }
            thermalThrottled = false
            openCamera(config)
        } catch (e: Exception) {
            fail("시작 실패: ${e.message}")
        }
    }

    private fun openCamera(config: StreamConfig) {
        val enc = encoder ?: return
        camera?.release()
        camera = null
        current = config
        pending = null
        lens.value = LensState(id = config.cameraId, message = "카메라 전환 중…")
        events.onStateChanged("connected")
        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val target = CameraController.resolveTarget(manager, config.cameraId, config.physicalCameraId)
            val chars = manager.getCameraCharacteristics(target.openId)
            val stab = ResolvedStabilization.resolve(chars, config.stabilization, config.oisWithEis)
            val range = if (Build.VERSION.SDK_INT >= 30) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            val noPreview = lensKey(config) in previewStalls
            lens.value = LensState(id = target.openId, settings = config, min = range?.lower ?: 1f,
                max = range?.upper ?: chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f,
                previewOff = noPreview)
            val camEvents = CameraEvents()
            val cam = CameraController(context, camEvents, cameraHandler, preview.takeUnless { noPreview })
            camEvents.owner = cam
            camera = cam
            pending = config.copy(stabilization = stab.effective).toJson()
                .put("ois", stab.oisOn).put("encoder", enc.encoderName).put("openedCameraId", target.openId)
            cam.open(config, target, enc.inputSurface, stab)
            handler.postDelayed({
                if (camera === cam && pending != null) onCameraError("첫 프레임 대기 시간 초과")
            }, FIRST_FRAME_TIMEOUT_MS) // 이전 카메라 닫기를 기다리는 시간까지 들어간다
        } catch (e: Exception) {
            onCameraError("카메라 시작 실패: ${e.message}")
        }
    }

    /**
     * 카메라를 먼저 닫아야 인코더 Surface가 사라질 때 오류가 안 난다. 카메라 닫기는 카메라 스레드에
     * 줄 서 있으므로 그 뒤에 인코더를 멈춘다. 그 사이 나오는 옛 인코더 출력은 바로 버린다.
     */
    private fun stopEncoderAfterCamera(enc: VideoEncoder) {
        enc.detach()
        cameraHandler.post { enc.stop() }
    }

    /** 카메라 콜백은 카메라 스레드에서 오므로 세션 스레드로 옮기고, 이미 바뀐 카메라의 늦은 콜백은 버린다. */
    private inner class CameraEvents : CameraController.Listener {
        var owner: CameraController? = null

        private fun onSession(block: () -> Unit) {
            handler.post { if (!closed && owner != null && camera === owner) block() }
        }

        override fun onStabilizationApplied(ois: Boolean, videoMode: String) =
            onSession { this@StreamSession.onStabilizationApplied(ois, videoMode) }
        override fun onLensChanged(info: JSONObject) = onSession { this@StreamSession.onLensChanged(info) }
        override fun onCameraNotice(message: String) = onSession { this@StreamSession.onCameraNotice(message) }
        override fun onCameraError(message: String) = onSession { this@StreamSession.onCameraError(message) }
        override fun onPreviewStall() = onSession { this@StreamSession.handlePreviewStall() }
        override fun onFrameMeta(meta: JSONObject) {
            if (camera === owner) this@StreamSession.onFrameMeta(meta) // metaLock으로 보호됨
        }
    }

    private fun fail(reason: String) {
        stopStream()
        lens.value = LensState(message = reason)
        send(JSONObject().put("type", "error").put("message", reason))
        closeVideo()
    }

    private fun stopStream() {
        changingFormat = false
        lastGood = null
        pending = null
        recovering = false
        lens.value = LensState()
        val cam = camera
        val enc = encoder
        camera = null
        encoder = null
        current = null
        cam?.release()
        enc?.let(::stopEncoderAfterCamera)
        if (!closed && (cam != null || enc != null)) events.onStateChanged(if (control != null) "connected" else "waiting")
    }

    fun shutdown() {
        handler.post {
            closed = true
            val old = control
            control = null
            old?.close()
            stopStream()
            closeVideo()
            closeMeta()
            preview = null
            thread.quitSafely()
            cameraThread.quitSafely() // 줄 서 있는 카메라 닫기·인코더 정지는 마저 처리된다
        }
    }

    // ---------------------------------------------------------------- 인코더·카메라 콜백

    override fun onPacket(ptsUs: Long, flags: Long, data: ByteArray) {
        synchronized(videoLock) {
            if (videoOut == null) return
            val isConfig = flags and Protocol.FLAG_CONFIG != 0L
            val isKey = flags and Protocol.FLAG_KEYFRAME != 0L
            if (!isConfig && videoNeedsKeyframe) {
                if (!isKey) return // 새로 붙은 클라이언트는 키프레임부터 받는다
                videoNeedsKeyframe = false
            }
            writePacketLocked(ptsUs, flags, data)
        }
    }

    private fun writePacketLocked(ptsUs: Long, flags: Long, data: ByteArray) {
        val out = videoOut ?: return
        try {
            out.writeLong((ptsUs and Protocol.PTS_MASK) or flags)
            out.writeInt(data.size)
            out.write(data)
            out.flush()
        } catch (e: IOException) {
            Log.i(TAG, "video 채널 끊김: ${e.message}")
            videoOut = null
            runCatching { videoSocket?.close() }
            videoSocket = null
        }
    }

    override fun onFrameMeta(meta: JSONObject) {
        synchronized(metaLock) {
            val out = metaOut ?: return
            try {
                out.write((meta.toString() + "\n").toByteArray(Charsets.UTF_8))
                out.flush()
            } catch (e: IOException) {
                metaOut = null
                runCatching { metaSocket?.close() }
                metaSocket = null
            }
        }
    }

    override fun onStabilizationApplied(ois: Boolean, videoMode: String) {
        send(JSONObject().put("type", "stabilization").put("ois", ois).put("videoMode", videoMode))
    }

    override fun onLensChanged(info: JSONObject) {
        val active = if (info.isNull("activePhysicalId")) "" else info.optString("activePhysicalId")
        val fixed = active.takeIf { info.optBoolean("fixed") }
        val state = lens.value.copy(active = active, physical = fixed, ready = true,
            zoom = info.optDouble("zoom", 1.0).toFloat())
        current = current?.copy(cameraId = state.id, physicalCameraId = fixed, zoom = state.zoom)
        lens.value = state.copy(settings = current, throttled = thermalThrottled)
        lastGood = current
        changingFormat = false
        recovering = false
        pending?.let { applied ->
            applied.put("physicalCameraId", fixed ?: JSONObject.NULL).put("zoom", state.zoom.toDouble())
            send(JSONObject().put("type", "started").put("applied", applied))
            pending = null
            encoder?.requestKeyframe()
            events.onStateChanged("streaming")
        }
        send(info.put("cameraId", state.id))
    }

    /** 멈춘 인코더는 입력 버퍼를 돌려주지 않으므로 인코더째 새로 만들고, 이 렌즈는 미리보기 없이 연다. */
    private fun handlePreviewStall() {
        val cfg = current ?: return
        if (!previewStalls.add(lensKey(cfg))) return
        send(JSONObject().put("type", "notice").put("message", PREVIEW_OFF_MESSAGE))
        replaceEncoder(cfg)
    }

    override fun onCameraNotice(message: String) {
        lens.value = lens.value.copy(message = message)
        Log.i(TAG, message)
        send(JSONObject().put("type", "notice").put("message", message))
    }

    override fun onCameraError(message: String) {
        Log.e(TAG, message)
        val previous = lastGood
        if (!recovering && previous != null) {
            recovering = true
            if (changingFormat) replaceEncoder(previous) else openCamera(previous)
            if (current != null) onCameraNotice("$message · 이전 설정 복구 시도")
        } else {
            fail(message)
        }
    }

    // ---------------------------------------------------------------- 상태·발열

    /** StreamService가 주기적으로 부른다. 발열이 MODERATE 이상이면 비트레이트를 30% 낮춘다. */
    fun reportStatus(thermalStatus: Int, batteryPercent: Int, charging: Boolean) {
        handler.post { if (!closed) updateStatus(thermalStatus, batteryPercent, charging) }
    }

    private fun updateStatus(thermalStatus: Int, batteryPercent: Int, charging: Boolean) {
        val cfg = current
        if (cfg != null && !thermalThrottled && thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            changeBitrate((cfg.bitrateKbps * 0.7).toInt().coerceAtLeast(500), thermal = true)
        }
        send(
            JSONObject()
                .put("type", "status")
                .put("thermal", thermalStatus)
                .put("battery", batteryPercent)
                .put("charging", charging)
                .put("bitrateKbps", current?.bitrateKbps ?: 0)
                .put("throttled", thermalThrottled),
        )
    }

    private fun closeVideo() {
        synchronized(videoLock) {
            runCatching { videoOut?.close() }
            runCatching { videoSocket?.close() }
            videoOut = null
            videoSocket = null
        }
    }

    private fun closeMeta() {
        synchronized(metaLock) {
            runCatching { metaOut?.close() }
            runCatching { metaSocket?.close() }
            metaOut = null
            metaSocket = null
        }
    }

    companion object {
        private const val TAG = "LB.Session"
        private const val FIRST_FRAME_TIMEOUT_MS = 10_000L
        private const val PREVIEW_OFF_MESSAGE = "이 렌즈는 미리보기와 함께 쓰면 영상이 멈춰서 폰 미리보기를 끄고 송출합니다"
    }
}
