package app.lensbridge

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaCodecList
import android.media.MediaFormat
import android.os.Build
import android.os.Bundle
import android.view.Surface
import java.nio.ByteBuffer

/**
 * 하드웨어 인코더. 카메라가 inputSurface에 그리면 Annex-B 패킷이 sink로 나온다.
 * PTS는 카메라 SENSOR_TIMESTAMP(ns)/1000 과 같은 기준이라 meta 채널과 맞출 수 있다.
 */
class VideoEncoder(
    private val config: StreamConfig,
    private val sink: PacketSink,
) {
    fun interface PacketSink {
        /**
         * @param framed 앞 [HEADER_ROOM]바이트를 비워 둔 패킷. 받는 쪽이 그 자리에 헤더를 써서 그대로 보낸다
         *   (인코더 버퍼에서 한 번만 복사).
         */
        fun onPacket(ptsUs: Long, flags: Long, framed: ByteArray)

        /** 인코더가 오류로 멈췄다 (출력 루프가 끝남). 받는 쪽이 바로 복구하게 한다. */
        fun onEncoderError(message: String) {}
    }

    private lateinit var codec: MediaCodec
    lateinit var inputSurface: Surface
        private set

    /** 나중에 붙는 video 채널에 먼저 보내 줄 코덱 설정(VPS/SPS/PPS). */
    @Volatile
    var configData: ByteArray? = null
        private set

    @Volatile
    private var running = false

    /** detach() 뒤로는 출력을 sink에 넘기지 않는다 (교체된 인코더의 남은 출력이 새 스트림에 섞이지 않게). */
    @Volatile
    private var detached = false

    fun detach() {
        detached = true
    }
    private var drainThread: Thread? = null

    var encoderName: String = ""
        private set

    fun start(): Surface {
        val mime = if (config.isHevc) MediaFormat.MIMETYPE_VIDEO_HEVC else MediaFormat.MIMETYPE_VIDEO_AVC
        val format = MediaFormat.createVideoFormat(mime, config.width, config.height).apply {
            setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatSurface)
            setInteger(MediaFormat.KEY_BIT_RATE, config.bitrateKbps * 1000)
            setInteger(MediaFormat.KEY_FRAME_RATE, config.fps)
            setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
            setInteger(MediaFormat.KEY_PRIORITY, 0) // 실시간
            setInteger(MediaFormat.KEY_MAX_B_FRAMES, 0)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                // 인코더가 프레임을 쌓아 두지 않고 바로 내보내도록 (지연 최소화)
                setInteger(MediaFormat.KEY_LATENCY, 1)
            }
            setInteger(
                MediaFormat.KEY_COLOR_RANGE,
                if (config.range == ColorRange.FULL) MediaFormat.COLOR_RANGE_FULL else MediaFormat.COLOR_RANGE_LIMITED,
            )
            if (config.hdr && config.isHevc) {
                setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain10)
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT2020)
                setInteger(
                    MediaFormat.KEY_COLOR_TRANSFER,
                    if (config.color == ColorMode.PQ) MediaFormat.COLOR_TRANSFER_ST2084 else MediaFormat.COLOR_TRANSFER_HLG,
                )
            } else {
                if (config.isHevc) {
                    setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.HEVCProfileMain)
                }
                setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT709)
                setInteger(MediaFormat.KEY_COLOR_TRANSFER, MediaFormat.COLOR_TRANSFER_SDR_VIDEO)
            }
        }

        val name = pickEncoder(mime, format)
            ?: throw IllegalStateException("$mime ${config.width}x${config.height}@${config.fps} 인코더 없음")
        encoderName = name
        codec = MediaCodec.createByCodecName(name)

        val caps = codec.codecInfo.getCapabilitiesForType(mime)
        if (caps.encoderCapabilities.isBitrateModeSupported(MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)) {
            format.setInteger(MediaFormat.KEY_BITRATE_MODE, MediaCodecInfo.EncoderCapabilities.BITRATE_MODE_CBR)
        }

        codec.configure(format, null, null, MediaCodec.CONFIGURE_FLAG_ENCODE)
        inputSurface = codec.createInputSurface()
        codec.start()

        running = true
        drainThread = Thread(::drainLoop, "lb-encoder").apply { start() }
        DiagLog.i(TAG, "인코더 시작: $name $format")
        return inputSurface
    }

    /** 하드웨어 인코더를 우선 고른다. 소프트웨어 인코더는 4K60을 못 따라간다. */
    private fun pickEncoder(mime: String, format: MediaFormat): String? {
        val list = MediaCodecList(MediaCodecList.REGULAR_CODECS)
        val candidates = list.codecInfos.filter { info ->
            info.isEncoder && info.supportedTypes.any { it.equals(mime, ignoreCase = true) } &&
                runCatching { info.getCapabilitiesForType(mime).isFormatSupported(withoutUnsupportedKeys(format)) }
                    .getOrDefault(false)
        }
        return (candidates.firstOrNull { it.isHardwareAccelerated } ?: candidates.firstOrNull())?.name
            ?: list.findEncoderForFormat(format)
    }

    /** isFormatSupported는 모르는 키가 있으면 false를 주는 기기가 있어서 핵심 키만 남긴다. */
    private fun withoutUnsupportedKeys(src: MediaFormat): MediaFormat =
        MediaFormat.createVideoFormat(
            src.getString(MediaFormat.KEY_MIME)!!,
            src.getInteger(MediaFormat.KEY_WIDTH),
            src.getInteger(MediaFormat.KEY_HEIGHT),
        ).apply {
            setInteger(MediaFormat.KEY_FRAME_RATE, src.getInteger(MediaFormat.KEY_FRAME_RATE))
            if (src.containsKey(MediaFormat.KEY_PROFILE)) {
                setInteger(MediaFormat.KEY_PROFILE, src.getInteger(MediaFormat.KEY_PROFILE))
            }
        }

    private fun drainLoop() {
        val info = MediaCodec.BufferInfo()
        try {
            while (running) {
                val index = codec.dequeueOutputBuffer(info, 10_000)
                when {
                    index >= 0 -> {
                        val buffer = codec.getOutputBuffer(index)
                        if (buffer != null && info.size > 0 && !detached) emit(buffer, info)
                        codec.releaseOutputBuffer(index, false)
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
                    }
                    index == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        logOutputColor(codec.outputFormat)
                        // 대부분 CODEC_CONFIG 버퍼로도 오지만, csd로만 주는 인코더 대비
                        if (configData == null) configFromFormat(codec.outputFormat)?.let {
                            configData = it
                            if (!detached) sink.onPacket(0, Protocol.FLAG_CONFIG, ByteArray(HEADER_ROOM) + it)
                        }
                    }
                }
            }
        } catch (e: IllegalStateException) { // MediaCodec.CodecException 포함
            if (running) {
                DiagLog.e(TAG, "인코더 루프 오류", e)
                // 멈춤 감시(4초)를 기다리지 않고 바로 알린다. 이미 바뀐 인코더면 알리지 않는다.
                if (!detached) sink.onEncoderError(e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun emit(buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
        buffer.position(info.offset)
        buffer.limit(info.offset + info.size)
        val framed = ByteArray(HEADER_ROOM + info.size)
        buffer.get(framed, HEADER_ROOM, info.size)

        val flags = when {
            info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG != 0 -> {
                configData = framed.copyOfRange(HEADER_ROOM, framed.size)
                Protocol.FLAG_CONFIG
            }
            info.flags and MediaCodec.BUFFER_FLAG_KEY_FRAME != 0 -> Protocol.FLAG_KEYFRAME
            else -> 0L
        }
        sink.onPacket(info.presentationTimeUs, flags, framed)
    }

    /** 요청한 색과 인코더가 실제로 쓰겠다고 한 색이 다른 기기가 있어 로그로 남긴다. */
    private fun logOutputColor(f: MediaFormat) {
        fun key(k: String) = if (f.containsKey(k)) f.getInteger(k) else 0
        val standard = when (key(MediaFormat.KEY_COLOR_STANDARD)) {
            MediaFormat.COLOR_STANDARD_BT709 -> "BT.709"
            MediaFormat.COLOR_STANDARD_BT2020 -> "BT.2020"
            MediaFormat.COLOR_STANDARD_BT601_PAL, MediaFormat.COLOR_STANDARD_BT601_NTSC -> "BT.601"
            else -> "표시 없음"
        }
        val transfer = when (key(MediaFormat.KEY_COLOR_TRANSFER)) {
            MediaFormat.COLOR_TRANSFER_HLG -> " HLG"
            MediaFormat.COLOR_TRANSFER_ST2084 -> " PQ"
            else -> ""
        }
        val range = when (key(MediaFormat.KEY_COLOR_RANGE)) {
            MediaFormat.COLOR_RANGE_FULL -> " · Full"
            MediaFormat.COLOR_RANGE_LIMITED -> " · Limited"
            else -> ""
        }
        DiagLog.i(TAG, "인코더 출력 색: $standard$transfer$range (요청 ${config.color.label} · ${config.range.label})")
    }

    private fun configFromFormat(format: MediaFormat): ByteArray? {
        val parts = listOf("csd-0", "csd-1", "csd-2").mapNotNull { key ->
            if (format.containsKey(key)) format.getByteBuffer(key)?.let { b ->
                ByteArray(b.remaining()).also { b.duplicate().get(it) }
            } else null
        }
        if (parts.isEmpty()) return null
        return parts.fold(ByteArray(0)) { acc, p -> acc + p }
    }

    fun requestKeyframe() {
        if (!running) return
        runCatching {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0) })
        }
    }

    fun setBitrate(kbps: Int): Boolean {
        if (!running) return false
        return runCatching {
            codec.setParameters(Bundle().apply { putInt(MediaCodec.PARAMETER_KEY_VIDEO_BITRATE, kbps * 1000) })
        }.isSuccess
    }

    fun stop() {
        running = false
        drainThread?.join(500)
        drainThread = null
        runCatching { codec.stop() }
        runCatching { codec.release() }
        runCatching { inputSurface.release() }
    }

    companion object {
        private const val TAG = "LB.Encoder"
        /** 패킷 앞에 비워 두는 헤더 자리 (pts|flags 8 + 크기 4) */
        const val HEADER_ROOM = 12
    }
}
