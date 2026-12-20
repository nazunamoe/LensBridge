package app.lensbridge

import android.content.Context
import android.hardware.camera2.CameraManager
import android.net.LocalSocket
import android.os.PowerManager
import android.os.SystemClock
import android.util.Log
import org.json.JSONObject
import java.io.BufferedOutputStream
import java.io.DataOutputStream
import java.io.IOException
import java.io.OutputStream

/**
 * PC 한 대와의 세션. control 메시지를 처리하고, 인코더 출력을 video 채널로,
 * 프레임 메타를 meta 채널로 보낸다. PC는 한 번에 하나만 붙는다(새 control이 오면 이전 것은 끊는다).
 */
class StreamSession(
    private val context: Context,
    private val events: Events,
) : CameraController.Listener, VideoEncoder.PacketSink {

    fun interface Events {
        fun onStateChanged(state: String)
    }

    /** control·세션 상태 보호. 소켓 쓰기는 채널별 락을 따로 써서, 느린 video가 카메라 스레드를 막지 않게 한다. */
    private val lock = Any()
    private val videoLock = Any()
    private val metaLock = Any()
    private var control: ControlConnection? = null
    private var videoSocket: LocalSocket? = null
    private var videoOut: DataOutputStream? = null
    private var videoNeedsKeyframe = true
    private var metaSocket: LocalSocket? = null
    private var metaOut: OutputStream? = null

    private var encoder: VideoEncoder? = null
    private var camera: CameraController? = null
    private var current: StreamConfig? = null
    private var thermalThrottled = false

    // ---------------------------------------------------------------- 채널 연결

    fun attachControl(socket: LocalSocket) {
        val old: ControlConnection?
        synchronized(lock) {
            old = control
            control = null
        }
        old?.close()
        stopStream()

        val conn = ControlConnection(socket, ::handle) { closed ->
            val wasCurrent = synchronized(lock) {
                if (control === closed) { control = null; true } else false
            }
            if (wasCurrent) {
                stopStream()
                closeVideo()
                closeMeta()
                events.onStateChanged("waiting")
            }
        }
        synchronized(lock) { control = conn }
        conn.start()
        events.onStateChanged("connected")
    }

    fun attachVideo(socket: LocalSocket) {
        closeVideo()
        val out = DataOutputStream(BufferedOutputStream(socket.outputStream, 1 shl 16))
        val config = encoder?.configData
        synchronized(videoLock) {
            videoSocket = socket
            videoOut = out
            videoNeedsKeyframe = true
            if (config != null) writePacketLocked(0, Protocol.FLAG_CONFIG, config)
        }
        encoder?.requestKeyframe()
    }

    fun attachMeta(socket: LocalSocket) {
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
            "setZoom" -> {
                val zoom = msg.optDouble("zoom", Double.NaN)
                if (!zoom.isNaN()) {
                    camera?.setZoom(zoom.toFloat())
                    current = current?.copy(zoom = zoom.toFloat())
                }
            }
            "setBitrate" -> {
                val kbps = msg.optInt("bitrateKbps", 0)
                if (kbps > 0) {
                    encoder?.setBitrate(kbps)
                    current = current?.copy(bitrateKbps = kbps)
                }
            }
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
        synchronized(lock) { control }?.send(message)
    }

    // ---------------------------------------------------------------- 스트림 시작/정지

    private fun startStream(config: StreamConfig) {
        stopStream()
        try {
            val manager = context.getSystemService(CameraManager::class.java)
            val target = CameraController.resolveTarget(manager, config.cameraId, config.physicalCameraId)
            val chars = manager.getCameraCharacteristics(target.openId)
            val stab = ResolvedStabilization.resolve(chars, config.stabilization, config.oisWithEis)

            val enc = VideoEncoder(config, this)
            val surface = enc.start()
            val cam = CameraController(context, this)
            synchronized(lock) {
                encoder = enc
                camera = cam
                current = config
                thermalThrottled = false
            }
            synchronized(videoLock) { videoNeedsKeyframe = true }
            cam.open(config, target, surface, stab)

            val applied = config.copy(stabilization = stab.effective).toJson()
                .put("ois", stab.oisOn)
                .put("encoder", enc.encoderName)
                .put("openedCameraId", target.openId)
                .put("physicalCameraId", target.physicalId ?: JSONObject.NULL)
            send(JSONObject().put("type", "started").put("applied", applied))
            events.onStateChanged("streaming")
            Log.i(TAG, "스트림 시작 $applied")
        } catch (e: Exception) {
            Log.e(TAG, "스트림 시작 실패", e)
            stopStream()
            send(JSONObject().put("type", "error").put("message", "시작 실패: ${e.message}"))
        }
    }

    fun stopStream() {
        val cam: CameraController?
        val enc: VideoEncoder?
        synchronized(lock) {
            cam = camera
            enc = encoder
            camera = null
            encoder = null
            current = null
        }
        // 카메라를 먼저 닫아야 인코더 Surface가 사라질 때 오류가 안 난다
        cam?.release()
        enc?.stop()
        if (cam != null || enc != null) events.onStateChanged(if (control != null) "connected" else "waiting")
    }

    fun shutdown() {
        stopStream()
        synchronized(lock) { control }?.close()
        closeVideo()
        closeMeta()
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
        send(info)
    }

    override fun onCameraNotice(message: String) {
        Log.i(TAG, message)
        send(JSONObject().put("type", "notice").put("message", message))
    }

    override fun onCameraError(message: String) {
        Log.e(TAG, message)
        send(JSONObject().put("type", "error").put("message", message))
    }

    // ---------------------------------------------------------------- 상태·발열

    /** StreamService가 주기적으로 부른다. 발열이 MODERATE 이상이면 비트레이트를 30% 낮춘다. */
    fun reportStatus(thermalStatus: Int, batteryPercent: Int, charging: Boolean) {
        val cfg = current
        if (cfg != null && !thermalThrottled && thermalStatus >= PowerManager.THERMAL_STATUS_MODERATE) {
            thermalThrottled = true
            val lowered = (cfg.bitrateKbps * 0.7).toInt()
            encoder?.setBitrate(lowered)
            current = cfg.copy(bitrateKbps = lowered)
            Log.w(TAG, "발열 상태 $thermalStatus → 비트레이트 ${lowered}kbps")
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
    }
}
