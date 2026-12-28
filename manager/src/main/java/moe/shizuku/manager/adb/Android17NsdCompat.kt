package moe.shizuku.manager.adb

import android.net.nsd.NsdManager
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import java.lang.reflect.Constructor
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.util.concurrent.Executor

/**
 * Reflection bridge for Android 17 (API 37)'s system-mediated NSD service picker
 * (`DiscoveryRequest.Builder(serviceType).setFlags(DiscoveryRequest.FLAG_SHOW_PICKER)` +
 * `NsdManager.discoverServices(DiscoveryRequest, Executor, DiscoveryListener)`).
 *
 * Isolating these calls behind reflection lets the project keep compiling cleanly on
 * `compileSdk = 36` with strict `NewApi` lint while automatically unlocking zero-permission
 * local-service discovery on Android 17+ whenever the user has declined `ACCESS_LOCAL_NETWORK`.
 */
@RequiresApi(Build.VERSION_CODES.R)
internal object Android17NsdCompat {

    private const val TAG = "Android17NsdCompat"
    private const val DISCOVERY_REQUEST_CLASS = "android.net.nsd.DiscoveryRequest"
    private const val DISCOVERY_REQUEST_BUILDER_CLASS = "android.net.nsd.DiscoveryRequest\$Builder"
    private const val FLAG_SHOW_PICKER_FIELD = "FLAG_SHOW_PICKER"
    private const val DEFAULT_FLAG_SHOW_PICKER = 2L

    enum class PickerDiscoveryResult {
        /** System picker discovery started; platform will auto-stop after selection or cancel. */
        STARTED,

        /** API 37 `DiscoveryRequest` / `FLAG_SHOW_PICKER` symbols are not present on this build. */
        UNAVAILABLE,

        /** API existed, but the platform refused to start picker discovery (e.g. no UI window). */
        FAILED
    }

    private class Handles(
        val builderCtor: Constructor<*>,
        val setFlagsMethod: Method,
        val setFlagsTakesInt: Boolean,
        val buildMethod: Method,
        val discoverServicesMethod: Method,
        val flagShowPicker: Long
    )

    private val handles: Handles? by lazy { resolveHandles() }

    fun isPickerApiAvailable(): Boolean = Build.VERSION.SDK_INT >= 37 && handles != null

    /**
     * Starts system-mediated NSD discovery with `DiscoveryRequest.FLAG_SHOW_PICKER`.
     *
     * Once the user picks a service from the system UI, `NsdManager` delivers it via
     * [listener]'s `onServiceFound` and automatically stops discovery. Follow-up
     * `registerServiceInfoCallback` resolution for that service works without `ACCESS_LOCAL_NETWORK`.
     */
    fun discoverWithSystemPicker(
        nsdManager: NsdManager,
        serviceType: String,
        executor: Executor,
        listener: NsdManager.DiscoveryListener
    ): PickerDiscoveryResult {
        if (Build.VERSION.SDK_INT < 37) return PickerDiscoveryResult.UNAVAILABLE
        val api = handles ?: return PickerDiscoveryResult.UNAVAILABLE

        return try {
            val builder = api.builderCtor.newInstance(serviceType)
            if (api.setFlagsTakesInt) {
                api.setFlagsMethod.invoke(builder, api.flagShowPicker.toInt())
            } else {
                api.setFlagsMethod.invoke(builder, api.flagShowPicker)
            }
            val request = api.buildMethod.invoke(builder)
                ?: return PickerDiscoveryResult.FAILED
            api.discoverServicesMethod.invoke(nsdManager, request, executor, listener)
            Log.i(TAG, "Started Android 17 system-mediated NSD picker for $serviceType")
            PickerDiscoveryResult.STARTED
        } catch (e: InvocationTargetException) {
            Log.w(TAG, "System-mediated NSD picker refused for $serviceType", e.cause ?: e)
            PickerDiscoveryResult.FAILED
        } catch (e: Throwable) {
            Log.w(TAG, "System-mediated NSD picker failed for $serviceType", e)
            PickerDiscoveryResult.FAILED
        }
    }

    private fun resolveHandles(): Handles? {
        if (Build.VERSION.SDK_INT < 37) return null
        return try {
            val requestClass = Class.forName(DISCOVERY_REQUEST_CLASS)
            val builderClass = Class.forName(DISCOVERY_REQUEST_BUILDER_CLASS)
            val builderCtor = builderClass.getConstructor(String::class.java)

            val flagShowPicker = runCatching {
                val field = requestClass.getField(FLAG_SHOW_PICKER_FIELD)
                if (field.type == Int::class.javaPrimitiveType) {
                    field.getInt(null).toLong()
                } else {
                    field.getLong(null)
                }
            }.getOrDefault(DEFAULT_FLAG_SHOW_PICKER)

            val longSetFlags = runCatching {
                builderClass.getMethod("setFlags", Long::class.javaPrimitiveType)
            }.getOrNull()
            val intSetFlags = if (longSetFlags == null) {
                runCatching {
                    builderClass.getMethod("setFlags", Int::class.javaPrimitiveType)
                }.getOrNull()
            } else {
                null
            }
            val setFlagsMethod = longSetFlags ?: intSetFlags ?: return null
            val buildMethod = builderClass.getMethod("build")
            val discoverServicesMethod = NsdManager::class.java.getMethod(
                "discoverServices",
                requestClass,
                Executor::class.java,
                NsdManager.DiscoveryListener::class.java
            )

            Handles(
                builderCtor = builderCtor,
                setFlagsMethod = setFlagsMethod,
                setFlagsTakesInt = longSetFlags == null,
                buildMethod = buildMethod,
                discoverServicesMethod = discoverServicesMethod,
                flagShowPicker = flagShowPicker
            )
        } catch (e: Throwable) {
            Log.d(TAG, "Android 17 NSD DiscoveryRequest picker API unavailable", e)
            null
        }
    }
}

/**
 * Whether NSD discovery should use Android 17's system-mediated picker (`FLAG_SHOW_PICKER`)
 * instead of direct local-network scanning.
 *
 * Only activated on Android 17+ (API 37+) when the user has not granted `ACCESS_LOCAL_NETWORK`
 * and the caller allows interactive UI (excluding headless locked-boot starts).
 */
internal fun shouldUseSystemNsdPicker(
    sdkInt: Int,
    hasLocalNetworkPermission: Boolean,
    allowSystemPicker: Boolean
): Boolean = sdkInt >= 37 && !hasLocalNetworkPermission && allowSystemPicker
