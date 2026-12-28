package moe.shizuku.manager.utils

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryCacheBudgetTest {

    private val mib = 1024 * 1024

    @Test
    fun `low-RAM devices clamp caches to compact minimums`() {
        assertEquals(2 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.APP_ICONS, 128, true))
        assertEquals(1 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.MODULE_BANNERS, 128, true))
        assertEquals(1 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.REPO_BANNERS, 128, true))
        assertEquals(1 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.CATALOG_AVATARS, 128, true))
        assertEquals(2 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.CONTRIBUTOR_AVATARS, 128, true))
    }

    @Test
    fun `mid-range devices scale proportionally between min and max`() {
        val icons = MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.APP_ICONS, 256, false)
        assertTrue(icons in (2 * mib)..(8 * mib))
        assertEquals((256 * mib * 0.025).toInt(), icons)

        val banners = MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.MODULE_BANNERS, 256, false)
        assertTrue(banners in (1 * mib)..(4 * mib))
    }

    @Test
    fun `high-RAM devices clamp cleanly at configured maximums`() {
        assertEquals(8 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.APP_ICONS, 512, false))
        assertEquals(4 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.MODULE_BANNERS, 512, false))
        assertEquals(4 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.REPO_BANNERS, 512, false))
        assertEquals(4 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.CATALOG_AVATARS, 512, false))
        assertEquals(8 * mib, MemoryCacheBudget.bytesFor(MemoryCacheBudget.Cache.CONTRIBUTOR_AVATARS, 512, false))
    }

    @Test
    fun `bitmapBytes accounts accurately for RGB_565 vs ARGB_8888 and avoids overflow`() {
        assertEquals(512 * 256 * 2, MemoryCacheBudget.bitmapBytes(512, 256, 2))
        assertEquals(512 * 256 * 4, MemoryCacheBudget.bitmapBytes(512, 256, 4))
        assertEquals(1, MemoryCacheBudget.bitmapBytes(0, 100, 4))
        assertEquals(Int.MAX_VALUE, MemoryCacheBudget.bitmapBytes(100_000, 100_000, 4))
    }
}
