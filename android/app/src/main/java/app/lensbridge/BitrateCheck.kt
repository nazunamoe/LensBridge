package app.lensbridge

/**
 * 송출 중에 바꾼 비트레이트를 인코더가 정말 따르는지 실제 출력량으로 확인한다.
 * MediaCodec은 바꾸라는 요청을 받아 놓고 무시해도 알려 주지 않는다.
 */
class BitrateCheck(private val oldKbps: Int, private val newKbps: Int, private val beforeKbps: Double) {
    private var elapsed = 0.0
    private var bits = 0.0
    private var seconds = 0.0

    /** 1초쯤마다 부른다. 아직 모르면 null, 따르면 true, 무시했으면 false. */
    fun add(bytes: Long, sec: Double): Boolean? {
        elapsed += sec
        if (elapsed <= SETTLE_SEC) return null // 바뀌는 동안의 출력은 보지 않는다
        bits += bytes * 8.0
        seconds += sec
        if (seconds < MEASURE_SEC) return null
        val now = bits / seconds / 1000
        return if (newKbps < oldKbps) now <= newKbps * 1.3
        // 올린 경우: 원래 한도를 다 쓰고 있었는데도 그대로면 무시한 것 (단순한 장면은 원래 적게 나온다)
        else !(newKbps >= oldKbps * 1.3 && beforeKbps > oldKbps * 0.8 && now < oldKbps * 1.15)
    }

    companion object {
        private const val SETTLE_SEC = 1.5
        private const val MEASURE_SEC = 2.5
    }
}
