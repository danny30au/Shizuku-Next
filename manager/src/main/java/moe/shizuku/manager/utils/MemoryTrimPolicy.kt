package moe.shizuku.manager.utils

import android.content.ComponentCallbacks2
import android.os.Build

/**
 * Pure decision helpers for trimming UI bitmap caches across Android memory policies.
 *
 * Android 14+ deprecated `TRIM_MEMORY_RUNNING_*` and dispatches `TRIM_MEMORY_UI_HIDDEN` /
 * `TRIM_MEMORY_BACKGROUND`. Android 18 (API 38) additionally applies cgroup v2 (`memory.high`)
 * soft memory limits to processes holding UI-less foreground services (such as `specialUse`
 * watchdogs). Evicting UI-only bitmap caches as soon as the last visible activity stops keeps
 * those long-lived processes under the soft cap without calling `System.gc()` (which Android 18's
 * time-based GC discourages).
 */
internal object MemoryTrimPolicy {

    @Suppress("DEPRECATION")
    fun shouldEvictUiCachesOnTrim(
        level: Int,
        sdkInt: Int = Build.VERSION.SDK_INT
    ): Boolean = if (sdkInt >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
        level >= ComponentCallbacks2.TRIM_MEMORY_UI_HIDDEN
    } else {
        level >= ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW
    }

    fun shouldEvictUiCachesWhenBackgrounded(
        startedActivities: Int,
        changingConfigurations: Boolean
    ): Boolean = startedActivities <= 0 && !changingConfigurations
}
