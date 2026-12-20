package app.lensbridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.util.Log
import java.io.IOException

/**
 * abstract 유닉스 소켓 "lensbridge" 에서 연결을 받는다.
 * PC는 `adb forward tcp:27183 localabstract:lensbridge` 로 접속하며, 첫 바이트로 채널을 고른다.
 */
class StreamServer(private val session: StreamSession) {

    @Volatile
    private var running = false
    private var server: LocalServerSocket? = null
    private var acceptThread: Thread? = null

    fun start() {
        if (running) return
        server = LocalServerSocket(Protocol.SOCKET_NAME)
        running = true
        acceptThread = Thread(::acceptLoop, "lb-accept").apply { start() }
        Log.i(TAG, "localabstract:${Protocol.SOCKET_NAME} 대기 중")
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                server?.accept() ?: break
            } catch (e: IOException) {
                if (running) Log.w(TAG, "accept 실패", e)
                break
            }
            if (!running) {
                runCatching { socket.close() }
                break
            }
            Thread({ dispatch(socket) }, "lb-dispatch").start()
        }
    }

    private fun dispatch(socket: LocalSocket) {
        val channel = try {
            socket.inputStream.read()
        } catch (e: IOException) {
            -1
        }
        when (channel) {
            Protocol.CH_CONTROL -> session.attachControl(socket)
            Protocol.CH_VIDEO -> session.attachVideo(socket)
            Protocol.CH_META -> session.attachMeta(socket)
            else -> {
                Log.w(TAG, "알 수 없는 채널 바이트: $channel")
                runCatching { socket.close() }
            }
        }
    }

    fun stop() {
        if (!running) return
        running = false
        // LocalServerSocket.close()만으로는 accept()가 풀리지 않는 기기가 있어 자기 자신에 한 번 접속해 깨운다
        runCatching {
            LocalSocket().use { it.connect(LocalSocketAddress(Protocol.SOCKET_NAME)) }
        }
        runCatching { server?.close() }
        server = null
        acceptThread?.join(500)
        acceptThread = null
    }

    companion object {
        private const val TAG = "LB.Server"
    }
}
