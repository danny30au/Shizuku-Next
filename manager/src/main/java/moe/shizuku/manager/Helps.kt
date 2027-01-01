package moe.shizuku.manager

import moe.shizuku.manager.utils.MultiLocaleEntity

object Helps {

    @JvmField
    val ADB = MultiLocaleEntity().apply {
        put("zh-CN", "https://shizuku.rikka.app/zh-hans/guide/setup/")
        put("zh-TW", "https://shizuku.rikka.app/zh-hant/guide/setup/")
        put("en", "https://shizuku.rikka.app/guide/setup/")
    }

    @JvmField
    val ADB_ANDROID11 = MultiLocaleEntity().apply {
        put("zh-CN", "https://shizuku.rikka.app/zh-hans/guide/setup/")
        put("zh-TW", "https://shizuku.rikka.app/zh-hant/guide/setup/")
        put("en", "https://shizuku.rikka.app/guide/setup/")
    }

    @JvmField
    val APPS = MultiLocaleEntity().apply {
        put("zh-CN", "https://shizuku.rikka.app/zh-hans/apps/")
        put("zh-TW", "https://shizuku.rikka.app/zh-hant/apps/")
        put("en", "https://shizuku.rikka.app/apps/")
    }

    @JvmField
    val HOME = MultiLocaleEntity().apply {
        put("en", "https://github.com/RikkaApps/Shizuku/tree/master/README.md#developer-guide")
    }

    @JvmField
    val DOWNLOAD = MultiLocaleEntity().apply {
        put("zh-CN", "https://shizuku.rikka.app/zh-hans/download/")
        put("zh-TW", "https://shizuku.rikka.app/zh-hant/download/")
        put("en", "https://shizuku.rikka.app/download/")
    }

    @JvmField
    val SUI = MultiLocaleEntity().apply {
        put("en", "https://github.com/RikkaApps/Sui")
    }

    @JvmField
    val RISH = MultiLocaleEntity().apply {
        put("en", "https://github.com/RikkaApps/Shizuku-API/tree/master/rish")
    }

    @JvmField
    val ADB_PERMISSION = MultiLocaleEntity().apply {
        put(
            "zh-CN",
            "https://shizuku.rikka.app/zh-hans/guide/setup/#%E9%80%9A%E8%BF%87%E6%97%A0%E7%BA%BF%E8%B0%83%E8%AF%95%E5%90%AF%E5%8A%A8-%E9%80%9A%E8%BF%87%E8%BF%9E%E6%8E%A5%E7%94%B5%E8%84%91%E5%90%AF%E5%8A%A8-adb-%E6%9D%83%E9%99%90%E5%8F%97%E9%99%90"
        )
        put(
            "zh-TW",
            "https://shizuku.rikka.app/zh-hant/guide/setup/#%E9%80%8F%E9%81%8E%E7%84%A1%E7%B7%9A%E9%99%A4%E9%8C%AF%E5%95%9F%E5%8B%95-%E9%80%8F%E9%81%8E%E9%80%A3%E7%B7%9A%E9%9B%BB%E8%85%A6%E5%95%9F%E5%8B%95-adb-%E6%AC%8A%E9%99%90%E5%8F%97%E9%99%90"
        )
        put(
            "en",
            "https://shizuku.rikka.app/guide/setup/#start-via-wireless-debugging-start-by-connecting-to-a-computer-the-permission-of-adb-is-limited"
        )
    }
}
