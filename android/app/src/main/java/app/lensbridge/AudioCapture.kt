package app.lensbridge

import android.annotation.SuppressLint
import android.media.AudioFormat
import android.media.AudioRecord
import android.media.AudioTimestamp
import android.media.MediaRecorder
import android.os.Process
import android.os.SystemClock
import java.nio.ByteBuffer

/**
 * 폰 마이크 → PCM s16le 48 kHz 모노, 10 ms씩 audio 채널 패킷(12바이트 헤더 + PCM)으로 내보낸다.
 *
 * PTS는 영상과 같은 시계(elapsedRealtime, 카메라 SENSOR_TIMESTAMP의 REALTIME 기준)로 맞춘다:
 * AudioRecord.getTimestamp(TIMEBASE_BOOTTIME)이 주는 (프레임 위치, 시각) 쌍으로 각 덩어리 첫 샘플의 녹음 시각을 계산한다.
 * PC는 영상과 같은 오프셋으로 OBS 시계에 옮기므로 입 모양과 소리가 맞는다.
 * 압축하지 않는 이유: 96 KB/s 라 USB에는 부담이 없고, 인코더 지연·코덱 의존이 없다.
 */
class AudioCapture(private val sink: (packet: ByteArray) -> Unit) {

    @Volatile
    private var running = false
    private var thread: Thread? = null
    private var record: AudioRecord? = null

    /** 권한이 없거나 마이크를 열 수 없으면 false. */
    @SuppressLint("MissingPermission") // 호출하는 쪽(StreamSession)이 RECORD_AUDIO 권한을 확인한다
    fun start(): Boolean {
        if (running) return true
        val minBuf = AudioRecord.getMinBufferSize(SAMPLE_RATE, CHANNEL_MASK, ENCODING)
        if (minBuf <= 0) return false
        val rec = try {
            // CAMCORDER: 카메라와 같은 방향의 마이크, 영상 녹화용 튜닝 (없으면 기본 마이크)
            AudioRecord(MediaRecorder.AudioSource.CAMCORDER, SAMPLE_RATE, CHANNEL_MASK, ENCODING,
                maxOf(minBuf * 2, SAMPLE_RATE * BYTES_PER_FRAME / 5))
        } catch (e: Exception) {
            DiagLog.w(TAG, "마이크 열기 실패", e)
            return false
        }
        if (rec.state != AudioRecord.STATE_INITIALIZED) {
            rec.release()
            return false
        }
        try {
            rec.startRecording()
        } catch (e: Exception) {
            DiagLog.w(TAG, "녹음 시작 실패", e)
            rec.release()
            return false
        }
        record = rec
        running = true
        thread = Thread({ loop(rec) }, "lb-audio").apply { start() }
        DiagLog.i(TAG, "폰 마이크 시작 (${SAMPLE_RATE} Hz, 모노)")
        return true
    }

    private fun loop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
        val ts = AudioTimestamp()
        var framesRead = 0L
        var lastStampMs = 0L
        var stampValid = false
        while (running) {
            val packet = ByteArray(HEADER + CHUNK_BYTES)
            var got = 0
            while (got < CHUNK_BYTES && running) {
                val n = rec.read(packet, HEADER + got, CHUNK_BYTES - got)
                if (n <= 0) {
                    if (running) DiagLog.w(TAG, "마이크 읽기 오류 $n")
                    running = false
                    break
                }
                got += n
            }
            if (got < CHUNK_BYTES) break

            // 타임스탬프는 몇 백 ms마다 갱신해도 충분하다 (프레임 위치와 시각의 관계는 거의 고정)
            val nowMs = SystemClock.elapsedRealtime()
            if (!stampValid || nowMs - lastStampMs > 500) {
                stampValid = rec.getTimestamp(ts, AudioTimestamp.TIMEBASE_BOOTTIME) == AudioRecord.SUCCESS
                lastStampMs = nowMs
            }
            val firstFrame = framesRead
            framesRead += CHUNK_FRAMES
            val ptsNs = if (stampValid) {
                ts.nanoTime + (firstFrame - ts.framePosition) * 1_000_000_000L / SAMPLE_RATE
            } else {
                // 타임스탬프를 못 주는 기기: 방금 다 읽었으니 덩어리 길이만큼 이전이 첫 샘플
                SystemClock.elapsedRealtimeNanos() - CHUNK_FRAMES * 1_000_000_000L / SAMPLE_RATE
            }
            ByteBuffer.wrap(packet, 0, HEADER)
                .putLong((ptsNs / 1000L) and Protocol.PTS_MASK)
                .putInt(CHUNK_BYTES)
            sink(packet)
        }
    }

    fun stop() {
        if (!running && record == null) return
        running = false
        runCatching { record?.stop() } // 막혀 있는 read()를 풀어 준다
        thread?.join(500)
        thread = null
        runCatching { record?.release() }
        record = null
        DiagLog.i(TAG, "폰 마이크 정지")
    }

    companion object {
        private const val TAG = "LB.Audio"
        const val SAMPLE_RATE = 48_000
        const val CHANNELS = 1
        const val FORMAT = "s16le"
        private const val CHANNEL_MASK = AudioFormat.CHANNEL_IN_MONO
        private const val ENCODING = AudioFormat.ENCODING_PCM_16BIT
        private const val BYTES_PER_FRAME = 2 * CHANNELS
        private const val CHUNK_FRAMES = SAMPLE_RATE / 100 // 10 ms
        private const val CHUNK_BYTES = CHUNK_FRAMES * BYTES_PER_FRAME
        private const val HEADER = 12
    }
}
