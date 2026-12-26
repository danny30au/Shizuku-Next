package moe.shizuku.manager.manage

import android.content.pm.PackageInfo
import moe.shizuku.manager.utils.UserHandleCompat

/**
 * The key one firewall rule is stored under: the package, and the Android user when it is not
 * the user running this app.
 *
 * A work profile or a cloned app has the same package name as the copy in the main user, but a
 * different uid. The key keeps the two apart in the list and in the preferences.
 */
object FirewallKey {

    fun of(userId: Int, packageName: String): String =
        if (userId == UserHandleCompat.myUserId()) packageName else "$userId:$packageName"

    fun fromUid(uid: Int, packageName: String): String =
        of(UserHandleCompat.getUserId(uid), packageName)

    fun userIdOf(key: String): Int {
        val separator = key.indexOf(':')
        if (separator <= 0) return UserHandleCompat.myUserId()
        return parseUserIdPrefix(key, separator) ?: UserHandleCompat.myUserId()
    }

    fun packageOf(key: String): String {
        val separator = key.indexOf(':')
        if (separator <= 0) return key
        return if (parseUserIdPrefix(key, separator) == null) {
            key
        } else {
            key.substring(separator + 1)
        }
    }

    private fun parseUserIdPrefix(key: String, end: Int): Int? {
        var i = 0
        val negative = key[0] == '-'
        if (negative) {
            i = 1
            if (i >= end) return null
        } else if (key[0] == '+') {
            i = 1
            if (i >= end) return null
        }
        var acc = 0L
        while (i < end) {
            val d = key[i] - '0'
            if (d !in 0..9) return null
            acc = acc * 10 + d
            if (acc > Int.MAX_VALUE.toLong() + 1L) return null
            i++
        }
        val value = if (negative) -acc else acc
        return if (value in Int.MIN_VALUE..Int.MAX_VALUE) value.toInt() else null
    }
}

fun PackageInfo.firewallKey(): String =
    if (this is RemovedPackageInfo) FirewallKey.of(removedUser, packageName)
    else FirewallKey.fromUid(applicationInfo?.uid ?: 0, packageName)
