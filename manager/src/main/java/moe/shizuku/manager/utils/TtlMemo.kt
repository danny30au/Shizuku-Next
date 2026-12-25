package moe.shizuku.manager.utils

import android.os.SystemClock

/**
 * Tiny thread-safe monotonic-clock TTL cache for expensive IPC/system checks in hot loops.
 *
 * Accepts an injectable [nowMs] clock so expiration and conditional caching can be unit-tested
 * deterministically without wall-clock sleeps.
 */
class TtlMemo<T>(
    private val ttlMs: Long,
    private val nowMs: () -> Long = { SystemClock.elapsedRealtime() },
    private val cacheIf: (T) -> Boolean = { true }
) {
    private val lock = Any()
    private var hasValue = false
    private var cachedValue: T? = null
    private var expiresAtMs = 0L

    fun getOrCompute(compute: () -> T): T {
        val now = nowMs()
        synchronized(lock) {
            if (hasValue && now < expiresAtMs) {
                @Suppress("UNCHECKED_CAST")
                return cachedValue as T
            }
        }
        val fresh = compute()
        if (cacheIf(fresh)) {
            val freshNow = nowMs()
            synchronized(lock) {
                cachedValue = fresh
                hasValue = true
                expiresAtMs = freshNow + ttlMs
            }
        } else {
            invalidate()
        }
        return fresh
    }

    fun invalidate() {
        synchronized(lock) {
            hasValue = false
            cachedValue = null
            expiresAtMs = 0L
        }
    }
}
