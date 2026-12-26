package moe.shizuku.manager.manage

import android.os.Build
import android.os.IBinder
import java.lang.reflect.Method
import moe.shizuku.manager.utils.Diag
import rikka.shizuku.Shizuku
import rikka.shizuku.ShizukuBinderWrapper
import rikka.shizuku.SystemServiceHelper

/**
 * Hidden telephony interface access through Shizuku.
 *
 * Android has no public API to read or change the allowed network types per subscription. The
 * approach of calling ITelephony through a binder wrapped by ShizukuBinderWrapper, the method
 * names and the user reason code follow NetToggle by Dhangofa
 * (https://github.com/Dhangofa/NetToggle). The reflection code is a separate Kotlin
 * implementation for Shizuku Next and tries the method shapes that different Android versions
 * and ROMs declare.
 */
internal object NetworkModeBinder {

    private const val TAG = "NetworkModeBinder"
    private const val REASON_USER = 0

    private val INT = Int::class.javaPrimitiveType!!
    private val LONG = Long::class.javaPrimitiveType!!
    private val BOOL = Boolean::class.javaPrimitiveType!!
    private val STRING = String::class.java

    private val SIG_INT = arrayOf<Class<*>>(INT)
    private val SIG_INT_INT = arrayOf<Class<*>>(INT, INT)
    private val SIG_INT_STR = arrayOf<Class<*>>(INT, STRING)
    private val SIG_INT_INT_STR = arrayOf<Class<*>>(INT, INT, STRING)
    private val SIG_INT_LONG = arrayOf<Class<*>>(INT, LONG)
    private val SIG_INT_INT_LONG = arrayOf<Class<*>>(INT, INT, LONG)
    private val SIG_INT_INT_LONG_STR = arrayOf<Class<*>>(INT, INT, LONG, STRING)
    private val SIG_BOOL = arrayOf<Class<*>>(BOOL)
    private val SIG_INT_BOOL = arrayOf<Class<*>>(INT, BOOL)

    private val telephonyApiClass: Class<*>? by lazy {
        runCatching { Class.forName("com.android.internal.telephony.ITelephony") }.getOrNull()
    }
    private val telephonyAsInterface: Method? by lazy {
        runCatching {
            Class.forName("com.android.internal.telephony.ITelephony\$Stub")
                .getDeclaredMethod("asInterface", IBinder::class.java)
                .apply { isAccessible = true }
        }.getOrNull()
    }
    private val registryApiClass: Class<*>? by lazy {
        runCatching { Class.forName("com.android.internal.telephony.ITelephonyRegistry") }.getOrNull()
    }
    private val registryAsInterface: Method? by lazy {
        runCatching {
            Class.forName("com.android.internal.telephony.ITelephonyRegistry\$Stub")
                .getDeclaredMethod("asInterface", IBinder::class.java)
                .apply { isAccessible = true }
        }.getOrNull()
    }

    private val getAllowedNetworkTypesMethod: Method? by lazy {
        telephonyApiClass?.let {
            resolveMethod(it, "getAllowedNetworkTypesForReason", SIG_INT_INT, SIG_INT_INT_STR, SIG_INT)
        }
    }
    private val getPreferredNetworkTypeMethod: Method? by lazy {
        telephonyApiClass?.let {
            resolveMethod(it, "getPreferredNetworkType", SIG_INT, SIG_INT_STR)
        }
    }
    private val setAllowedNetworkTypesMethod: Method? by lazy {
        telephonyApiClass?.let {
            resolveMethod(it, "setAllowedNetworkTypesForReason", SIG_INT_INT_LONG, SIG_INT_INT_LONG_STR, SIG_INT_LONG)
        }
    }
    private val setPreferredNetworkTypeMethod: Method? by lazy {
        telephonyApiClass?.let {
            resolveMethod(it, "setPreferredNetworkType", SIG_INT_INT, SIG_INT_INT_STR)
        }
    }
    private val notifyCarrierNetworkChangeMethod: Method? by lazy {
        registryApiClass?.let { api ->
            resolveMethod(api, "notifyCarrierNetworkChangeWithSubId", SIG_INT_BOOL)
                ?: resolveMethod(api, "notifyCarrierNetworkChange", SIG_BOOL)
        }
    }

    /**
     * Whether the Shizuku server is up.
     *
     * The manager app is allowed on the server as the manager UID, so checking the normal app
     * permission here reports denied while the server is running and usable.
     */
    fun isReady(): Boolean = runCatching {
        Shizuku.pingBinder()
    }.getOrDefault(false)

