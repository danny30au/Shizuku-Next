package moe.shizuku.manager.adb

import android.os.Build
import android.util.Log
import androidx.annotation.RequiresApi
import com.android.org.conscrypt.Conscrypt
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.IOException
import java.net.InetSocketAddress
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicLong
import javax.net.ssl.SSLSocket

private const val TAG = "AdbPairClient"

private const val kCurrentKeyHeaderVersion = 1.toByte()
private const val kMinSupportedKeyHeaderVersion = 1.toByte()
private const val kMaxSupportedKeyHeaderVersion = 1.toByte()
private const val kMaxPeerInfoSize = 8192
private const val kMaxPayloadSize = kMaxPeerInfoSize * 2

private const val kExportedKeyLabel = "adb-label\u0000"
private const val kExportedKeySize = 64

private const val kPairingPacketHeaderSize = 6

private const val kSocketTimeoutMs = 30_000
private const val kLoopbackConnectTimeoutMs = 2_000
private const val kLoopbackHost = "127.0.0.1"

private class PeerInfo(
        val type: Byte,
        data: ByteArray) {

    val data = ByteArray(kMaxPeerInfoSize - 1)

    init {
        data.copyInto(this.data, 0, 0, data.size.coerceAtMost(kMaxPeerInfoSize - 1))
    }

    enum class Type(val value: Byte) {
        ADB_RSA_PUB_KEY(0.toByte()),
        ADB_DEVICE_GUID(1.toByte()),
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.run {
            put(type)
            put(data)
        }

        Log.d(TAG, "write PeerInfo ${toStringShort()}")
    }

    override fun toString(): String {
        return "PeerInfo(${toStringShort()})"
    }

    fun toStringShort(): String {
        return "type=$type, size=${data.size}"
    }

    companion object {

        fun readFrom(buffer: ByteBuffer): PeerInfo {
            val type = buffer.get()
            val data = ByteArray(kMaxPeerInfoSize - 1)
            buffer.get(data)
            return PeerInfo(type, data)
        }
    }
}

private class PairingPacketHeader(
        val version: Byte,
        val type: Byte,
        val payload: Int) {

    enum class Type(val value: Byte) {
        SPAKE2_MSG(0.toByte()),
        PEER_INFO(1.toByte())
    }

    fun writeTo(buffer: ByteBuffer) {
        buffer.run {
            put(version)
            put(type)
            putInt(payload)
        }

        Log.d(TAG, "write PairingPacketHeader ${toStringShort()}")
    }

    override fun toString(): String {
        return "PairingPacketHeader(${toStringShort()})"
    }

    fun toStringShort(): String {
        return "version=${version.toInt()}, type=${type.toInt()}, payload=$payload"
    }

    companion object {

        fun readFrom(buffer: ByteBuffer): PairingPacketHeader? {
            val version = buffer.get()
            val type = buffer.get()
            val payload = buffer.int

            if (version < kMinSupportedKeyHeaderVersion || version > kMaxSupportedKeyHeaderVersion) {
                Log.e(TAG, "PairingPacketHeader version mismatch (us=$kCurrentKeyHeaderVersion them=${version})")
                return null
            }
            if (type != Type.SPAKE2_MSG.value && type != Type.PEER_INFO.value) {
                Log.e(TAG, "Unknown PairingPacket type=${type}")
                return null
            }
            if (payload <= 0 || payload > kMaxPayloadSize) {
                Log.e(TAG, "header payload not within a safe payload size (size=${payload})")
                return null
            }

            val header = PairingPacketHeader(version, type, payload)
            Log.d(TAG, "read PairingPacketHeader ${header.toStringShort()}")
            return header
        }
    }
}

private class PairingContext private constructor(nativePtr: Long) {

    private val nativePtr = AtomicLong(nativePtr)

    val msg: ByteArray

    init {
        msg = try {
            nativeMsg(nativePtr) ?: throw IllegalStateException("nativeMsg returned null")
        } catch (t: Throwable) {
            destroy()
            throw t
        }
    }

    fun initCipher(theirMsg: ByteArray): Boolean {
        val ptr = nativePtr.get()
        return ptr != 0L && nativeInitCipher(ptr, theirMsg)
    }

    fun encrypt(`in`: ByteArray): ByteArray? {
        val ptr = nativePtr.get()
        return if (ptr != 0L) nativeEncrypt(ptr, `in`) else null
    }

    fun decrypt(`in`: ByteArray): ByteArray? {
        val ptr = nativePtr.get()
        return if (ptr != 0L) nativeDecrypt(ptr, `in`) else null
    }

    fun destroy() {
        val ptr = nativePtr.getAndSet(0L)
        if (ptr != 0L) nativeDestroy(ptr)
    }

    private external fun nativeMsg(nativePtr: Long): ByteArray?

