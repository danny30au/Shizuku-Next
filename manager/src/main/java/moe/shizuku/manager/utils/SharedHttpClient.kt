package moe.shizuku.manager.utils

import okhttp3.ConnectionPool
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

/**
 * Single lazily-created [OkHttpClient] shared across the manager.
 *
 * OkHttp's `newBuilder()` shares the parent client's `ConnectionPool`, `Dispatcher` thread pool,
 * and TLS session cache. Sharing one instance avoids duplicating worker threads and idle sockets
 * between [moe.shizuku.manager.module.ModuleCatalog] and [UpdateHelper], and lets background
 * memory trims evict idle connections without instantiating the client on headless wakes.
 */
internal object SharedHttpClient {

    private val clientLazy = lazy {
        OkHttpClient.Builder()
            .connectionPool(ConnectionPool(4, 2, TimeUnit.MINUTES))
            .build()
    }

    val base: OkHttpClient
        get() = clientLazy.value

    fun newBuilder(): OkHttpClient.Builder = base.newBuilder()

    fun evictIdleConnections() {
        if (!clientLazy.isInitialized()) return
        val client = clientLazy.value
        // Closing idle TLS sockets sends a TLS close_notify alert on the wire, which throws
        // NetworkOnMainThreadException if called synchronously from onTrimMemory / onActivityStopped.
        runCatching {
            client.dispatcher.executorService.execute {
                runCatching { client.connectionPool.evictAll() }
            }
        }
    }

    internal fun isInitialized(): Boolean = clientLazy.isInitialized()
}
