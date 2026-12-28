package moe.shizuku.manager.utils

import android.app.ActivityManager
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.ImageBitmapConfig
import moe.shizuku.manager.ShizukuApplication

/**
 * Scales UI bitmap cache ceilings to the device's per-app memory class and low-RAM status.
 *
 * Fixed multi-megabyte caches tuned for flagship phones can easily consume tens of megabytes on
 * budget devices and push long-lived processes closer to Android 17 hard RAM limits and Android
 * 18 cgroup v2 (`memory.high`) soft limits for UI-less foreground services.
 */
internal object MemoryCacheBudget {

    private const val MIB = 1024 * 1024
    private const val FALLBACK_MEMORY_CLASS_MB = 192

    enum class Cache(
        val percentOfMemoryClass: Double,
        val minBytes: Int,
        val maxBytes: Int
    ) {
        APP_ICONS(0.025, 2 * MIB, 8 * MIB),
        MODULE_BANNERS(0.015, 1 * MIB, 4 * MIB),
        REPO_BANNERS(0.015, 1 * MIB, 4 * MIB),
        CATALOG_AVATARS(0.0125, 1 * MIB, 4 * MIB),
        CONTRIBUTOR_AVATARS(0.030, 2 * MIB, 8 * MIB)
    }

    fun bytesFor(cache: Cache): Int {
        val (memoryClassMb, isLowRam) = readDeviceMemoryProfile()
        return bytesFor(cache, memoryClassMb, isLowRam)
    }

    fun bytesFor(cache: Cache, memoryClassMb: Int, isLowRamDevice: Boolean): Int {
        val safeMemoryMb = memoryClassMb.coerceAtLeast(32)
        val scale = if (isLowRamDevice) 0.5 else 1.0
        val target = (safeMemoryMb.toDouble() * MIB * cache.percentOfMemoryClass * scale).toLong()
        return target.coerceIn(cache.minBytes.toLong(), cache.maxBytes.toLong()).toInt()
    }

    fun imageBitmapBytes(bitmap: ImageBitmap): Int {
        val bytesPerPixel = when (bitmap.config) {
            ImageBitmapConfig.Alpha8 -> 1
            ImageBitmapConfig.Rgb565 -> 2
            ImageBitmapConfig.F16 -> 8
            else -> 4
        }
        return bitmapBytes(bitmap.width, bitmap.height, bytesPerPixel)
    }

    fun bitmapBytes(width: Int, height: Int, bytesPerPixel: Int): Int {
        val bytes = width.toLong() * height.toLong() * bytesPerPixel.toLong()
        return bytes.coerceIn(1L, Int.MAX_VALUE.toLong()).toInt()
    }

    private fun readDeviceMemoryProfile(): Pair<Int, Boolean> = runCatching {
        val am = ShizukuApplication.appContext.getSystemService(ActivityManager::class.java)
            ?: return FALLBACK_MEMORY_CLASS_MB to false
        am.memoryClass to am.isLowRamDevice
    }.getOrDefault(FALLBACK_MEMORY_CLASS_MB to false)
}
