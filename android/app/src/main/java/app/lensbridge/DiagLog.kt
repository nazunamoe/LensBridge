package app.lensbridge

import android.util.Log
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * 진단 로그. logcat에도 쓰고, 최근 줄을 메모리에 남겨 PC(OBS 로그)로 보낸다.
 * 기기에 따라 앱 로그가 logcat에 남지 않거나 금방 지워져서, 문제가 생겼을 때
 * adb 없이 OBS 로그만으로 원인을 볼 수 있게 하려는 것이다.
 */
object DiagLog {
    data class Line(val seq: Long, val text: String)

    private const val MAX_LINES = 300
    private val lines = ArrayDeque<Line>()
    private var seq = 0L

    /** 프로세스마다 다른 값. PC가 기억하는 seq가 지금 프로세스의 것인지 구분한다. */
    val epoch: Long = System.currentTimeMillis()

    /** 새 줄이 생길 때마다 불린다 (세션이 PC로 보낸다). 아무 스레드에서나 불릴 수 있다. */
    @Volatile
    var listener: ((Line) -> Unit)? = null

    fun i(tag: String, message: String) = add('I', tag, message, null)
    fun w(tag: String, message: String, error: Throwable? = null) = add('W', tag, message, error)
    fun e(tag: String, message: String, error: Throwable? = null) = add('E', tag, message, error)

    private fun add(level: Char, tag: String, message: String, error: Throwable?) {
        when (level) {
            'E' -> Log.e(tag, message, error)
            'W' -> Log.w(tag, message, error)
            else -> Log.i(tag, message, error)
        }
        val time = SimpleDateFormat("HH:mm:ss.SSS", Locale.US).format(Date())
        val text = "$time $level $tag: $message" + (error?.let { " ($it)" } ?: "")
        val line = synchronized(this) {
            seq++
            Line(seq, text).also {
                lines.addLast(it)
                if (lines.size > MAX_LINES) lines.removeFirst()
            }
        }
        listener?.invoke(line)
    }

    /** epoch이 다르면(앱이 다시 시작됨) 남은 줄 전부, 같으면 after 뒤의 줄만. */
    fun since(epoch: Long, after: Long): List<Line> = synchronized(this) {
        if (epoch != this.epoch) lines.toList() else lines.filter { it.seq > after }
    }
}