    private external fun nativeInitCipher(nativePtr: Long, theirMsg: ByteArray): Boolean

    private external fun nativeEncrypt(nativePtr: Long, inbuf: ByteArray): ByteArray?

    private external fun nativeDecrypt(nativePtr: Long, inbuf: ByteArray): ByteArray?

    private external fun nativeDestroy(nativePtr: Long)

    companion object {

        fun create(password: ByteArray): PairingContext? {
            val nativePtr = nativeConstructor(true, password)
            return if (nativePtr != 0L) PairingContext(nativePtr) else null
        }

        @JvmStatic
        private external fun nativeConstructor(isClient: Boolean, password: ByteArray): Long
    }
}

@RequiresApi(Build.VERSION_CODES.R)
class AdbPairingClient(private val host: String, private val port: Int, private val pairCode: String, private val key: AdbKey) : Closeable {

    private enum class State {
        Ready,
        ExchangingMsgs,
        ExchangingPeerInfo,
        Stopped
    }

    @Volatile
    private var socket: Socket? = null
    @Volatile
    private var sslSocket: SSLSocket? = null
    @Volatile
    private var closed = false
    private lateinit var inputStream: DataInputStream
    private lateinit var outputStream: DataOutputStream

    private val peerInfo: PeerInfo = PeerInfo(PeerInfo.Type.ADB_RSA_PUB_KEY.value, key.adbPublicKey)
    private lateinit var pairingContext: PairingContext
    private var state: State = State.Ready

    fun start(): Boolean {
        check(state == State.Ready) { "AdbPairingClient cannot be started more than once" }
        setupTlsConnection()

        state = State.ExchangingMsgs

        if (!doExchangeMsgs()) {
            state = State.Stopped
            return false
        }

        state = State.ExchangingPeerInfo

        if (!doExchangePeerInfo()) {
            state = State.Stopped
            return false
        }

        state = State.Stopped
        return true
    }

    private fun setupTlsConnection() {
        try {
            val (rawSocket, connectedHost) = connectRawSocket(pairingCandidateHosts(host), port)
            socket = rawSocket
            rawSocket.soTimeout = kSocketTimeoutMs
            rawSocket.tcpNoDelay = true

            val sslContext = key.sslContext
            val tlsSocket = sslContext.socketFactory.createSocket(rawSocket, connectedHost, port, true) as SSLSocket
            sslSocket = tlsSocket
            if (closed) {
                throw IOException("Pairing cancelled")
            }
            tlsSocket.soTimeout = kSocketTimeoutMs
            tlsSocket.startHandshake()
            Log.d(TAG, "Handshake succeeded.")

            inputStream = DataInputStream(tlsSocket.inputStream)
            outputStream = DataOutputStream(tlsSocket.outputStream)

            // The bytes, not the character count: a non-ASCII code made the array too small.
            val pairCodeBytes = pairCode.toByteArray(Charsets.UTF_8)
            val keyMaterial = Conscrypt.exportKeyingMaterial(tlsSocket, kExportedKeyLabel, null, kExportedKeySize)
            val passwordBytes = ByteArray(pairCodeBytes.size + keyMaterial.size)
            val pairingContext = try {
                pairCodeBytes.copyInto(passwordBytes)
                keyMaterial.copyInto(passwordBytes, pairCodeBytes.size)
                PairingContext.create(passwordBytes)
            } finally {
                pairCodeBytes.fill(0)
                keyMaterial.fill(0)
                passwordBytes.fill(0)
            }
            checkNotNull(pairingContext) { "Unable to create PairingContext." }
            this.pairingContext = pairingContext
        } catch (t: Throwable) {
            close()
            throw t
        }
    }

    /**
     * Connects to the first reachable pairing host, trying local loopback before any LAN address
     * so on-device pairing bypasses Android 17 Local Network Protection and VPN routing while
     * still falling back to the resolved LAN host if an OEM adbd binds only to wlan0.
     */
    private fun connectRawSocket(candidates: List<String>, port: Int): Pair<Socket, String> {
        var lastError: IOException? = null
        for ((index, candidate) in candidates.withIndex()) {
            if (closed) throw IOException("Pairing cancelled")
            val rawSocket = Socket()
            socket = rawSocket
            if (closed) {
                runCatching { rawSocket.close() }
                socket = null
                throw IOException("Pairing cancelled")
            }
            val timeoutMs = if (candidate == kLoopbackHost && index < candidates.lastIndex) {
                kLoopbackConnectTimeoutMs
            } else {
                kSocketTimeoutMs
            }
            try {
                rawSocket.connect(InetSocketAddress(candidate, port), timeoutMs)
                if (closed) {
                    runCatching { rawSocket.close() }
                    socket = null
                    throw IOException("Pairing cancelled")
                }
                return rawSocket to candidate
            } catch (e: IOException) {
                runCatching { rawSocket.close() }
                if (socket === rawSocket) socket = null
                if (closed) throw e
                lastError = e
                if (index < candidates.lastIndex) {
                    Log.d(TAG, "Pairing connect to $candidate:$port failed (${e.message}); trying fallback")
                }
            } catch (t: Throwable) {
                runCatching { rawSocket.close() }
                if (socket === rawSocket) socket = null
                throw t
            }
        }
        throw lastError ?: IOException("No pairing host candidates for port $port")
    }

