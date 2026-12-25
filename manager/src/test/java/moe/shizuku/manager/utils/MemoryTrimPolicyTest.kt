package moe.shizuku.manager.utils

import android.content.ComponentCallbacks2
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class MemoryTrimPolicyTest {

    @Suppress("DEPRECATION")
    @Test
    fun `API 34+ trims on UI_HIDDEN and BACKGROUND without relying on deprecated RUNNING levels`() {
        assertFalse(
            MemoryTrimPolicy.shouldEvictUiCachesOnTrim(
                level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                sdkInt = 38
            )
        )
        assertTrue(
            MemoryTrimPolicy.shouldEvictUiCachesOnTrim(
                level = ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN,
                sdkInt = 38
            )
        )
        assertTrue(
            MemoryTrimPolicy.shouldEvictUiCachesOnTrim(
                level = ComponentCallbacks2.TRIM_MEMORY_BACKGROUND,
                sdkInt = 34
            )
        )
    }

    @Suppress("DEPRECATION")
    @Test
    fun `pre-API 34 keeps trimming at RUNNING_LOW and above`() {
        assertFalse(
            MemoryTrimPolicy.shouldEvictUiCachesOnTrim(
                level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE,
                sdkInt = 33
            )
        )
        assertTrue(
            MemoryTrimPolicy.shouldEvictUiCachesOnTrim(
                level = ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW,
                sdkInt = 33
            )
        )
    }

    @Test
    fun `backgrounding trims UI caches only when no activity stays visible and not rotating`() {
        assertTrue(
            MemoryTrimPolicy.shouldEvictUiCachesWhenBackgrounded(
                startedActivities = 0,
                changingConfigurations = false
            )
        )
        assertFalse(
            MemoryTrimPolicy.shouldEvictUiCachesWhenBackgrounded(
                startedActivities = 0,
                changingConfigurations = true
            )
        )
        assertFalse(
            MemoryTrimPolicy.shouldEvictUiCachesWhenBackgrounded(
                startedActivities = 1,
                changingConfigurations = false
            )
        )
    }
}
