package moe.shizuku.manager.utils

import android.system.Os

object UserHandleCompat {

    const val PER_USER_RANGE = 100_000

    private val myUserIdValue: Int = getUserId(Os.getuid())

    @JvmStatic
    fun getUserId(uid: Int): Int = uid / PER_USER_RANGE

    @JvmStatic
    fun getAppId(uid: Int): Int = uid % PER_USER_RANGE

    @JvmStatic
    fun myUserId(): Int = myUserIdValue
}
