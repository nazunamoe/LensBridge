package app.lensbridge

import kotlin.math.abs
import kotlin.math.max

/**
 * AE/AF 고정이 정말 지켜지는지 캡처 결과로 확인한다. 고정 요청을 받고도 노출·초점을 계속 바꾸는 기기가 있어서,
 * 그런 기기에서는 고정한 순간의 값을 직접 지정하는 방식으로 바꾸게 한다. (카메라 스레드에서만 쓴다)
 */
class LockGuard {
    data class Exposure(val iso: Int, val timeNs: Long, val boost: Int?) {
        val amount: Double get() = iso.toDouble() * timeNs * (boost ?: 100)
    }

    /** 초점을 붙잡는 방법. 앞의 것이 안 들으면 다음으로 넘어간다. */
    enum class Focus {
        /** 연속 AF에 트리거를 보내 잠금 */
        TRIGGER,
        /** AF_MODE_AUTO: 트리거가 없으면 렌즈를 움직이지 않는다 */
        SINGLE,
        /** AF 끄고 초점 거리를 직접 지정 */
        DISTANCE,
    }

    var active = false
        private set
    /** null이 아니면 AE를 끄고 이 값으로 찍어야 한다. */
    var frozen: Exposure? = null
        private set
    var focus = Focus.TRIGGER
        private set
    var distance: Float? = null
        private set

    private var focusSinceMs = 0L
    private var exposureAfterMs = 0L // 이때부터 노출을 본다
    private var base: Exposure? = null
    private var aeDrift = 0
    private var afDrift = 0

    fun begin(nowMs: Long) {
        end()
        active = true
        focusSinceMs = nowMs
        exposureAfterMs = nowMs
    }

    /** 고정한 채로 밝기(EV)나 렌즈가 바뀌었다: 새 노출이 자리 잡으면 그 값에서 다시 본다. */
    fun rebaseExposure(nowMs: Long) {
        exposureAfterMs = nowMs + EXPOSURE_SETTLE_MS
        frozen = null
        base = null
        aeDrift = 0
    }

    fun end() {
        active = false
        rebaseExposure(0)
        focus = Focus.TRIGGER
        distance = null
        afDrift = 0
    }

    /**
     * 고정 요청이 들어간 프레임의 결과를 본다. 요청을 바꿔야 하면 true.
     * @param exposure 자동 노출이 쓴 값. 수동 노출 중이면 null (볼 필요 없음)
     * @param canFreeze 노출·초점을 직접 지정할 수 있는 카메라 (MANUAL_SENSOR)
     * @param afLocked AF 상태가 잠김인가. 이미 한 번 맞추고 멈춘 상태(지점 고정)이거나 초점 조절이 없으면 null
     */
    fun onResult(nowMs: Long, exposure: Exposure?, canFreeze: Boolean, afLocked: Boolean?, lensDistance: Float?): Boolean {
        if (!active) return false
        var changed = false
        if (nowMs >= exposureAfterMs && exposure != null && frozen == null && exposure.amount > 0) {
            val b = base
            if (b == null) {
                base = exposure
            } else {
                aeDrift = if (exposure.amount / b.amount in 0.87..1.15) 0 else aeDrift + 1
                if (aeDrift >= DRIFT_FRAMES && canFreeze) {
                    frozen = b
                    changed = true
                }
            }
        }
        if (afLocked != null && nowMs - focusSinceMs > FOCUS_SETTLE_MS) {
            val want = distance ?: lensDistance.also { distance = it }
            val moved = want != null && lensDistance != null && abs(lensDistance - want) > max(0.15f, want * 0.1f)
            afDrift = if (moved || (focus == Focus.TRIGGER && !afLocked)) afDrift + 1 else 0
            if (afDrift >= DRIFT_FRAMES) {
                val next = when (focus) {
                    Focus.TRIGGER -> Focus.SINGLE
                    Focus.SINGLE -> if (canFreeze && distance != null) Focus.DISTANCE else null
                    Focus.DISTANCE -> null
                }
                afDrift = 0
                focusSinceMs = nowMs
                if (next != null) {
                    focus = next
                    changed = true
                }
            }
        }
        return changed
    }

    companion object {
        private const val DRIFT_FRAMES = 5
        private const val EXPOSURE_SETTLE_MS = 800L
        private const val FOCUS_SETTLE_MS = 700L
    }
}
