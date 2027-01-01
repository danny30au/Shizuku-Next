package moe.shizuku.manager.adb

import android.util.Log
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_RSAPUBLICKEY
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_SIGNATURE
import moe.shizuku.manager.adb.AdbProtocol.ADB_AUTH_TOKEN
import moe.shizuku.manager.adb.AdbProtocol.A_AUTH
import moe.shizuku.manager.adb.AdbProtocol.A_CLSE
import moe.shizuku.manager.adb.AdbProtocol.A_CNXN
import moe.shizuku.manager.adb.AdbProtocol.A_MAXDATA
import moe.shizuku.manager.adb.AdbProtocol.A_OKAY
import moe.shizuku.manager.adb.AdbProtocol.A_OPEN
import moe.shizuku.manager.adb.AdbProtocol.A_STLS
import moe.shizuku.manager.adb.AdbProtocol.A_STLS_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_VERSION
import moe.shizuku.manager.adb.AdbProtocol.A_WRTE
import rikka.core.util.BuildUtils
import java.io.BufferedInputStream
import java.io.BufferedOutputStream
import java.io.Closeable
import java.io.DataInputStream
import java.io.DataOutputStream
import java.net.Socket
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.net.InetSocketAddress
import javax.net.ssl.SSLSocket

private const val TAG = "AdbClient"

private const val CONNECT_TIMEOUT_MS = 5_000

/** A peer that accepts and then says nothing must not hold the attempt forever. */
private const val READ_TIMEOUT_MS = 30_000

/** The largest data length the protocol can carry, so a bad header cannot ask for gigabytes. */
private const val MAX_DATA_LENGTH = 1024 * 1024

private val EMPTY_BYTES = ByteArray(0)
private const val INPUT_BUFFER_BYTES = 8 * 1024
private const val OUTPUT_BUFFER_BYTES = 8 * 1024

class AdbClient(private val host: String, private val port: Int, private val key: AdbKey) : Closeable {

    @Volatile
    private var socket: Socket? = null
    private var plainInputStream: DataInputStream? = null
    private var plainOutputStream: DataOutputStream? = null

    private var useTls = false

    /** Whether this connection upgraded to TLS, which is what the wireless port asks for. */
    internal val usesTls: Boolean get() = useTls

    @Volatile
    private var tlsSocket: SSLSocket? = null
    private var tlsInputStream: DataInputStream? = null
    private var tlsOutputStream: DataOutputStream? = null

