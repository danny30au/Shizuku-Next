package moe.shizuku.manager.adb

import java.nio.ByteBuffer
import java.nio.ByteOrder
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class AdbMessageTest {

    @Test
    fun `valid string message round-trips wire format with trailing nul`() {
        val msg = AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, "host::")
        assertTrue(msg.validate())
        msg.validateOrThrow()

        val wire = msg.toByteArray()
        assertEquals(AdbMessage.HEADER_LENGTH + "host::\u0000".toByteArray().size, wire.size)

        val buf = ByteBuffer.wrap(wire).order(ByteOrder.LITTLE_ENDIAN)
        assertEquals(AdbProtocol.A_CNXN, buf.int)
        assertEquals(AdbProtocol.A_VERSION, buf.int)
        assertEquals(AdbProtocol.A_MAXDATA, buf.int)
        val len = buf.int
        val crc = buf.int
        val magic = buf.int
        val payload = ByteArray(len)
        buf.get(payload)

        assertArrayEquals("host::\u0000".toByteArray(), payload)
        assertTrue(AdbMessage(AdbProtocol.A_CNXN, AdbProtocol.A_VERSION, AdbProtocol.A_MAXDATA, len, crc, magic, payload).validate())
    }

    @Test
    fun `valid empty and null payload messages pass validation`() {
        val nullMsg = AdbMessage(AdbProtocol.A_OKAY, 1, 2, null as ByteArray?)
        val emptyMsg = AdbMessage(AdbProtocol.A_OKAY, 1, 2, ByteArray(0))
        assertTrue(nullMsg.validate())
        assertTrue(emptyMsg.validate())
    }

    @Test
    fun `bad magic fails validation`() {
        val msg = AdbMessage(
            AdbProtocol.A_OPEN,
            1,
            0,
            0,
            0,
            AdbProtocol.A_OPEN,
            null
        )
        assertFalse(msg.validate())
    }

    @Test
    fun `negative data length fails validation`() {
        val magic = (AdbProtocol.A_WRTE.toLong() xor 0xFFFFFFFFL).toInt()
        val msg = AdbMessage(AdbProtocol.A_WRTE, 1, 2, -1, 0, magic, null)
        assertFalse(msg.validate())
    }

    @Test
    fun `data length mismatch fails validation even when length is zero`() {
        val magic = (AdbProtocol.A_WRTE.toLong() xor 0xFFFFFFFFL).toInt()
        val payload = byteArrayOf(1, 2, 3)
        assertFalse(AdbMessage(AdbProtocol.A_WRTE, 1, 2, 0, 0, magic, payload).validate())
        assertFalse(AdbMessage(AdbProtocol.A_WRTE, 1, 2, 3, 6, magic, null).validate())
        assertFalse(AdbMessage(AdbProtocol.A_WRTE, 1, 2, 2, 3, magic, payload).validate())
    }

    @Test
    fun `signed negative bytes are summed as unsigned in checksum`() {
        val payload = byteArrayOf(0xFF.toByte(), 0x80.toByte(), 0x01)
        val msg = AdbMessage(AdbProtocol.A_WRTE, 1, 2, payload)
        assertEquals(255 + 128 + 1, msg.data_crc32)
        assertTrue(msg.validate())
    }

    @Test(expected = IllegalArgumentException::class)
    fun `validateOrThrow throws on corrupted checksum`() {
        val magic = (AdbProtocol.A_WRTE.toLong() xor 0xFFFFFFFFL).toInt()
        val payload = byteArrayOf(10, 20)
        AdbMessage(AdbProtocol.A_WRTE, 1, 2, payload.size, 999, magic, payload).validateOrThrow()
    }
}
