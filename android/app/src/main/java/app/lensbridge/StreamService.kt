package app.lensbridge

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.BatteryManager
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.PowerManager
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * 카메라 포그라운드 서비스. 화면이 꺼지거나 앱이 뒤로 가도 스트림을 유지한다.
 * Android 14+ 규칙상 앱이 화면에 보일 때 시작해야 하므로 MainActivity에서만 시작한다.
 */
class StreamService : Service(), StreamSession.Events {

    private lateinit var session: StreamSession
    private lateinit var server: StreamServer
    private lateinit var wakeLock: PowerManager.WakeLock
    private val main = Handler(Looper.getMainLooper())
    private var thermalStatus = PowerManager.THERMAL_STATUS_NONE

    private val thermalListener = PowerManager.OnThermalStatusChangedListener { status ->
        thermalStatus = status
        pushStatus()
    }

    private val statusTick = object : Runnable {
        override fun run() {
            pushStatus()
            main.postDelayed(this, STATUS_INTERVAL_MS)
        }
    }

    override fun onCreate() {
        super.onCreate()
        createChannel()
        startForeground(NOTIF_ID, buildNotification(getString(R.string.notif_waiting)), serviceTypes())

        val pm = getSystemService(PowerManager::class.java)
        wakeLock = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "LensBridge:stream").apply { acquire() }
        thermalStatus = pm.currentThermalStatus
        pm.addThermalStatusListener(mainExecutor, thermalListener)

        session = StreamSession(this, this)
        server = StreamServer(session)
        server.start()
        active.value = session
        main.post(statusTick)
        _state.value = "waiting"
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        // 마이크 권한을 나중에 허용했으면 서비스 종류에 마이크를 더한다 (그래야 화면이 꺼져도 마이크가 들린다)
        runCatching {
            val text = if (_state.value == "streaming") R.string.notif_streaming else R.string.notif_waiting
            startForeground(NOTIF_ID, buildNotification(getString(text)), serviceTypes())
        }.onFailure { DiagLog.w("LB.Service", "포그라운드 서비스 종류 갱신 실패", it) }
        return START_NOT_STICKY
    }

    /** 카메라는 항상, 마이크는 권한이 있을 때만 (권한 없이 MICROPHONE 종류를 쓰면 Android 14+에서 예외). */
    private fun serviceTypes(): Int {
        var types = ServiceInfo.FOREGROUND_SERVICE_TYPE_CAMERA
        if (checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            types = types or ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE
        }
        return types
    }

    override fun onDestroy() {
        main.removeCallbacks(statusTick)
        getSystemService(PowerManager::class.java).removeThermalStatusListener(thermalListener)
        active.value = null
        server.stop()
        session.shutdown()
        if (wakeLock.isHeld) wakeLock.release()
        _state.value = "stopped"
        super.onDestroy()
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStateChanged(state: String) {
        _state.value = state
        val text = if (state == "streaming") getString(R.string.notif_streaming) else getString(R.string.notif_waiting)
        getSystemService(NotificationManager::class.java).notify(NOTIF_ID, buildNotification(text))
    }

    private fun pushStatus() {
        val battery = registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        val level = battery?.getIntExtra(BatteryManager.EXTRA_LEVEL, -1) ?: -1
        val scale = battery?.getIntExtra(BatteryManager.EXTRA_SCALE, 100) ?: 100
        val plugged = (battery?.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) ?: 0) != 0
        val percent = if (level >= 0 && scale > 0) level * 100 / scale else -1
        // 배터리 온도 (0.1°C 단위). 못 읽는 기기는 0을 준다.
        val temp = battery?.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0)?.takeIf { it > 0 }?.let { it / 10f }
        session.reportStatus(thermalStatus, percent, plugged, temp)
    }

    private fun createChannel() {
        val channel = NotificationChannel(CHANNEL_ID, getString(R.string.notif_channel), NotificationManager.IMPORTANCE_LOW)
        getSystemService(NotificationManager::class.java).createNotificationChannel(channel)
    }

    private fun buildNotification(text: String): Notification {
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT,
        )
        return Notification.Builder(this, CHANNEL_ID)
            .setSmallIcon(android.R.drawable.ic_menu_camera)
            .setContentTitle(getString(R.string.app_name))
            .setContentText(text)
            .setContentIntent(open)
            .setOngoing(true)
            .build()
    }

    companion object {
        private const val CHANNEL_ID = "stream"
        private const val NOTIF_ID = 1
        private const val STATUS_INTERVAL_MS = 5_000L

        val active = MutableStateFlow<StreamSession?>(null)
        private val _state = MutableStateFlow("stopped")
        val state: StateFlow<String> = _state
    }
}