    private val headerBuffer = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)
    private val writeHeaderBuffer = ByteBuffer.allocate(AdbMessage.HEADER_LENGTH).order(ByteOrder.LITTLE_ENDIAN)

    private val inputStream get() = (if (useTls) tlsInputStream else plainInputStream) ?: error("AdbClient not connected")
    private val outputStream get() = (if (useTls) tlsOutputStream else plainOutputStream) ?: error("AdbClient not connected")

    fun connect() {
        // Close any previous connection before opening a fresh socket so retries never leak FDs.
        close()
        // A retry starts from a plain socket. Left over from a failed TLS attempt, useTls and
        // the TLS streams would send the first command down the old, dead socket.
        useTls = false

        // Assigned to the field, not a local: close() has to reach the same socket, and a
        // connection that fails halfway must not leave it open.
        val plain = Socket()
        socket = plain
        try {
            doConnect(plain)
        } catch (e: Throwable) {
            close()
            throw e
        }
    }

    private fun doConnect(plain: Socket) {
        plain.connect(InetSocketAddress(host, port), CONNECT_TIMEOUT_MS)
        plain.soTimeout = READ_TIMEOUT_MS
        plain.tcpNoDelay = true
        plainInputStream = DataInputStream(plain.getInputStream())
        plainOutputStream = DataOutputStream(BufferedOutputStream(plain.getOutputStream(), OUTPUT_BUFFER_BYTES))

        write(A_CNXN, A_VERSION, A_MAXDATA, "host::")

        var message = read()
        if (message.command == A_STLS) {
            if (!BuildUtils.atLeast29) {
                error("Connect to adb with TLS is not supported before Android 9")
            }
            write(A_STLS, A_STLS_VERSION, 0)

            val sslContext = key.sslContext
            val tls = sslContext.socketFactory.createSocket(plain, host, port, true) as SSLSocket
            // Saved before the handshake, so close() can reach it when the handshake fails.
            tlsSocket = tls
            tls.soTimeout = READ_TIMEOUT_MS
            tls.startHandshake()
            Log.d(TAG, "Handshake succeeded.")

            tlsInputStream = DataInputStream(BufferedInputStream(tls.inputStream, INPUT_BUFFER_BYTES))
            tlsOutputStream = DataOutputStream(BufferedOutputStream(tls.outputStream, OUTPUT_BUFFER_BYTES))
            useTls = true

            message = read()
        } else if (message.command == A_AUTH) {
            // Only the auth type is worth asking about, because the command was answered by the
            // branch this sits in. The guard that was here asked about both, and joined them with
            // &&: the command half could never be true inside a branch that had just matched it,
            // so the whole test was dead and any A_AUTH reply was signed - including one whose
            // arg0 was not the token request at all.
            if (message.arg0 != ADB_AUTH_TOKEN) error("not A_AUTH ADB_AUTH_TOKEN")
            write(A_AUTH, ADB_AUTH_SIGNATURE, 0, key.sign(message.data))

            message = read()
            if (message.command != A_CNXN) {
                write(A_AUTH, ADB_AUTH_RSAPUBLICKEY, 0, key.adbPublicKey)
                message = read()
            }
        }

        if (message.command != A_CNXN) error("not A_CNXN")
        if (!useTls) {
            plainInputStream = DataInputStream(BufferedInputStream(plain.getInputStream(), INPUT_BUFFER_BYTES))
        }
    }

    fun command(cmd: String, listener: ((ByteArray) -> Unit)? = null) {
        val localId = 1
        write(A_OPEN, localId, 0, cmd)

        var message = read()
        when (message.command) {
            A_OKAY -> {
                while (true) {
                    message = read()
                    val remoteId = message.arg0
                    if (message.command == A_WRTE) {
                        if (message.data_length > 0) {
                            message.data?.let { listener?.invoke(it) }
                        }
                        write(A_OKAY, localId, remoteId)
                    } else if (message.command == A_CLSE) {
                        write(A_CLSE, localId, remoteId)
                        break
                    } else {
                        error("not A_WRTE or A_CLSE")
                    }
                }
            }
            A_CLSE -> {
                val remoteId = message.arg0
                write(A_CLSE, localId, remoteId)
            }
            else -> {
                error("not A_OKAY or A_CLSE")
            }
        }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: ByteArray? = null) {
        if (data == null) {
            writeHeader(command, arg0, arg1)
        } else {
            write(AdbMessage(command, arg0, arg1, data))
        }
    }

    private fun write(command: Int, arg0: Int, arg1: Int, data: String) = write(AdbMessage(command, arg0, arg1, data))

    private fun writeHeader(command: Int, arg0: Int, arg1: Int) {
        writeHeaderBuffer.clear()
        writeHeaderBuffer.putInt(command)
        writeHeaderBuffer.putInt(arg0)
        writeHeaderBuffer.putInt(arg1)
        writeHeaderBuffer.putInt(0)
        writeHeaderBuffer.putInt(0)
        writeHeaderBuffer.putInt(command xor -1)
        outputStream.write(writeHeaderBuffer.array(), 0, AdbMessage.HEADER_LENGTH)
        outputStream.flush()
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "write command=$command, arg0=$arg0, arg1=$arg1, data_length=0")
        }
    }

    private fun write(message: AdbMessage) {
        val data = message.data
        val dataSize = data?.size ?: 0
        writeHeaderBuffer.clear()
        writeHeaderBuffer.putInt(message.command)
        writeHeaderBuffer.putInt(message.arg0)
        writeHeaderBuffer.putInt(message.arg1)
        writeHeaderBuffer.putInt(message.data_length)
        writeHeaderBuffer.putInt(message.data_crc32)
        writeHeaderBuffer.putInt(message.magic)
        outputStream.write(writeHeaderBuffer.array(), 0, AdbMessage.HEADER_LENGTH)
        if (data != null && dataSize > 0) {
            outputStream.write(data, 0, dataSize)
        }
        outputStream.flush()
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "write ${message.toStringShort()}")
        }
    }

    private fun read(): AdbMessage {
        headerBuffer.clear()

        inputStream.readFully(headerBuffer.array(), 0, AdbMessage.HEADER_LENGTH)

        val command = headerBuffer.int
        val arg0 = headerBuffer.int
        val arg1 = headerBuffer.int
        val dataLength = headerBuffer.int
        val checksum = headerBuffer.int
        val magic = headerBuffer.int
        if (dataLength < 0 || dataLength > MAX_DATA_LENGTH) {
            error("message data length $dataLength is out of range")
        }
        val data: ByteArray? = if (dataLength > 0) {
            ByteArray(dataLength).also { inputStream.readFully(it, 0, dataLength) }
        } else {
            EMPTY_BYTES
        }
        val message = AdbMessage(command, arg0, arg1, dataLength, checksum, magic, data)
        message.validateOrThrow()
        if (Log.isLoggable(TAG, Log.DEBUG)) {
            Log.d(TAG, "read ${message.toStringShort()}")
        }
        return message
    }

    /** Closes only the underlying sockets to safely unblock a read on another thread. */
    internal fun closeSocket() {
        runCatching { tlsSocket?.close() }
        runCatching { socket?.close() }
    }

    override fun close() {
        runCatching { plainInputStream?.close() }
        plainInputStream = null
        runCatching { plainOutputStream?.close() }
        plainOutputStream = null
        runCatching { socket?.close() }
        socket = null

        // Not guarded by useTls: a socket created before a failed handshake never set the flag,
        // and it still has to be closed.
        runCatching { tlsInputStream?.close() }
        tlsInputStream = null
        runCatching { tlsOutputStream?.close() }
        tlsOutputStream = null
        runCatching { tlsSocket?.close() }
        tlsSocket = null
        useTls = false
    }
}