    /** Reads the mode on [subId], or null when the interface could not answer. */
    fun readMode(subId: Int, packageName: String): NetworkMode? {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val value = withPhone { phone ->
                telephonyApi()
                val method = getAllowedNetworkTypesMethod ?: return@withPhone null
                val result = when (method.parameterTypes.size) {
                    2 -> method.invoke(phone, subId, REASON_USER)
                    3 -> method.invoke(phone, subId, REASON_USER, packageName)
                    else -> method.invoke(phone, subId)
                }
                result as? Number
            } ?: return null
            return NetworkMode.fromMask(value.toLong()).takeIf { it != NetworkMode.UNKNOWN }
        }

        val legacy = withPhone { phone ->
            telephonyApi()
            val method = getPreferredNetworkTypeMethod ?: return@withPhone null
            val result = if (method.parameterTypes.size == 1) {
                method.invoke(phone, subId)
            } else {
                method.invoke(phone, subId, packageName)
            }
            result as? Number
        } ?: return null
        return NetworkMode.fromLegacyMode(legacy.toInt()).takeIf { it != NetworkMode.UNKNOWN }
    }

    /** Applies an allowed-network [bitmask] on Android 12 and newer. */
    fun setMask(subId: Int, bitmask: Long, packageName: String): Boolean =
        withPhone { phone ->
            telephonyApi()
            val method = setAllowedNetworkTypesMethod ?: return@withPhone false
            val result = when (method.parameterTypes.size) {
                3 -> method.invoke(phone, subId, REASON_USER, bitmask)
                4 -> method.invoke(phone, subId, REASON_USER, bitmask, packageName)
                else -> method.invoke(phone, subId, bitmask)
            }
            !(result is Boolean && !result)
        } ?: false

    /** Applies a legacy preferred-network mode below Android 12. */
    fun setLegacy(subId: Int, legacyMode: Int, packageName: String): Boolean =
        withPhone { phone ->
            telephonyApi()
            val method = setPreferredNetworkTypeMethod ?: return@withPhone false
            val result = if (method.parameterTypes.size == 2) {
                method.invoke(phone, subId, legacyMode)
            } else {
                method.invoke(phone, subId, legacyMode, packageName)
            }
            !(result is Boolean && !result)
        } ?: false

    /**
     * Asks the telephony registry to redraw the signal icon now.
     *
     * Some ROMs keep the old 4G/5G indicator for a while after the modem changes. This is best
     * effort only: a ROM that refuses the call still applied the mode.
     */
    fun nudgeUi(subId: Int) {
        runCatching {
            val raw = SystemServiceHelper.getSystemService("telephony.registry") ?: return@runCatching
            if (!raw.pingBinder()) return@runCatching
            val registry = registryAsInterface?.invoke(null, ShizukuBinderWrapper(raw)) ?: return@runCatching
            val method = notifyCarrierNetworkChangeMethod ?: return@runCatching
            if (method.parameterTypes.size == 2) {
                method.invoke(registry, subId, true)
                try {
                    Thread.sleep(50)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@runCatching
                }
                method.invoke(registry, subId, false)
            } else {
                method.invoke(registry, true)
                try {
                    Thread.sleep(50)
                } catch (e: InterruptedException) {
                    Thread.currentThread().interrupt()
                    return@runCatching
                }
                method.invoke(registry, false)
            }
        }.onFailure { Diag.warn(TAG, "Could not nudge the telephony UI", it) }
    }

    private fun telephonyApi(): Class<*> =
        telephonyApiClass ?: throw ClassNotFoundException("com.android.internal.telephony.ITelephony")

    private fun <T> withPhone(block: (Any) -> T): T? {
        if (!isReady()) return null
        return runCatching {
            val raw: IBinder = SystemServiceHelper.getSystemService("phone") ?: return null
            if (!raw.pingBinder()) return null
            val binder = ShizukuBinderWrapper(raw)
            if (!binder.pingBinder()) return null
            val phone = telephonyAsInterface?.invoke(null, binder) ?: return null
            block(phone)
        }.onFailure { Diag.warn(TAG, "Phone interface call failed", it) }.getOrNull()
    }

    private fun resolveMethod(
        type: Class<*>,
        name: String,
        vararg signatures: Array<Class<*>>
    ): Method? {
        val declared = type.declaredMethods
        for (signature in signatures) {
            val method = declared.firstOrNull {
                it.name == name && it.parameterTypes.contentEquals(signature)
            } ?: continue
            runCatching { method.isAccessible = true }
            return method
        }
        return null
    }
}
