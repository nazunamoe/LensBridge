package app.lensbridge

import android.net.LocalSocket
import java.io.IOException

/**
 * 소켓 쓰기를 전용 스레드에서 한다. 보내는 쪽(인코더·카메라 스레드)은 절대 막히지 않는다.
 *
 * PC가 늦게 읽거나 USB가 잠깐 멈추면 예전에는 인코더 스레드가 쓰기에서 막혀 인코더가 멈추고,
 * 같은 락을 기다리던 세션 처리까지 멈출 수 있었다. 이제는 크기가 정해진 대기열에 쌓다가
 * 넘치면 쌓인 것을 버리고(지연이 쌓이지 않게) 다음 키프레임부터 다시 보낸다.
 *
 * @param keyframeGated true면 연결 직후와 넘친 직후에는 키프레임이 올 때까지 일반 프레임을 버린다 (영상 채널).
 * @param onDropped 넘쳐서 버렸을 때 (락 밖에서, 보낸 쪽 스레드에서 불린다). 영상은 여기서 키프레임을 요청한다.
 */
class ChannelSender(
    private val name: String,
    private val maxQueuedBytes: Int,
    private val keyframeGated: Boolean,
    private val onDropped: () -> Unit = {},
) {
    private class Item(val bytes: ByteArray, val keep: Boolean)

    private val lock = Object()
    private val queue = ArrayDeque<Item>()
    private var queuedBytes = 0L
    private var socket: LocalSocket? = null
    private var waitKeyframe = true
    private var dropCount = 0L

    @Volatile
    private var stopped = false
    private val thread = Thread(::run, "lb-send-$name").apply {
        isDaemon = true
        start()
    }

    /** 새 소켓으로 바꾼다. 쌓여 있던 것은 버린다. first는 맨 먼저 보낼 것(영상은 코덱 설정). */
    fun attach(socket: LocalSocket, first: ByteArray? = null) {
        val old = synchronized(lock) {
            val old = this.socket
            this.socket = socket
            queue.clear()
            queuedBytes = 0
            waitKeyframe = keyframeGated
            first?.let {
                queue.addLast(Item(it, keep = true))
                queuedBytes += it.size
            }
            lock.notifyAll()
            old
        }
        old?.let(::closeQuietly)
    }

    fun detach() {
        val old = synchronized(lock) {
            val old = socket
            socket = null
            queue.clear()
            queuedBytes = 0
            lock.notifyAll()
            old
        }
        old?.let(::closeQuietly)
    }

    /** 인코더가 바뀌었을 때처럼, 다음 키프레임부터 보내게 한다. */
    fun requireKeyframe() {
        synchronized(lock) { waitKeyframe = keyframeGated }
    }

    /**
     * @param key 키프레임
     * @param keep 버리면 안 되는 것 (코덱 설정). 키프레임 대기·넘침과 상관없이 보낸다.
     */
    fun offer(bytes: ByteArray, key: Boolean = false, keep: Boolean = false) {
        var dropped = false
        synchronized(lock) {
            if (socket == null) return
            if (keyframeGated && !keep && waitKeyframe) {
                if (!key) return
                waitKeyframe = false
            }
            if (!keep && queuedBytes + bytes.size > maxQueuedBytes) {
                // 밀렸다: 쌓인 것을 버리고(코덱 설정은 남김) 다음 키프레임부터 다시 보낸다
                val kept = queue.filter { it.keep }
                queue.clear()
                queue.addAll(kept)
                queuedBytes = kept.sumOf { it.bytes.size.toLong() }
                waitKeyframe = keyframeGated
                dropCount++
                dropped = true
            } else {
                queue.addLast(Item(bytes, keep))
                queuedBytes += bytes.size
                lock.notifyAll()
            }
        }
        if (dropped) {
            if (dropCount == 1L || dropCount % 10 == 0L) {
                DiagLog.w(TAG, "$name 전송이 밀려 대기열(${maxQueuedBytes / 1024} KB)을 비움 (누적 ${dropCount}회)")
            }
            onDropped()
        }
    }

    private fun run() {
        while (true) {
            val s: LocalSocket
            val item: Item
            synchronized(lock) {
                while (!stopped && (socket == null || queue.isEmpty())) lock.wait()
                if (stopped) return
                s = socket!!
                item = queue.removeFirst()
                queuedBytes -= item.bytes.size
            }
            try {
                s.outputStream.write(item.bytes)
                s.outputStream.flush()
            } catch (e: Exception) { // IOException 말고도(예: 소켓 내부 오류) 스레드가 죽으면 영상이 영영 멈춘다
                DiagLog.i(TAG, "$name 채널 끊김: ${e.message}")
                synchronized(lock) {
                    if (socket === s) {
                        socket = null
                        queue.clear()
                        queuedBytes = 0
                    }
                }
                closeQuietly(s)
            }
        }
    }

    fun stop() {
        stopped = true
        detach()
    }

    private fun closeQuietly(s: LocalSocket) {
        runCatching { s.shutdownOutput() }
        runCatching { s.close() }
    }

    companion object {
        private const val TAG = "LB.Send"
    }
}
