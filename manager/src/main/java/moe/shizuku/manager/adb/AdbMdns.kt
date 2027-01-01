package moe.shizuku.manager.adb

import android.content.Context
import android.net.nsd.NsdManager
import android.net.nsd.NsdServiceInfo
import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.lifecycle.Observer
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import moe.shizuku.manager.start.hasPermission
import moe.shizuku.manager.start.localNetworkPermission
import java.io.IOException
import java.net.BindException
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.ServerSocket
import java.util.ArrayDeque

@RequiresApi(Build.VERSION_CODES.R)
class AdbMdns(
    context: Context,
    private val serviceType: String,
    private val allowSystemPicker: Boolean,
    private val observer: Observer<Pair<String, Int>>
) {

    constructor(
        context: Context,
        serviceType: String,
        observer: Observer<Pair<String, Int>>
    ) : this(context, serviceType, allowSystemPicker = true, observer = observer)

    private val appContext = context.applicationContext

    private val stateLock = Any()

    @Volatile
    private var running = false

    private var discoveryActive = false

    @Volatile
    private var usingSystemPicker = false

    @Volatile
    private var searchGeneration = 0L

    @Volatile
    private var serviceName: String? = null

    @Volatile
    private var lastNotified: Pair<String, Int>? = null

    // A fresh one for every search: NsdManager refuses a listener it has not finished with, and a
    // search that is stopped and started again straight away has not finished with the last one.
    private var listener: DiscoveryListener? = null
    private val nsdManager: NsdManager = context.applicationContext.getSystemService(NsdManager::class.java)

    /**
     * The service being resolved, and the ones found while it was.
     *
     * NsdManager resolves one service at a time on Android 11 to 13: a second resolve asked
     * for while the first is out is refused, and the service is simply never looked at. A
     * device that advertises more than one adb port - the phone's own, a stale announcement, a
     * second adb instance - therefore lost every port after the first to a race that looked like
     * discovery finding nothing. Queued and resolved one after another on API 30-33, and resolved
     * concurrently via [NsdManager.registerServiceInfoCallback] on API 34+.
     */
    @Volatile
    private var pendingResolve: NsdServiceInfo? = null
    private val resolveQueue = ArrayDeque<NsdServiceInfo>()
    // Typed as Any so class verification on API 30-33 never references API 34 ServiceInfoCallback.
    private val serviceInfoCallbacks = LinkedHashMap<String, Any>()
    private val resolveLock = Any()
    private val notifyLock = Any()

    fun start() {
        val currentListener: DiscoveryListener
        synchronized(stateLock) {
            if (running) return
            running = true
            usingSystemPicker = false
            discoveryActive = false
            serviceName = null
            lastNotified = null
            searchGeneration++
            currentListener = DiscoveryListener(this)
            listener = currentListener
        }

        val hasLocalNetworkPermission = localNetworkPermission()?.let {
            appContext.hasPermission(it)
        } ?: true
        if (shouldUseSystemNsdPicker(
                sdkInt = Build.VERSION.SDK_INT,
                hasLocalNetworkPermission = hasLocalNetworkPermission,
                allowSystemPicker = allowSystemPicker
            )
        ) {
            val pickerResult = Android17NsdCompat.discoverWithSystemPicker(
                nsdManager = nsdManager,
                serviceType = serviceType,
                executor = Dispatchers.IO.asExecutor(),
                listener = currentListener
            )
            if (pickerResult == Android17NsdCompat.PickerDiscoveryResult.STARTED) {
                val shouldStop = synchronized(stateLock) {
                    if (running && listener === currentListener) {
                        usingSystemPicker = true
                        discoveryActive = true
                        false
                    } else {
                        true
                    }
                }
                if (shouldStop) {
                    runCatching { nsdManager.stopServiceDiscovery(currentListener) }
                }
                return
            }
        }

        val proceed = synchronized(stateLock) {
            if (running && listener === currentListener) {
                discoveryActive = true
                true
            } else {
                false
            }
        }
        if (!proceed) return

        try {
            nsdManager.discoverServices(serviceType, NsdManager.PROTOCOL_DNS_SD, currentListener)
            val shouldStop = synchronized(stateLock) {
                !running || listener !== currentListener
            }
            if (shouldStop) {
                runCatching { nsdManager.stopServiceDiscovery(currentListener) }
            }
        } catch (e: Exception) {
            // Discovery that could not be started is not discovery that is running: leaving
            // this set made every later start() in this instance return as if the search were
            // under way, and the start that needed it waited out its whole timeout.
            Log.w(TAG, "onStartDiscoveryFailed: $serviceType", e)
            synchronized(stateLock) {
                if (listener === currentListener) {
                    discoveryActive = false
                    running = false
                    listener = null
                    searchGeneration++
                }
            }
        }
    }

    fun stop() {
        val currentListener: DiscoveryListener?
        val shouldStopDiscovery: Boolean
        synchronized(stateLock) {
            if (!running) return
            running = false
            usingSystemPicker = false
            shouldStopDiscovery = discoveryActive
            currentListener = listener
            discoveryActive = false
            listener = null
            searchGeneration++
            serviceName = null
            lastNotified = null
        }
        // Anything still queued belongs to a search that is over, and resolving it would hand
        // a closed flow a port it can no longer use.
        val callbacksToUnregister: List<Any>
        synchronized(resolveLock) {
            resolveQueue.clear()
            pendingResolve = null
            callbacksToUnregister = if (serviceInfoCallbacks.isEmpty()) {
                emptyList()
            } else {
                serviceInfoCallbacks.values.toList().also { serviceInfoCallbacks.clear() }
            }
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            for (cb in callbacksToUnregister) {
                unregisterServiceInfoCallbackApi34(cb)
            }
        }
        if (!shouldStopDiscovery || currentListener == null) return
        // Asked for whether or not the started callback has arrived yet: discovery can be
        // starting when this is called, and the request to stop it is what ends it either way.
        // The old check only stopped a search this class had been told had started, so a stop
        // in the moment before that callback left it running for the rest of the process.
        try {
            nsdManager.stopServiceDiscovery(currentListener)
        } catch (e: Exception) {
            Log.w(TAG, "onStopDiscoveryFailed: $serviceType", e)
        }
    }

    private fun onServiceFound(source: DiscoveryListener, info: NsdServiceInfo) {
        val generation = synchronized(stateLock) {
            if (!running || listener !== source) return
            searchGeneration
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE) {
            registerServiceInfoCallbackApi34(info, generation)
            return
        }
        synchronized(resolveLock) {
            if (!running || searchGeneration != generation) return
            if (pendingResolve == null) {
                resolve(info, generation)
            } else if (resolveQueue.size < MAX_RESOLVE_QUEUE) {
                resolveQueue.add(info)
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun registerServiceInfoCallbackApi34(info: NsdServiceInfo, generation: Long) {
        val name = info.serviceName ?: return
        val callback = Api34ServiceInfoCallback(this, name, generation)
        val registered = synchronized(resolveLock) {
            if (!running || searchGeneration != generation) return
            if (serviceInfoCallbacks.containsKey(name) || serviceInfoCallbacks.size >= MAX_RESOLVE_QUEUE) {
                false
            } else {
                serviceInfoCallbacks[name] = callback
                true
            }
        }
        if (!registered) return
        try {
            nsdManager.registerServiceInfoCallback(info, Dispatchers.IO.asExecutor(), callback)
            val stale = synchronized(resolveLock) {
                val isStale = !running || searchGeneration != generation || serviceInfoCallbacks[name] !== callback
                if (isStale && serviceInfoCallbacks[name] === callback) {
                    serviceInfoCallbacks.remove(name)
                }
                isStale
            }
            if (stale) {
                unregisterServiceInfoCallbackApi34(callback)
            }
        } catch (e: Exception) {
            Log.w(TAG, "registerServiceInfoCallback failed: $name", e)
            synchronized(resolveLock) {
                if (serviceInfoCallbacks[name] === callback) {
                    serviceInfoCallbacks.remove(name)
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun unregisterServiceInfoCallbackApi34(callback: Any) {
        runCatching {
            nsdManager.unregisterServiceInfoCallback(callback as NsdManager.ServiceInfoCallback)
        }.onFailure {
            Log.w(TAG, "unregisterServiceInfoCallback failed", it)
        }
    }

    /**
     * Resolves [info], and forgets it if the platform refuses so the queue is not stuck behind
     * a service that will never answer.
     */
    @Suppress("DEPRECATION")
    private fun resolve(info: NsdServiceInfo, generation: Long) {
        pendingResolve = info
        try {
            nsdManager.resolveService(info, ResolveListener(this, generation))
        } catch (e: Exception) {
            Log.w(TAG, "onResolveFailed: ${info.serviceName}", e)
            drainResolveQueue(generation)
        }
    }

    private fun onResolveFailed(generation: Long) {
        drainResolveQueue(generation)
    }

    private fun drainResolveQueue(generation: Long) {
        synchronized(resolveLock) {
            if (searchGeneration != generation) return
            pendingResolve = null
            if (!running) {
                resolveQueue.clear()
                return
            }
            val next = resolveQueue.poll() ?: return
            resolve(next, generation)
        }
    }

    private fun onServiceLost(source: DiscoveryListener, info: NsdServiceInfo) {
        val generation = synchronized(stateLock) {
            if (!running || listener !== source) return
            searchGeneration
        }
        val name = info.serviceName
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.UPSIDE_DOWN_CAKE && name != null) {
            val removed = synchronized(resolveLock) {
                if (searchGeneration == generation) serviceInfoCallbacks.remove(name) else null
            }
            if (removed != null) {
                unregisterServiceInfoCallbackApi34(removed)
            }
        }
        synchronized(notifyLock) {
            if (running && searchGeneration == generation && name == serviceName) {
                lastNotified = null
                observer.onChanged("" to -1)
            }
        }
    }

    private fun onStartDiscoveryFailed(source: DiscoveryListener) {
        synchronized(stateLock) {
            if (listener !== source) return
            discoveryActive = false
            running = false
            listener = null
            searchGeneration++
        }
    }

    private fun onDiscoveryStopped(source: DiscoveryListener) {
        // FLAG_SHOW_PICKER auto-stops discovery once the user picks a service or dismisses the
        // picker. Keep `running` true so any in-flight ServiceInfoCallback resolution still
        // delivers the resolved port, while avoiding a redundant stopServiceDiscovery() call.
        synchronized(stateLock) {
            if (listener !== source) return
            discoveryActive = false
        }
    }

    private fun onServiceResolved(resolvedService: NsdServiceInfo, generation: Long) {
        try {
            if (!running || searchGeneration != generation) return
            @Suppress("DEPRECATION")
            val host = resolvedService.host?.hostAddress ?: return
            notifyIfLocalAndListening(
                resolvedService.serviceName,
                listOf(host),
                resolvedService.port,
                generation
            )
        } finally {
            drainResolveQueue(generation)
        }
    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    private fun onServiceUpdatedApi34(resolvedService: NsdServiceInfo, generation: Long) {
        if (!running || searchGeneration != generation) return
        val candidates = resolvedService.hostAddresses
            .mapNotNull { it.hostAddress }
            .ifEmpty {
                @Suppress("DEPRECATION")
                listOfNotNull(resolvedService.host?.hostAddress)
            }
        notifyIfLocalAndListening(resolvedService.serviceName, candidates, resolvedService.port, generation)
    }

    private fun notifyIfLocalAndListening(
        name: String?,
        candidates: List<String>,
        port: Int,
        generation: Long
    ) {
        if (!running || searchGeneration != generation || candidates.isEmpty() || port !in 1..65535) return
        val localAddresses = collectLocalAddresses()
        val matchedLocal = findMatchingLocalHost(candidates, localAddresses)
        val pickerActive = usingSystemPicker
        if (matchedLocal == null && !pickerActive) return
        val loopbackBound = isAddressPortBound("127.0.0.1", port)
        val host = matchedLocal ?: resolveTargetHost(
            candidateAddresses = candidates,
            localAddresses = localAddresses,
            usingSystemPicker = pickerActive,
            loopbackPortBound = loopbackBound
        ) ?: return
        val listening = loopbackBound || (host != "127.0.0.1" && isAddressPortBound(host, port))
        if (!running || searchGeneration != generation || !listening) return
        val pair = host to port
        synchronized(notifyLock) {
            if (!running || searchGeneration != generation || pair == lastNotified) return
            serviceName = name
            lastNotified = pair
            observer.onChanged(pair)
        }
    }

    private fun collectLocalAddresses(): Set<String> {
        val addresses = HashSet<String>()
        val interfaces = runCatching { NetworkInterface.getNetworkInterfaces() }.getOrNull() ?: return addresses
        while (interfaces.hasMoreElements()) {
            val inetAddresses = interfaces.nextElement().inetAddresses
            while (inetAddresses.hasMoreElements()) {
                inetAddresses.nextElement().hostAddress?.let { addresses.add(normalizeHostAddress(it)) }
            }
        }
        return addresses
    }

    private fun isAddressPortBound(address: String, port: Int): Boolean {
        if (port !in 1..65535) return false
        return try {
            ServerSocket().use {
                it.bind(InetSocketAddress(address, port), 1)
                false
            }
        } catch (e: IOException) {
            isPortInUseBindException(e)
        }
    }

    internal class DiscoveryListener(private val adbMdns: AdbMdns) : NsdManager.DiscoveryListener {
        override fun onDiscoveryStarted(serviceType: String) {
            Log.v(TAG, "onDiscoveryStarted: $serviceType")
        }

        override fun onStartDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStartDiscoveryFailed: $serviceType, $errorCode")
            adbMdns.onStartDiscoveryFailed(this)
        }

        override fun onDiscoveryStopped(serviceType: String) {
            Log.v(TAG, "onDiscoveryStopped: $serviceType")
            adbMdns.onDiscoveryStopped(this)
        }

        override fun onStopDiscoveryFailed(serviceType: String, errorCode: Int) {
            Log.v(TAG, "onStopDiscoveryFailed: $serviceType, $errorCode")
        }

        override fun onServiceFound(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceFound: ${serviceInfo.serviceName}")

            adbMdns.onServiceFound(this, serviceInfo)
        }

        override fun onServiceLost(serviceInfo: NsdServiceInfo) {
            Log.v(TAG, "onServiceLost: ${serviceInfo.serviceName}")

            adbMdns.onServiceLost(this, serviceInfo)
        }
    }

    internal class ResolveListener(
        private val adbMdns: AdbMdns,
        private val generation: Long
    ) : NsdManager.ResolveListener {
        override fun onResolveFailed(nsdServiceInfo: NsdServiceInfo, i: Int) {
            Log.w(TAG, "onResolveFailed: ${nsdServiceInfo.serviceName}, code=$i")
            adbMdns.onResolveFailed(generation)
        }

        override fun onServiceResolved(nsdServiceInfo: NsdServiceInfo) {
            adbMdns.onServiceResolved(nsdServiceInfo, generation)
        }

    }

    @RequiresApi(Build.VERSION_CODES.UPSIDE_DOWN_CAKE)
    internal class Api34ServiceInfoCallback(
        private val adbMdns: AdbMdns,
        private val name: String,
        private val generation: Long
    ) : NsdManager.ServiceInfoCallback {
        override fun onServiceInfoCallbackRegistrationFailed(errorCode: Int) {
            Log.w(TAG, "onServiceInfoCallbackRegistrationFailed: $name, code=$errorCode")
            synchronized(adbMdns.resolveLock) {
                if (adbMdns.serviceInfoCallbacks[name] === this) {
                    adbMdns.serviceInfoCallbacks.remove(name)
                }
            }
        }

        override fun onServiceUpdated(serviceInfo: NsdServiceInfo) {
            val active = synchronized(adbMdns.resolveLock) {
                adbMdns.running &&
                    adbMdns.searchGeneration == generation &&
                    adbMdns.serviceInfoCallbacks[name] === this
            }
            if (!active) return
            adbMdns.onServiceUpdatedApi34(serviceInfo, generation)
        }

        override fun onServiceLost() {
            val removed = synchronized(adbMdns.resolveLock) {
                if (adbMdns.serviceInfoCallbacks[name] === this) {
                    adbMdns.serviceInfoCallbacks.remove(name)
                } else {
                    null
                }
            }
            if (removed != null) {
                adbMdns.unregisterServiceInfoCallbackApi34(removed)
            }
            if (removed == null) return
            synchronized(adbMdns.notifyLock) {
                if (adbMdns.running && adbMdns.searchGeneration == generation && name == adbMdns.serviceName) {
                    adbMdns.lastNotified = null
                    adbMdns.observer.onChanged("" to -1)
                }
            }
        }

        override fun onServiceInfoCallbackUnregistered() {
            Log.v(TAG, "onServiceInfoCallbackUnregistered: $name")
        }
    }

    companion object {
        private const val MAX_RESOLVE_QUEUE = 64
        const val TLS_CONNECT = "_adb-tls-connect._tcp"
        const val TLS_PAIRING = "_adb-tls-pairing._tcp"
        const val TAG = "AdbMdns"
    }
}

internal fun normalizeHostAddress(address: String): String =
    address.substringBefore('%')

/**
 * Returns the first candidate host that matches a local network interface address,
 * preferring IPv4 over IPv6 when both are advertised for the same mDNS service.
 */
internal fun findMatchingLocalHost(
    candidateAddresses: List<String>,
    localAddresses: Set<String>
): String? {
    if (candidateAddresses.isEmpty() || localAddresses.isEmpty()) return null
    var fallbackIpv6: String? = null
    for (raw in candidateAddresses) {
        val normalized = normalizeHostAddress(raw)
        if (normalized in localAddresses) {
            if (':' !in normalized) return normalized
            if (fallbackIpv6 == null) fallbackIpv6 = normalized
        }
    }
    return fallbackIpv6
}

/**
 * Chooses the local host to report for a resolved mDNS service.
 *
 * Normally matches one of [candidateAddresses] against the device's own [localAddresses]. When
 * discovery ran via Android 17's system picker and local interface enumeration was filtered or did
 * not match, falls back to `127.0.0.1` ONLY if this device's own loopback port is confirmed bound
 * (so a remote device picked from the LAN is still rejected).
 */
internal fun resolveTargetHost(
    candidateAddresses: List<String>,
    localAddresses: Set<String>,
    usingSystemPicker: Boolean,
    loopbackPortBound: Boolean
): String? {
    findMatchingLocalHost(candidateAddresses, localAddresses)?.let { return it }
    if (usingSystemPicker && loopbackPortBound) return "127.0.0.1"
    return null
}

/**
 * Returns true when a bind failure indicates another socket is already listening on the port
 * (`EADDRINUSE`), while rejecting permission denials (`EACCES`/`EPERM`) and vanished interfaces
 * (`EADDRNOTAVAIL`) that can occur under Android 17 Local Network Protection or Wi-Fi handoffs.
 */
internal fun isPortInUseBindException(error: Throwable): Boolean {
    if (error !is BindException) return false
    val msg = error.message ?: return true
    if (msg.contains("EADDRNOTAVAIL", ignoreCase = true) ||
        msg.contains("Cannot assign requested address", ignoreCase = true)
    ) {
        return false
    }
    return true
}
