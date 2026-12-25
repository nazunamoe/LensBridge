package app.lensbridge

import android.Manifest
import android.content.Context
import android.content.SharedPreferences
import android.content.pm.PackageManager
import android.graphics.PointF
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.net.LocalSocket
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.SystemClock
import android.view.Surface
import java.io.IOException
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.roundToInt
import kotlinx.coroutines.flow.MutableStateFlow
import org.json.JSONArray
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
        val focusPoint: PointF? = null, // 초점·노출 지점 (출력 영상 기준 0~1), null이면 자동
        val aeAfLocked: Boolean = false,
    )
    val lens = MutableStateFlow(LensState())

    /** 화면 조정 값과 지금 카메라가 할 수 있는 것. 송출 중이 아니면 support가 null이다. */
    data class ControlState(
        val controls: ImageControls = ImageControls(), val support: ControlSupport? = null, val fps: Int = 30,
    )
    val controlState = MutableStateFlow(ControlState())

    /** 폰 화면 정보 표시용. 송출 중 1초마다 갱신한다. */
    data class Stats(
        val fps: Float = 0f, val mbps: Float = 0f,
        /** 센서가 찍은 순간 → 인코더가 내보낸 순간 (폰 안에서 걸린 시간). 잴 수 없으면 null */
        val phoneMs: Int? = null,
        /** 센서 → OBS 전체 지연 (PC가 재서 보내 준 값) */
        val totalMs: Int? = null,
        val tempC: Float? = null, val battery: Int = -1, val charging: Boolean = false,
        val ois: Boolean = false, val eis: String = "off",
    )
    val stats = MutableStateFlow(Stats())
    /** 원하는 색을 못 써서 바꿨을 때 그 이유 (설정 화면에 보여 준다). 없으면 빈 문자열. */
    val colorNote = MutableStateFlow("")

    // 인코더 스레드가 더하고 세션 스레드가 1초마다 차이를 읽는다
    private val frameCount = AtomicLong()
    private val byteCount = AtomicLong()
    private val phoneLatencySumUs = AtomicLong()
    private val phoneLatencyCount = AtomicLong()
    private var statsAtMs = 0L

    private val thread = HandlerThread("lb-session").apply { start() }
    private val handler = Handler(thread.looper)
    // 카메라 열기·닫기는 카메라 서비스 응답을 기다리며 몇 초씩 막힐 수 있어 세션 스레드와 분리한다.
    // 한 스레드에서 순서대로 처리하므로 이전 카메라가 다 닫힌 뒤에 다음 카메라가 열린다.
    private val cameraThread = HandlerThread("lb-camera").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private var preview: Surface? = null
    private var lastGood: StreamConfig? = null
    private var pending: JSONObject? = null
    private var openAttempt = 0
    private var changingFormat = false
    private var recovering = false
    private var closed = false

    fun interface Events {
        fun onStateChanged(state: String)
    }

    // 카메라 상태는 세션 핸들러에서만 바꾼다. 소켓 쓰기는 채널마다 전용 스레드가 한다.
    private var control: ControlConnection? = null
    private val videoSender = ChannelSender("video", VIDEO_QUEUE_BYTES, keyframeGated = true) {
        encoder?.requestKeyframe()
    }
    private val metaSender = ChannelSender("meta", META_QUEUE_BYTES, keyframeGated = false)
    private val audioSender = ChannelSender("audio", AUDIO_QUEUE_BYTES, keyframeGated = false)
    /** 폰 마이크. PC가 audio 채널을 열었을 때만 켠다 (세션 핸들러에서만 바꾼다). */
    private var audio: AudioCapture? = null

    @Volatile
    private var encoder: VideoEncoder? = null
    @Volatile
    private var camera: CameraController? = null
    private var current: StreamConfig? = null

    // 초점·노출: 카메라를 다시 열어도(렌즈 전환 등) 이어 간다. 송출을 새로 시작하면 자동으로.
    private var focusPoint: PointF? = null
    private var aeAfLocked = false
    // 화면 조정: 카메라를 다시 열어도 이어 간다. 송출을 새로 시작하면 PC가 보낸 값으로 (플래시는 항상 꺼짐).
    private var controls = ImageControls()
    // 지금 연 카메라 방향 (폰 화면 터치 위치를 출력 영상 좌표로 바꿀 때)
    private var sensorOrientation = 90
    private var frontFacing = false

    /** 최근 프레임의 노출 시간. PC가 소리를 영상의 노출 중앙에 맞출 때 쓴다 (pong에 실어 보낸다). */
    @Volatile
    private var lastExposureNs = 0L

    /** 인코더가 마지막으로 프레임을 내보낸 시각. 멈춤 감시에 쓴다. */
    @Volatile
    private var lastPacketMs = 0L

    // 발열: 사용자가 정한 비트레이트에 발열 단계별 비율을 곱해 적용한다.
    private var userBitrateKbps = 0
    private var bitrateCheck: BitrateCheck? = null
    private var liveBitrateIgnored = false // 이 폰의 인코더는 송출 중 비트레이트 변경을 무시한다 → 새로 만든다
    private var thermalFactor = 1.0
    private var coolSinceMs = 0L
    private val thermalThrottled get() = thermalFactor < 1.0

    /**
     * 미리보기와 함께 출력하면 멈추는 렌즈("카메라ID/물리ID"). 이 렌즈에서는 미리보기 없이 송출한다.
     * 기기에 저장해 두어 앱을 다시 켜도 처음 고를 때 멈췄다가 다시 시작하는 일을 반복하지 않는다.
     * (펌웨어가 바뀌면 다시 확인하도록 Build.FINGERPRINT별로 저장)
     */
    private val settings = AppSettings(context)
    private val prefs = settings.prefs
    /** 설정 화면에서 바꾼 값을 송출 중에도 바로 적용한다. SharedPreferences가 약한 참조로 들고 있어 필드로 잡아 둔다. */
    private val settingsListener = SharedPreferences.OnSharedPreferenceChangeListener { _, key ->
        handler.post {
            if (!closed) when (key) {
                AppSettings.ANTI_FLICKER -> camera?.setAntiFlicker(settings.antiFlicker)
                AppSettings.COLOR, AppSettings.RANGE -> applyColorSetting()
            }
        }
    }

    // 색: PC가 요청한 값. 폰 설정에서 직접 고르면 그 값이 이긴다.
    private var pcColor = ColorMode.BT709
    private var pcRange = ColorRange.LIMITED
    /** 지원한다고 했지만 실제로는 카메라가 거부한 HDR. 렌즈나 색 설정을 바꾸기 전까지 BT.709로 보낸다. */
    private var hdrBlocked = false
    private val stallPrefKey = "previewStalls:" + Build.FINGERPRINT
    private val previewStalls = prefs.getStringSet(stallPrefKey, emptySet())!!.toMutableSet()
    private fun lensKey(config: StreamConfig) = config.cameraId + "/" + (config.physicalCameraId ?: "")

    /** PC가 getLogs로 밀린 로그를 받아 간 뒤부터 실시간 로그를 보낸다 (순서가 섞이지 않게). */
    private var logsRequested = false

    init {
        prefs.registerOnSharedPreferenceChangeListener(settingsListener)
        DiagLog.listener = { line -> handler.post { if (logsRequested) send(logMessage(line)) } }
        if (previewStalls.isNotEmpty()) DiagLog.i(TAG, "미리보기 없이 쓰는 렌즈(저장됨): $previewStalls")
    }

    private fun logMessage(line: DiagLog.Line) = JSONObject()
        .put("type", "log").put("epoch", DiagLog.epoch).put("seq", line.seq).put("line", line.text)

    // ---------------------------------------------------------------- 채널 연결

    // 이전 연결의 늦은 종료 콜백이 새 세션을 정리하지 않도록 연결을 구분한다.
    private fun enqueue(socket: LocalSocket, needsControl: Boolean, attach: (LocalSocket) -> Unit) {
        val accepted = handler.post {
            try {
                if (closed || (needsControl && control == null)) socket.close() else attach(socket)
            } catch (e: IOException) {
                DiagLog.w(TAG, "채널 연결 실패", e)
                runCatching { socket.close() }
            }
        }
        if (!accepted) runCatching { socket.close() }
    }

    fun attachControl(socket: LocalSocket) {
        enqueue(socket, false, ::connect)
    }

    private fun connect(socket: LocalSocket) {
        DiagLog.i(TAG, if (control != null) "새 PC 연결 (이전 연결은 끊음)" else "PC 연결")
        val old = control
        control = null
        old?.close()
        stopStream()
        stopAudio()
        logsRequested = false

        videoSender.detach()
        metaSender.detach()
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
                    DiagLog.i(TAG, "PC 연결 끊김 → 송출 정지")
                    control = null
                    stopStream()
                    stopAudio()
                    videoSender.detach()
                    metaSender.detach()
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
        // 큰 키프레임을 한 번에 넘길 수 있게 (adb 쪽이 잠깐 느려도 전송 스레드가 덜 막힌다)
        runCatching { socket.sendBufferSize = 4 shl 20 }
        videoSender.attach(socket, encoder?.configData?.let { packet(0, Protocol.FLAG_CONFIG, it) })
        encoder?.requestKeyframe()
    }

    fun attachMeta(socket: LocalSocket) {
        enqueue(socket, true) { metaSender.attach(it) }
    }

    fun attachAudio(socket: LocalSocket) {
        enqueue(socket, true, ::connectAudio)
    }

    private fun connectAudio(socket: LocalSocket) {
        audioSender.attach(socket)
        if (context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            DiagLog.w(TAG, "마이크 권한 없음 → 폰 마이크를 보낼 수 없음")
            send(JSONObject().put("type", "audio").put("running", false).put("reason", "permission"))
            send(JSONObject().put("type", "notice").put("message", "폰 마이크를 쓰려면 LensBridge 앱에서 마이크 권한을 허용하세요"))
            return
        }
        if (audio == null) {
            val capture = AudioCapture { audioSender.offer(it) }
            if (!capture.start()) {
                send(JSONObject().put("type", "audio").put("running", false).put("reason", "open"))
                send(JSONObject().put("type", "notice").put("message", "폰 마이크를 열 수 없습니다 (다른 앱이 쓰는 중일 수 있음)"))
                return
            }
            audio = capture
        }
        send(
            JSONObject().put("type", "audio").put("running", true)
                .put("sampleRate", AudioCapture.SAMPLE_RATE).put("channels", AudioCapture.CHANNELS)
                .put("format", AudioCapture.FORMAT),
        )
    }

    private fun stopAudio() {
        audio?.stop()
        audio = null
        audioSender.detach()
    }

    // ---------------------------------------------------------------- control 메시지

    private fun handle(msg: JSONObject) {
        when (msg.optString("type")) {
            "hello" -> send(CapabilityProbe(context).probe())
            "start" -> {
                controls = ImageControls().patched(msg.optJSONObject("controls") ?: JSONObject()).copy(torch = false)
                startStream(StreamConfig.fromJson(msg))
            }
            "stop" -> {
                stopStream()
                send(JSONObject().put("type", "stopped"))
            }
            "requestKeyframe" -> encoder?.requestKeyframe()
            // PC가 다시 붙으면 끊겨 있던 동안의 로그를 받아 가고, 그 뒤로는 실시간으로 받는다
            "getLogs" -> {
                val lines = DiagLog.since(msg.optLong("epoch", -1), msg.optLong("after", 0))
                send(
                    JSONObject().put("type", "logs").put("epoch", DiagLog.epoch).put(
                        "lines",
                        JSONArray(lines.map { JSONObject().put("seq", it.seq).put("line", it.text) }),
                    ),
                )
                logsRequested = true
            }
            "reconfigure" -> reconfigure(StreamConfig.fromJson(msg))
            "setZoom" -> changeZoom(msg.optDouble("zoom").toFloat())
            "setFocus" -> changeFocus(
                PointF(msg.optDouble("x", 0.5).toFloat(), msg.optDouble("y", 0.5).toFloat()),
                msg.optBoolean("lock", false),
            )
            "setAeAfLock" -> changeLock(if (msg.optBoolean("toggle")) !aeAfLocked else msg.optBoolean("lock"))
            "resetFocus" -> changeFocus(null, false)
            "setLens" -> {
                val cfg = StreamConfig.fromJson(msg)
                changeLens(cfg.cameraId, cfg.physicalCameraId, cfg.zoom)
            }
            "setControls" -> changeControls { it.patched(msg) }
            "setBitrate" -> changeBitrate(msg.optInt("bitrateKbps", 0))
            "latency" -> stats.value = stats.value.copy(totalMs = msg.optInt("ms", -1).takeIf { it in 0..5000 })
            "ping" -> send(
                JSONObject()
                    .put("type", "pong")
                    .put("t", msg.opt("t"))
                    .put("deviceUs", SystemClock.elapsedRealtimeNanos() / 1000L)
                    .put("exposureNs", lastExposureNs),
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
            // 미리보기가 바뀔 때는 카메라를 닫았다 다시 연다. 열린 채 세션만 바꾸면 Galaxy(S25 Edge)에서
            // 미리보기를 뗀 뒤 인코더로 빈 화면(초록 노이즈)이 나갔다.
            current?.let { openCamera(it, reopen = true) }
        }
    }

    /** surface가 지금 쓰는 미리보기일 때만 뗀다 (먼저 닫히는 이전 화면이 새 화면의 미리보기를 끊지 않게). */
    fun clearPreview(surface: Surface) {
        handler.post {
            if (closed || preview !== surface) return@post
            preview = null
            current?.let { openCamera(it, reopen = true) } // setPreview와 같은 이유로 다시 연다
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

    /** 사용자(폰 화면·PC)가 정한 비트레이트. 발열 단계에 따라 낮춰 적용한다. */
    private fun changeBitrate(kbps: Int) {
        if (current == null) return
        if (kbps !in 500..200_000) {
            onCameraNotice("비트레이트 범위를 확인하세요")
            return
        }
        userBitrateKbps = kbps
        applyBitrate(if (thermalThrottled) " (발열로 ${(thermalFactor * 100).roundToInt()}% 적용)" else "")
        sendVideo()
    }

    private fun applyBitrate(reason: String) {
        val cfg = current ?: return
        val kbps = (userBitrateKbps * thermalFactor).roundToInt().coerceAtLeast(500)
        if (kbps != cfg.bitrateKbps) {
            // 카메라나 인코더를 바꾸는 중이면 지금 인코더에 요청만 한다 (다시 만들기가 겹치지 않게)
            val busy = changingFormat || pending != null
            if (!busy && (liveBitrateIgnored || encoder?.setBitrate(kbps) != true)) {
                DiagLog.i(TAG, "비트레이트 $kbps kbps$reason: 인코더를 새로 만들어 적용")
                bitrateCheck = null
                recovering = false
                replaceEncoder(cfg.copy(bitrateKbps = kbps))
                return
            }
            if (busy) encoder?.setBitrate(kbps)
            bitrateCheck = BitrateCheck(cfg.bitrateKbps, kbps, stats.value.mbps * 1000.0)
            current = cfg.copy(bitrateKbps = kbps)
            lastGood = lastGood?.copy(bitrateKbps = kbps)
            pending?.put("bitrateKbps", kbps)
        }
        lens.value = lens.value.copy(settings = current, throttled = thermalThrottled)
        DiagLog.i(TAG, "비트레이트 $kbps kbps$reason")
        send(JSONObject().put("type", "notice").put("message", "비트레이트 $kbps kbps$reason"))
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

    /**
     * PC가 해상도·FPS·비트레이트·안정화·HDR(·렌즈)을 바꿨다. 연결은 그대로 두고 비트레이트만이면 바로,
     * 나머지는 인코더와 카메라만 새로 만든다 (재연결보다 훨씬 빠르고 OBS 소스도 끊기지 않는다).
     */
    private fun reconfigure(req: StreamConfig) {
        val cfg = current ?: return
        if (req.codec != cfg.codec) {
            send(JSONObject().put("type", "error").put("message", "코덱은 다시 연결해야 바꿀 수 있습니다"))
            return
        }
        userBitrateKbps = req.bitrateKbps
        if (req.color != pcColor || req.cameraId != cfg.cameraId || req.physicalCameraId != cfg.physicalCameraId)
            hdrBlocked = false
        pcColor = req.color
        pcRange = req.range
        val applied = (req.bitrateKbps * thermalFactor).roundToInt().coerceAtLeast(500)
        val next = colored(cfg.copy(
            width = req.width, height = req.height, fps = req.fps, stabilization = req.stabilization,
            oisWithEis = req.oisWithEis, cameraId = req.cameraId,
            physicalCameraId = req.physicalCameraId, zoom = req.zoom, bitrateKbps = applied,
        ))
        if (next.copy(bitrateKbps = 0) == cfg.copy(bitrateKbps = 0)) {
            changeBitrate(req.bitrateKbps)
            return
        }
        DiagLog.i(TAG, "설정 바로 적용 (재연결 없음): ${next.width}x${next.height}@${next.fps}, " +
            "${next.bitrateKbps} kbps, 안정화 ${next.stabilization.wire}, 색 ${next.color.label} ${next.range.label}")
        recovering = false
        replaceEncoder(next)
    }

    // ---------------------------------------------------------------- 색

    /**
     * 원하는 색(폰 설정 > PC 요청)을 이 렌즈·코덱으로 낼 수 있는지 보고 설정에 넣는다.
     * 못 쓰면 송출을 끊지 않고 BT.709로 보내고 이유를 알린다.
     */
    private fun colored(cfg: StreamConfig): StreamConfig {
        val want = settings.color ?: pcColor
        val why = when {
            !want.isHdr -> null
            !cfg.isHevc -> "${want.label}은(는) HEVC에서만 됩니다. OBS에서 코덱을 HEVC로 바꾸세요"
            hdrBlocked -> "이 렌즈·해상도·FPS·보정 조합에서는 ${want.label} 촬영을 시작하지 못했습니다"
            else -> ColorSupport.whyNot(context, cfg.cameraId, cfg.physicalCameraId, want)
        }
        val note = if (why == null) "" else "$why · BT.709로 보냅니다"
        if (note != colorNote.value) {
            colorNote.value = note
            if (note.isNotEmpty()) {
                DiagLog.w(TAG, note)
                send(JSONObject().put("type", "notice").put("message", note))
            }
        }
        val mode = if (why == null) want else ColorMode.BT709
        // HDR은 Limited만 쓴다 (Full HDR은 받는 쪽 프로그램이 제대로 처리하지 못하는 경우가 많다)
        return cfg.copy(color = mode, range = if (mode.isHdr) ColorRange.LIMITED else settings.range ?: pcRange)
    }

    /** 폰 설정 화면에서 색을 바꿨다. 송출 중이면 인코더만 새로 만든다. */
    private fun applyColorSetting() {
        val cfg = current
        if (cfg == null) {
            colorNote.value = ""
            return
        }
        hdrBlocked = false
        val next = colored(cfg)
        if (next == cfg) return
        DiagLog.i(TAG, "색 변경: ${cfg.color.label} ${cfg.range.label} → ${next.color.label} ${next.range.label}")
        recovering = false
        replaceEncoder(next)
    }

    /** HDR로 카메라나 인코더를 시작하지 못했으면 BT.709로 바꿔 이어 간다. 바꿨으면 true. */
    private fun fallBackToSdr(reason: String): Boolean {
        val cfg = current ?: return false
        if (!cfg.color.isHdr || hdrBlocked || !(pending != null || changingFormat)) return false
        DiagLog.w(TAG, "HDR 시작 실패: $reason")
        hdrBlocked = true
        replaceEncoder(colored(cfg))
        return true
    }

    /** 지금 해상도·FPS·비트레이트를 PC에 알린다. 폰에서 바꾼 값을 PC가 옛 값으로 덮어쓰지 않게. */
    private fun sendVideo() {
        val cfg = current ?: return
        send(JSONObject().put("type", "video").put("width", cfg.width).put("height", cfg.height)
            .put("fps", cfg.fps).put("bitrateKbps", userBitrateKbps))
    }

    // Keep the control/video sockets and codec. New parameter sets precede the first keyframe.
    private fun replaceEncoder(config: StreamConfig) {
        changingFormat = true
        bitrateCheck = null
        lens.value = lens.value.copy(ready = false, message = "영상 설정 적용 중…")
        camera?.release()
        camera = null
        pending = null
        encoder?.let(::stopEncoderAfterCamera)
        encoder = null
        current = config
        try {
            videoSender.requireKeyframe()
            val enc = VideoEncoder(config, this)
            encoder = enc
            enc.start()
            lastPacketMs = SystemClock.elapsedRealtime()
            openCamera(config)
        } catch (e: Exception) {
            onCameraError("영상 설정 실패: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- 초점·노출

    /**
     * 폰 미리보기에서 누른 위치(미리보기 기준 0~1)로 초점·노출을 맞춘다.
     * @param displayRotation 화면 회전 (0/90/180/270). 미리보기는 화면에 맞게 돌려 보여 주므로 되돌려 계산한다.
     */
    fun focusAtView(u: Float, v: Float, displayRotation: Int, lock: Boolean) {
        handler.post { if (lens.value.ready) changeFocus(viewToFrame(u, v, displayRotation), lock) }
    }

    fun toggleAeAfLock() {
        handler.post { if (lens.value.ready) changeLock(!aeAfLocked) }
    }

    fun resetFocus() {
        handler.post { if (lens.value.ready) changeFocus(null, false) }
    }

    // ---------------------------------------------------------------- 화면 조정

    /** 폰 화면에서 화이트밸런스·밝기·수동 노출·플래시를 바꾼다. */
    fun adjust(change: (ImageControls) -> ImageControls) {
        handler.post { changeControls(change) }
    }

    private fun changeControls(change: (ImageControls) -> ImageControls) {
        val cfg = current ?: return
        val support = controlState.value.support ?: return
        val old = controls
        var next = change(old)
        if (next.torch && !support.flash) onCameraNotice("이 렌즈에서는 플래시를 켤 수 없습니다")
        if (next.manual && !support.manual) onCameraNotice("이 렌즈는 수동 노출을 지원하지 않습니다")
        // 수동으로 바꾸기만 했으면(값은 안 정함) 지금 밝기에서 이어지게 한다
        if (next.manual && !old.manual && next.iso == old.iso && next.shutter == old.shutter)
            camera?.autoExposure?.let { (iso, ns) -> next = next.seeded(iso, ns, support, cfg.fps) }
        next = next.coerced(support, cfg.fps)
        if (next.copy(ev = 0f, iso = 0, shutter = 0) != old.copy(ev = 0f, iso = 0, shutter = 0))
            DiagLog.i(TAG, "화면 조정: ${next.toJson()}")
        controls = next
        controlState.value = controlState.value.copy(controls = next)
        camera?.setControls(next)
        sendControls() // 요청한 값을 못 써서 바꿨을 수도 있으니 항상 알린다
    }

    private fun sendControls() = send(controls.toJson().put("type", "controls"))

    private fun viewToFrame(u: Float, v: Float, displayRotation: Int): PointF {
        // 미리보기는 센서 영상을 r도(시계 방향) 돌려 보여 준다. 전면 카메라는 좌우도 뒤집혀 있다.
        val uu = if (frontFacing) 1f - u else u
        val r = if (frontFacing) (sensorOrientation + displayRotation) % 360
        else (sensorOrientation - displayRotation + 360) % 360
        return when (r) {
            90 -> PointF(v, 1f - uu)
            180 -> PointF(1f - uu, 1f - v)
            270 -> PointF(1f - v, uu)
            else -> PointF(uu, v)
        }
    }

    private fun changeFocus(point: PointF?, lock: Boolean) {
        if (current == null) return
        if (point != null && (!point.x.isFinite() || !point.y.isFinite())) return // PC가 보낸 값 검사
        focusPoint = point
        aeAfLocked = lock
        camera?.setFocus(point, lock)
    }

    private fun changeLock(lock: Boolean) {
        if (current == null) return
        aeAfLocked = lock
        camera?.setLock(lock)
    }

    private fun handleFocusChanged(point: PointF?, locked: Boolean) {
        focusPoint = point
        aeAfLocked = locked
        lens.value = lens.value.copy(focusPoint = point, aeAfLocked = locked)
        val msg = JSONObject().put("type", "focus").put("locked", locked)
        point?.let { msg.put("x", it.x.toDouble()).put("y", it.y.toDouble()) } // 없으면 화면 전체 자동
        send(msg)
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
        DiagLog.i(TAG, "렌즈 변경 요청: ${lensKey(cfg)} → $id/${physical ?: ""}")
        hdrBlocked = false // 렌즈가 바뀌면 HDR을 다시 시도한다
        val next = colored(cfg.copy(cameraId = id, physicalCameraId = physical, zoom = zoom))
        // 렌즈마다 낼 수 있는 색이 다를 수 있다. 색이 바뀌면 인코더도 새로 만들어야 한다.
        if (next.color != cfg.color) replaceEncoder(next) else openCamera(next)
    }

    private fun startStream(request: StreamConfig, retry: Boolean = false) {
        DiagLog.i(TAG, "송출 시작 요청: ${request.toJson()}")
        stopStream()
        pcColor = request.color
        pcRange = request.range
        if (!retry) hdrBlocked = false
        val config = colored(request)
        try {
            val enc = VideoEncoder(config, this)
            encoder = enc
            enc.start()
            videoSender.requireKeyframe()
            userBitrateKbps = config.bitrateKbps
            focusPoint = null
            aeAfLocked = false
            thermalFactor = 1.0
            coolSinceMs = 0L
            lastPacketMs = SystemClock.elapsedRealtime()
            openCamera(config)
            handler.postDelayed(watchdog, WATCHDOG_INTERVAL_MS)
        } catch (e: Exception) {
            if (config.color.isHdr && !hdrBlocked) {
                DiagLog.w(TAG, "HDR 인코더 시작 실패", e)
                hdrBlocked = true
                startStream(request, retry = true)
            } else {
                fail("시작 실패: ${e.message}")
            }
        }
    }

    /**
     * @param reopen true면 지금 카메라를 쓰지 않고 닫았다 다시 연다 (복구할 때).
     * 같은 카메라 안에서 렌즈만 바뀌면 카메라를 연 채로 세션만 새로 만든다 (미리보기가 바뀔 때는 reopen).
     * 카메라를 닫고 여는 것은 몇 초씩 걸리고 기기에 따라 멈추기도 해서 가능하면 피한다.
     */
    private fun openCamera(requested: StreamConfig, reopen: Boolean = false) {
        val enc = encoder ?: return
        val old = camera
        var config = requested
        current = config
        pending = null
        lens.value = LensState(id = config.cameraId, message = "카메라 전환 중…", focusPoint = focusPoint, aeAfLocked = aeAfLocked)
        events.onStateChanged("connected")
        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val target = CameraController.resolveTarget(manager, config.cameraId, config.physicalCameraId)
            target.missingPhysicalId?.let { missing ->
                // PC에 저장된 렌즈가 이 기기에 없다 (다른 폰에서 고른 렌즈 등) → 자동 렌즈로
                config = config.copy(physicalCameraId = null)
                current = config
                onCameraNotice("렌즈 $missing 이(가) 카메라 ${config.cameraId}에 없어 자동 렌즈로 엽니다. OBS에서 렌즈를 다시 골라 주세요")
            }
            val chars = manager.getCameraCharacteristics(target.openId)
            val stab = ResolvedStabilization.resolve(chars, config.stabilization, config.oisWithEis)
            val range = if (Build.VERSION.SDK_INT >= 30) chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) else null
            val noPreview = lensKey(config) in previewStalls
            val view = preview.takeUnless { noPreview }
            lens.value = LensState(id = target.openId, settings = config, min = range?.lower ?: 1f,
                max = range?.upper ?: chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f,
                previewOff = noPreview, focusPoint = focusPoint, aeAfLocked = aeAfLocked)
            sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
            frontFacing = chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
            val support = ControlSupport.of(chars)
            controls = controls.coerced(support, config.fps)
            controlState.value = ControlState(controls, support, config.fps)
            val reuse = !reopen && old != null && old.canSwitchWithin(target)
            val cam = if (reuse) {
                old!!.restoreControls(controls)
                old.switchLens(config, target, view)
                old
            } else {
                old?.release()
                camera = null
                val camEvents = CameraEvents()
                CameraController(context, camEvents, cameraHandler, view).also {
                    camEvents.owner = it
                    camera = it
                    it.restoreFocus(focusPoint, aeAfLocked)
                    it.restoreControls(controls)
                    it.setAntiFlicker(settings.antiFlicker)
                    it.open(config, target, enc.inputSurface, stab)
                }
            }
            DiagLog.i(TAG, (if (reuse) "렌즈 전환(카메라 유지, 세션만 교체)" else "카메라 열기") +
                ": ${target.openId}/${target.physicalId ?: ""}, 미리보기 ${if (view != null) "있음" else "없음"}")
            pending = config.copy(stabilization = stab.effective).toJson()
                .put("ois", stab.oisOn).put("encoder", enc.encoderName).put("openedCameraId", target.openId)
            val attempt = ++openAttempt
            handler.postDelayed({
                if (openAttempt == attempt && camera === cam && pending != null) onCameraError("첫 프레임 대기 시간 초과")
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

    /**
     * 인코더 출력이 끊겼는지 1초마다 본다. 카메라가 열려 있는데(첫 프레임 대기 중이 아님)
     * 몇 초 동안 프레임이 없으면 멈춘 것으로 보고 복구한다. 기기별로 카메라가 조용히 멈추는
     * 경우(예: 미리보기 동시 출력)를 PC가 오래 기다리지 않게 한다.
     */
    private val watchdog: Runnable = object : Runnable {
        override fun run() {
            if (closed || current == null) return
            updateStats()
            val idle = SystemClock.elapsedRealtime() - lastPacketMs
            if (pending == null && !changingFormat && encoder != null && idle > ENCODER_STALL_MS) {
                lastPacketMs = SystemClock.elapsedRealtime() // 복구하는 동안 거듭 부르지 않게
                recoverStalled("인코더 출력이 ${idle / 1000}초 동안 없음")
            }
            handler.postDelayed(this, WATCHDOG_INTERVAL_MS)
        }
    }

    private fun updateStats() {
        val now = SystemClock.elapsedRealtime()
        val seconds = (now - statsAtMs) / 1000f
        val first = statsAtMs == 0L
        statsAtMs = now
        val frames = frameCount.getAndSet(0)
        val bytes = byteCount.getAndSet(0)
        val count = phoneLatencyCount.getAndSet(0)
        val sum = phoneLatencySumUs.getAndSet(0)
        if (first || seconds <= 0f) return
        checkBitrate(bytes, seconds)
        stats.value = stats.value.copy(
            fps = frames / seconds, mbps = bytes * 8 / seconds / 1e6f,
            phoneMs = if (count > 0) (sum / count / 1000).toInt() else null,
        )
    }

    private fun checkBitrate(bytes: Long, seconds: Float) {
        val check = bitrateCheck ?: return
        if (changingFormat || pending != null) return
        val followed = check.add(bytes, seconds.toDouble()) ?: return
        bitrateCheck = null
        if (followed) return
        val cfg = current ?: return
        liveBitrateIgnored = true
        DiagLog.w(TAG, "인코더가 비트레이트 변경을 무시함 → ${cfg.bitrateKbps} kbps로 새로 만듦 (다음부터는 바로)")
        recovering = false
        replaceEncoder(cfg)
    }

    /** 멈춘 인코더는 입력 버퍼를 돌려주지 않아 카메라만 다시 열어서는 안 풀린다. 인코더째 새로 만든다. */
    private fun recoverStalled(message: String) {
        DiagLog.e(TAG, message)
        val previous = lastGood ?: current
        if (!recovering && previous != null) {
            recovering = true
            onCameraNotice("$message · 인코더와 카메라를 다시 시작합니다")
            replaceEncoder(previous)
        } else {
            fail(message)
        }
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
        override fun onFocusChanged(point: PointF?, locked: Boolean) =
            onSession { this@StreamSession.handleFocusChanged(point, locked) }
        override fun onFrameMeta(meta: JSONObject) {
            if (camera === owner) this@StreamSession.onFrameMeta(meta)
        }
    }

    private fun fail(reason: String) {
        DiagLog.e(TAG, "송출 실패: $reason")
        stopStream()
        lens.value = LensState(message = reason)
        send(JSONObject().put("type", "error").put("message", reason))
        videoSender.detach()
    }

    private fun stopStream() {
        handler.removeCallbacks(watchdog)
        changingFormat = false
        lastGood = null
        pending = null
        recovering = false
        lens.value = LensState()
        controlState.value = ControlState()
        statsAtMs = 0L
        stats.value = stats.value.copy(fps = 0f, mbps = 0f, phoneMs = null, totalMs = null)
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
            DiagLog.listener = null
            prefs.unregisterOnSharedPreferenceChangeListener(settingsListener)
            val old = control
            control = null
            old?.close()
            stopStream()
            stopAudio()
            videoSender.stop()
            metaSender.stop()
            audioSender.stop()
            preview = null
            thread.quitSafely()
            cameraThread.quitSafely() // 줄 서 있는 카메라 닫기·인코더 정지는 마저 처리된다
        }
    }

    // ---------------------------------------------------------------- 인코더·카메라 콜백

    override fun onPacket(ptsUs: Long, flags: Long, framed: ByteArray) {
        lastPacketMs = SystemClock.elapsedRealtime()
        byteCount.addAndGet(framed.size.toLong())
        if (flags and Protocol.FLAG_CONFIG == 0L) {
            frameCount.incrementAndGet()
            // 카메라 타임스탬프가 다른 시계를 쓰는 기기에서는 말이 안 되는 값이 나오므로 뺀다
            val latency = SystemClock.elapsedRealtimeNanos() / 1000 - ptsUs
            if (latency in 0..5_000_000) {
                phoneLatencySumUs.addAndGet(latency)
                phoneLatencyCount.incrementAndGet()
            }
        }
        // 비워 둔 앞 12바이트에 헤더를 써서 복사 없이 보낸다
        ByteBuffer.wrap(framed, 0, VideoEncoder.HEADER_ROOM)
            .putLong((ptsUs and Protocol.PTS_MASK) or flags)
            .putInt(framed.size - VideoEncoder.HEADER_ROOM)
        videoSender.offer(
            framed,
            key = flags and Protocol.FLAG_KEYFRAME != 0L,
            keep = flags and Protocol.FLAG_CONFIG != 0L,
        )
    }

    override fun onEncoderError(message: String) {
        handler.post { if (!closed && encoder != null && !changingFormat) recoverStalled("인코더 오류: $message") }
    }

    /** 12바이트 헤더(pts|flags, 크기) + 본문을 한 덩어리로 (전송 스레드가 한 번에 쓴다). */
    private fun packet(ptsUs: Long, flags: Long, data: ByteArray): ByteArray =
        ByteBuffer.allocate(12 + data.size)
            .putLong((ptsUs and Protocol.PTS_MASK) or flags)
            .putInt(data.size)
            .put(data)
            .array()

    override fun onFrameMeta(meta: JSONObject) {
        lastExposureNs = meta.optLong("exposureNs", 0L)
        metaSender.offer((meta.toString() + "\n").toByteArray(Charsets.UTF_8))
    }

    override fun onStabilizationApplied(ois: Boolean, videoMode: String) {
        stats.value = stats.value.copy(ois = ois, eis = videoMode)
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
            sendVideo()
            sendControls()
            pending = null
            lastPacketMs = SystemClock.elapsedRealtime()
            encoder?.requestKeyframe()
            events.onStateChanged("streaming")
        }
        send(info.put("cameraId", state.id))
    }

    /** 멈춘 인코더는 입력 버퍼를 돌려주지 않으므로 인코더째 새로 만들고, 이 렌즈는 미리보기 없이 연다. */
    private fun handlePreviewStall() {
        val cfg = current ?: return
        if (!previewStalls.add(lensKey(cfg))) return
        prefs.edit().putStringSet(stallPrefKey, previewStalls.toSet()).apply()
        DiagLog.w(TAG, "렌즈 ${lensKey(cfg)}: 미리보기 동시 출력 시 멈춤 → 미리보기 없이 다시 시작 (기기에 저장)")
        send(JSONObject().put("type", "notice").put("message", PREVIEW_OFF_MESSAGE))
        replaceEncoder(cfg)
    }

    override fun onCameraNotice(message: String) {
        lens.value = lens.value.copy(message = message)
        DiagLog.i(TAG, message)
        send(JSONObject().put("type", "notice").put("message", message))
    }

    override fun onCameraError(message: String) {
        DiagLog.e(TAG, message)
        if (fallBackToSdr(message)) return
        val previous = lastGood
        if (!recovering && previous != null) {
            recovering = true
            // 복구는 카메라를 닫았다 다시 연다 (지금 카메라가 이상한 상태일 수 있으므로)
            if (changingFormat) replaceEncoder(previous) else openCamera(previous, reopen = true)
            if (current != null) onCameraNotice("$message · 이전 설정 복구 시도")
        } else {
            fail(message)
        }
    }

    // ---------------------------------------------------------------- 상태·발열

    /** StreamService가 5초마다 부른다. */
    fun reportStatus(thermalStatus: Int, batteryPercent: Int, charging: Boolean, tempC: Float?) {
        handler.post {
            if (closed) return@post
            stats.value = stats.value.copy(battery = batteryPercent, charging = charging, tempC = tempC)
            updateStatus(thermalStatus, batteryPercent, charging)
        }
    }

    private fun updateStatus(thermalStatus: Int, batteryPercent: Int, charging: Boolean) {
        if (current != null && userBitrateKbps > 0) updateThermal(thermalStatus)
        if (controls.torch && thermalStatus >= PowerManager.THERMAL_STATUS_SEVERE) {
            changeControls { it.copy(torch = false) }
            onCameraNotice("폰이 너무 뜨거워 플래시를 껐습니다")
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

    /**
     * 발열 단계가 오르면 바로 비트레이트를 낮추고(MODERATE 70%, SEVERE 50%, CRITICAL 이상 35%),
     * 내려간 상태가 1분 이어지면 한 단계씩 되돌린다 (오르내림을 반복하지 않게).
     */
    private fun updateThermal(status: Int) {
        val target = when {
            status >= PowerManager.THERMAL_STATUS_CRITICAL -> 0.35
            status >= PowerManager.THERMAL_STATUS_SEVERE -> 0.5
            status >= PowerManager.THERMAL_STATUS_MODERATE -> 0.7
            else -> 1.0
        }
        val now = SystemClock.elapsedRealtime()
        when {
            target < thermalFactor -> {
                thermalFactor = target
                coolSinceMs = 0L
                applyBitrate(" (발열 단계 $status: ${(target * 100).roundToInt()}%로 낮춤)")
            }
            target > thermalFactor -> {
                if (coolSinceMs == 0L) {
                    coolSinceMs = now
                } else if (now - coolSinceMs >= THERMAL_RECOVER_MS) {
                    thermalFactor = THERMAL_STEPS.first { it > thermalFactor }.coerceAtMost(target)
                    coolSinceMs = now
                    applyBitrate(
                        if (thermalFactor >= 1.0) " (온도가 내려가 원래대로)"
                        else " (온도가 내려가 ${(thermalFactor * 100).roundToInt()}%로 올림)",
                    )
                }
            }
            else -> coolSinceMs = 0L
        }
    }

    companion object {
        private const val TAG = "LB.Session"
        private const val FIRST_FRAME_TIMEOUT_MS = 10_000L
        private const val WATCHDOG_INTERVAL_MS = 1_000L
        private const val ENCODER_STALL_MS = 4_000L
        private const val THERMAL_RECOVER_MS = 60_000L
        private val THERMAL_STEPS = listOf(0.35, 0.5, 0.7, 1.0)
        /** 영상 대기열: 30Mbps 기준 약 0.8초. 넘으면 버리고 다음 키프레임부터 (지연이 쌓이지 않게). */
        private const val VIDEO_QUEUE_BYTES = 3 * 1024 * 1024
        private const val META_QUEUE_BYTES = 256 * 1024
        /** 오디오 대기열: 96 KB/s 기준 약 2초. 넘치면 쌓인 것을 버린다 (소리가 밀리지 않게). */
        private const val AUDIO_QUEUE_BYTES = 192 * 1024
        private const val PREVIEW_OFF_MESSAGE = "이 렌즈는 미리보기와 함께 쓰면 영상이 멈춰서 폰 미리보기를 끄고 송출합니다"
    }
}
