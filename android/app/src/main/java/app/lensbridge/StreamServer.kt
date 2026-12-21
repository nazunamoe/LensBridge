package app.lensbridge

import android.net.LocalServerSocket
import android.net.LocalSocket
import android.net.LocalSocketAddress
import android.os.Process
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
        DiagLog.i(TAG, "localabstract:${Protocol.SOCKET_NAME} 대기 중")
    }

    private fun acceptLoop() {
        while (running) {
            val socket = try {
                server?.accept() ?: break
            } catch (e: IOException) {
                if (running) DiagLog.w(TAG, "accept 실패", e)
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
        // abstract 소켓은 폰의 다른 앱도 이름만 알면 접속할 수 있다. adb forward로 들어온 연결(adbd = shell)과
        // 루트(adb root), 앱 자신(stop의 깨우기 접속)만 받는다. 아니면 다른 앱이 카메라 영상을 가로채거나 조작할 수 있다.
        val uid = runCatching { socket.peerCredentials.uid }.getOrDefault(-1)
        if (uid != SHELL_UID && uid != ROOT_UID && uid != Process.myUid()) {
            DiagLog.w(TAG, "허용되지 않은 연결 거부 (uid $uid)")
            runCatching { socket.close() }
            return
        }
        // 채널 바이트를 안 보내고 붙잡고만 있는 연결이 스레드를 계속 차지하지 않게 잠깐만 기다린다
        val channel = try {
            socket.soTimeout = CHANNEL_BYTE_TIMEOUT_MS
            socket.inputStream.read().also { socket.soTimeout = 0 }
        } catch (e: IOException) {
            -1
        }
        when (channel) {
            Protocol.CH_CONTROL -> session.attachControl(socket)
            Protocol.CH_VIDEO -> session.attachVideo(socket)
            Protocol.CH_META -> session.attachMeta(socket)
            Protocol.CH_AUDIO -> session.attachAudio(socket)
            else -> {
                DiagLog.w(TAG, "알 수 없는 채널 바이트: $channel")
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
        private const val CHANNEL_BYTE_TIMEOUT_MS = 3_000
        private const val SHELL_UID = 2000 // adbd (android.os.Process.SHELL_UID)
        private const val ROOT_UID = 0
    }
}
