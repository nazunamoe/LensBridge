package app.lensbridge

import android.net.LocalSocket
import android.util.Log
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
                val line = reader.readLine() ?: break
                if (line.isBlank()) continue
                try {
                    onMessage(JSONObject(line))
                } catch (e: JSONException) {
                    send(JSONObject().put("type", "error").put("message", "JSON 파싱 실패: ${e.message}"))
                }
            }
        } catch (e: IOException) {
            if (!closed) Log.i(TAG, "control 끊김: ${e.message}")
        } finally {
            close()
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
    }
}
