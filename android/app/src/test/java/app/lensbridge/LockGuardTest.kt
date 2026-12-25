package app.lensbridge

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 카메라·인코더가 요청을 따르지 않을 때 알아채는지. */
class LockGuardTest {
    private fun e(iso: Int) = LockGuard.Exposure(iso, 10_000_000, 100)

    @Test
    fun goodCameraIsLeftAlone() {
        val g = LockGuard().apply { begin(0) }
        for (t in 0L..5000L step 33) assertFalse(g.onResult(t, e(if (t % 2 == 0L) 100 else 104), true, t > 200, 2f))
        assertNull(g.frozen)
        assertEquals(LockGuard.Focus.TRIGGER, g.focus)
    }

    @Test
    fun ignoredAeLockIsFrozenAtFirstValue() {
        val g = LockGuard().apply { begin(0) }
        assertFalse(g.onResult(0, e(100), true, null, null))
        assertTrue((1..10).any { g.onResult(it * 33L, e(100 + it * 40), true, null, null) })
        assertEquals(e(100), g.frozen)
        // 고정 중에 밝기를 바꾸면 노출이 옮겨 가는 동안은 기다린다
        g.rebaseExposure(1000)
        assertNull(g.frozen)
        assertFalse((0..20).any { g.onResult(1000 + it * 33L, e(100 + it * 10), true, null, null) })
        assertFalse((0..20).any { g.onResult(1900 + it * 33L, e(300), true, null, null) })
        // 값을 직접 지정할 수 없는 카메라에서는 그대로 둔다
        val no = LockGuard().apply { begin(0) }
        assertFalse((0..30).any { no.onResult(it * 33L, e(100 + it * 40), false, null, null) })
    }

    @Test
    fun ignoredAfLockEscalates() {
        val g = LockGuard().apply { begin(0) }
        var t = 0L
        fun run(ms: Long, distance: () -> Float) { val end = t + ms; while (t < end) { g.onResult(t, null, true, false, distance()); t += 33 } }
        run(1000) { 2f }
        assertEquals(LockGuard.Focus.SINGLE, g.focus)
        run(2000) { 2f } // 멈춰 있으면 더 바꾸지 않는다
        assertEquals(LockGuard.Focus.SINGLE, g.focus)
        run(2000) { 4f }
        assertEquals(LockGuard.Focus.DISTANCE, g.focus)
        assertEquals(2f, g.distance)
    }

    private fun check(old: Int, new: Int, before: Double, actualKbps: Int): Boolean? {
        val c = BitrateCheck(old, new, before)
        repeat(10) { c.add(actualKbps * 1000L / 8, 1.0)?.let { return it } }
        return null
    }

    @Test
    fun bitrateCheck() {
        assertEquals(true, check(30_000, 15_000, 30_000.0, 15_500))
        assertEquals(false, check(30_000, 15_000, 30_000.0, 30_000))
        assertEquals(true, check(30_000, 15_000, 5_000.0, 5_000))
        assertEquals(false, check(10_000, 30_000, 10_000.0, 10_100))
        assertEquals(true, check(10_000, 30_000, 4_000.0, 4_000)) // 단순한 장면
    }
}
