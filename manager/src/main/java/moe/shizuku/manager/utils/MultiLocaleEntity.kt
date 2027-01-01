package moe.shizuku.manager.utils

import moe.shizuku.manager.ShizukuSettings
import java.util.Locale

class MultiLocaleEntity : LinkedHashMap<String, String>() {

    fun interface LocaleProvider {
        fun get(): Locale
    }

    fun get(): String = get(localeProvider.get()).orEmpty()

    fun get(locale: Locale): String? {
        if (isEmpty()) return null

        val language = locale.language
        val region = locale.country

        // Match full language_REGION first without using deprecated Locale(lang, country) constructors.
        val fullLocale = if (region.isEmpty()) language else "${language}_$region"
        for ((key, value) in entries) {
            val normalized = if ('-' in key) key.replace('-', '_') else key
            if (fullLocale == normalized) return value
        }

        // Match language-only keys.
        this[language]?.let { return it }

        // Match a language_region entry with only language.
        for ((key, value) in entries) {
            if (key.startsWith(language)) return value
        }

        this["en"]?.let { return it }
        this["default"]?.let { return it }

        for ((key, value) in entries) {
            if (key != "overwrite_default") return value
        }
        return null
    }

    companion object {
        @JvmField
        val DEFAULT_LOCAL_PROVIDER = LocaleProvider { ShizukuSettings.getLocale() }

        @Volatile
        private var localeProvider: LocaleProvider = DEFAULT_LOCAL_PROVIDER

        @JvmStatic
        fun setLocaleProvider(provider: LocaleProvider) {
            localeProvider = provider
        }
    }
}
