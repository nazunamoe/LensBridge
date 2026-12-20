package app.lensbridge

import android.net.LocalSocket
import org.json.JSONException
import org.json.JSONObject
import java.io.BufferedReader
import java.io.IOException
import java.io.InputStreamReader
import java.io.OutputStream

/** control 채널: 한 줄에 JSON 메시지 하나. */
class ControlConnection(
    private val socket: LocalSocket,
    private val onMessage: (JSONObject) -> Unit,
    private val onClosed: (ControlConnection) -> Unit,
) {
    private val out: OutputStream = socket.outputStream
    private val writeLock = Any()

    @Volatile
    private var closed = false

    fun start() {
        Thread(::readLoop, "lb-control").start()
    }

    private fun readLoop() {
        try {
            val reader = BufferedReader(InputStreamReader(socket.inputStream, Charsets.UTF_8))
            while (!closed) {
                val line = readBoundedLine(reader) ?: break
                if (line.isBlank()) continue
                try {
                    onMessage(JSONObject(line))
                } catch (e: JSONException) {
                    send(JSONObject().put("type", "error").put("message", "JSON 파싱 실패: ${e.message}"))
                }
            }
        } catch (e: IOException) {
            if (!closed) DiagLog.i(TAG, "control 끊김: ${e.message}")
        } finally {
            close()
        }
    }

    /**
     * 한 줄을 읽되 [MAX_LINE]자를 넘으면 연결을 끊는다. readLine()은 줄바꿈이 올 때까지 끝없이 쌓아서
     * 줄바꿈 없는 데이터를 계속 보내면 메모리가 바닥난다.
     */
    private fun readBoundedLine(reader: BufferedReader): String? {
        val sb = StringBuilder()
        while (true) {
            val c = reader.read()
            if (c < 0) return if (sb.isEmpty()) null else sb.toString()
            if (c == '\n'.code) return sb.toString().trimEnd('\r')
            if (sb.length >= MAX_LINE) throw IOException("control 줄이 너무 깁니다 (${MAX_LINE}자 초과)")
            sb.append(c.toChar())
        }
    }

    fun send(message: JSONObject): Boolean {
        if (closed) return false
        return try {
            val bytes = (message.toString() + "\n").toByteArray(Charsets.UTF_8)
            synchronized(writeLock) {
                out.write(bytes)
                out.flush()
            }
            true
        } catch (e: IOException) {
            close()
            false
        }
    }

    fun close() {
        if (closed) return
        closed = true
        runCatching { socket.shutdownInput() }
        runCatching { socket.close() }
        onClosed(this)
    }

    companion object {
        private const val TAG = "LB.Control"
        /** PC가 보내는 메시지는 짧다 (가장 긴 start·reconfigure도 1 KB 안팎) */
        private const val MAX_LINE = 64 * 1024
    }
}