    private fun createHeader(type: PairingPacketHeader.Type, payloadSize: Int): PairingPacketHeader {
        return PairingPacketHeader(kCurrentKeyHeaderVersion, type.value, payloadSize)
    }

    private fun readHeader(): PairingPacketHeader? {
        val bytes = ByteArray(kPairingPacketHeaderSize)
        inputStream.readFully(bytes)
        val buffer = ByteBuffer.wrap(bytes).order(ByteOrder.BIG_ENDIAN)
        return PairingPacketHeader.readFrom(buffer)
    }

    private fun writeHeader(header: PairingPacketHeader, payload: ByteArray) {
        val buffer = ByteBuffer.allocate(kPairingPacketHeaderSize).order(ByteOrder.BIG_ENDIAN)
        header.writeTo(buffer)

        outputStream.write(buffer.array())
        outputStream.write(payload)
        Log.d(TAG, "write payload, size=${payload.size}")
    }

    private fun doExchangeMsgs(): Boolean {
        val msg = pairingContext.msg
        val size = msg.size

        val ourHeader = createHeader(PairingPacketHeader.Type.SPAKE2_MSG, size)
        writeHeader(ourHeader, msg)

        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.SPAKE2_MSG.value) return false

        val theirMessage = ByteArray(theirHeader.payload)
        inputStream.readFully(theirMessage)

        if (!pairingContext.initCipher(theirMessage)) return false
        return true
    }

    private fun doExchangePeerInfo(): Boolean {
        val buf = ByteBuffer.allocate(kMaxPeerInfoSize).order(ByteOrder.BIG_ENDIAN)
        peerInfo.writeTo(buf)

        val outbuf = pairingContext.encrypt(buf.array()) ?: return false

        val ourHeader = createHeader(PairingPacketHeader.Type.PEER_INFO, outbuf.size)
        writeHeader(ourHeader, outbuf)

        val theirHeader = readHeader() ?: return false
        if (theirHeader.type != PairingPacketHeader.Type.PEER_INFO.value) return false

        val theirMessage = ByteArray(theirHeader.payload)
        inputStream.readFully(theirMessage)

        val decrypted = pairingContext.decrypt(theirMessage) ?: throw AdbInvalidPairingCodeException()
        if (decrypted.size != kMaxPeerInfoSize) {
            Log.e(TAG, "Got size=${decrypted.size} PeerInfo.size=$kMaxPeerInfoSize")
            return false
        }
        val theirPeerInfo = PeerInfo.readFrom(ByteBuffer.wrap(decrypted))
        Log.d(TAG, theirPeerInfo.toString())
        return true
    }

    /**
     * Interrupts any in-flight connect, TLS handshake, or blocking read/write from another thread
     * without touching native [pairingContext] state (which is destroyed by [close] on the owning
     * thread).
     */
    internal fun closeSocket() {
        closed = true
        runCatching { sslSocket?.close() }
        runCatching { socket?.close() }
    }

    override fun close() {
        closed = true
        state = State.Stopped
        if (::inputStream.isInitialized) {
            runCatching { inputStream.close() }
        }
        if (::outputStream.isInitialized) {
            runCatching { outputStream.close() }
        }
        runCatching { sslSocket?.close() }
        sslSocket = null
        runCatching { socket?.close() }
        socket = null

        if (::pairingContext.isInitialized) {
            runCatching { pairingContext.destroy() }
        }
    }

    companion object {

        init {
            System.loadLibrary("adb")
        }

        @JvmStatic
        external fun available(): Boolean
    }
}

/**
 * Returns the ordered hosts to try when connecting to a local ADB pairing port.
 *
 * Local loopback (`127.0.0.1`) is always tried first because same-profile loopback is exempt
 * from Android 17 Local Network Protection (`ACCESS_LOCAL_NETWORK`) and VPN routing. A distinct
 * resolved LAN address is kept as fallback for OEM builds where `adbd` binds only the Wi-Fi IP.
 */
internal fun pairingCandidateHosts(host: String): List<String> {
    val trimmed = host.trim()
    if (trimmed.isEmpty() || trimmed == kLoopbackHost || trimmed.equals("localhost", ignoreCase = true)) {
        return listOf(kLoopbackHost)
    }
    return listOf(kLoopbackHost, trimmed)
}
