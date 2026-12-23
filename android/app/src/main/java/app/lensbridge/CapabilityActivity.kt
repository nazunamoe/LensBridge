package app.lensbridge

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.WindowManager
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject

/** 이 폰의 카메라·인코더가 앱에 열어 주는 기능 (PC의 lb_receive.py --probe 와 같은 내용). */
class CapabilityActivity : Activity() {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var caps: JSONObject? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val ui = PanelUi(this)
        ui.install("카메라 기능", "공유" to ::share)
        ui.card("확인 중") { info("카메라", { "잠시만 기다려 주세요" }) }
        ui.refresh()
        scope.launch {
            val result = withContext(Dispatchers.IO) { runCatching { CapabilityProbe(applicationContext).probe() } }
            caps = result.getOrNull()
            ui.clear()
            result.onSuccess { json ->
                for (section in Diagnostics.sections(json)) ui.card(section.title) {
                    for ((name, value) in section.rows) info(name, { value })
                }
            }.onFailure { e ->
                ui.card("오류") { info("기능을 읽지 못했습니다", { e.message ?: e.javaClass.simpleName }) }
            }
            ui.refresh()
        }
    }

    override fun onDestroy() {
        scope.cancel()
        super.onDestroy()
    }

    private fun share() {
        val text = Diagnostics.capabilityText(caps ?: return)
        startActivity(Intent.createChooser(
            Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text), "카메라 기능 공유"))
    }
}
