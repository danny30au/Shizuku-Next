package moe.shizuku.manager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class TtlMemoTest {

    @Test
    fun `returns cached value within ttl and recomputes once expired`() {
        var now = 1_000L
        var calls = 0
        val memo = TtlMemo<Int>(ttlMs = 10_000L, nowMs = { now })

        assertEquals(1, memo.getOrCompute { ++calls })
        now = 5_000L
        assertEquals(1, memo.getOrCompute { ++calls })
        assertEquals(1, calls)

        now = 10_999L
        assertEquals(1, memo.getOrCompute { ++calls })
        assertEquals(1, calls)

        now = 11_000L
        assertEquals(2, memo.getOrCompute { ++calls })
        assertEquals(2, calls)
    }

    @Test
    fun `conditional cacheIf skips caching false results and caches true results`() {
        var now = 0L
        var granted = false
        var calls = 0
        val memo = TtlMemo<Boolean>(
            ttlMs = 10_000L,
            nowMs = { now },
            cacheIf = { it }
        )

        assertFalse(memo.getOrCompute { calls++; granted })
        assertFalse(memo.getOrCompute { calls++; granted })
        assertEquals(2, calls)

        granted = true
        assertTrue(memo.getOrCompute { calls++; granted })
        assertEquals(3, calls)

        now = 5_000L
        granted = false
        // Still cached as true within the 10s window.
        assertTrue(memo.getOrCompute { calls++; granted })
        assertEquals(3, calls)

        // After TTL expires, recomputes false and clears cache so subsequent checks stay live.
        now = 10_000L
        assertFalse(memo.getOrCompute { calls++; granted })
        assertFalse(memo.getOrCompute { calls++; granted })
        assertEquals(5, calls)
    }

    @Test
    fun `invalidate forces immediate recompute before ttl expires`() {
        var now = 100L
        var calls = 0
        val memo = TtlMemo<String>(ttlMs = 60_000L, nowMs = { now })

        assertEquals("v1", memo.getOrCompute { "v${++calls}" })
        memo.invalidate()
        now = 200L
        assertEquals("v2", memo.getOrCompute { "v${++calls}" })
        assertEquals(2, calls)
    }
}
