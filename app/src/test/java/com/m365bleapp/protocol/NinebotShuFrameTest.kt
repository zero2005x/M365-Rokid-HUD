package com.m365bleapp.protocol

import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** Pure JVM protocol tests: they do not imply a real G30 handshake succeeded. */
class NinebotShuFrameTest {
    private fun cipher() = NinebotCryptoCipher.afterHandshake(
        "NBScooter2020".toByteArray(Charsets.US_ASCII), ByteArray(16) { it.toByte() }
    )

    @Test fun `late speed reply does not consume the next temperature poll`() = runBlocking {
        val session = NinebotEncryptedReadSession(cipher())
        val peer = cipher()
        val uart = Channel<ByteArray>(4)
        peer.decrypt(session.buildRead(0xB5, 2))
        val late = peer.encrypt(byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x20, 0x3E, 1, 0xB5.toByte(), 60, 0))
        assertNull(session.awaitReply(0xB5, 2, uart, 25))

        peer.decrypt(session.buildRead(0x3E, 2))
        val current = peer.encrypt(byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x20, 0x3E, 4, 0x3E, 0xF5.toByte(), 0))
        uart.send(late)
        uart.send(current.copyOfRange(0, 1))
        uart.send(current.copyOfRange(1, current.size))
        assertEquals(PlaintextTelemetryMapper.Update.Temperature(24.5), session.awaitReply(0x3E, 2, uart, 1000))
    }

    @Test fun `health reads address the internal BMS and never interpret ESC mileage as health`() {
        assertArrayEquals(
            byteArrayOf(0x5A, 0xA5.toByte(), 1, 0x3E, 0x22, 1, 0x3B, 1),
            NinebotShuFrame.read(0x3B, 1)
        )
        val reply = byteArrayOf(0x5A, 0xA5.toByte(), 1, 0x22, 0x3E, 1, 0x3B, 93)
        assertArrayEquals(byteArrayOf(93), NinebotShuFrame.replyPayload(reply, 0x3B))
        reply[3] = 0x20
        assertNull(NinebotShuFrame.replyPayload(reply, 0x3B))
    }

    @Test fun `health poll skips wrong payload width and accepts a BMS read reply`() = runBlocking {
        val session = NinebotEncryptedReadSession(cipher())
        val peer = cipher()
        peer.decrypt(session.buildRead(0x3B, 1))
        val uart = Channel<ByteArray>(2)
        uart.send(peer.encrypt(byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x22, 0x3E, 4, 0x3B, 50, 0)))
        uart.send(peer.encrypt(byteArrayOf(0x5A, 0xA5.toByte(), 1, 0x22, 0x3E, 4, 0x3B, 95)))
        assertEquals(PlaintextTelemetryMapper.Update.Health(95), session.awaitReply(0x3B, 1, uart, 1000))
    }

    @Test fun `an incomplete reply on a closed channel produces no update`() = runBlocking {
        val session = NinebotEncryptedReadSession(cipher())
        val uart = Channel<ByteArray>(1)
        uart.send(byteArrayOf(0x5A))
        uart.close()
        assertNull(session.awaitReply(0xB5, 2, uart, 1000))
    }

    @Test fun `a stray fragment from a timed out request cannot abort a valid reply`() = runBlocking {
        val session = NinebotEncryptedReadSession(cipher())
        val uart = Channel<ByteArray>(2)
        uart.send(byteArrayOf(0, 0))
        uart.send(cipher().encrypt(byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x20, 0x3E, 4, 0xB5.toByte(), 85, 0)))
        assertEquals(PlaintextTelemetryMapper.Update.Speed(8.5), session.awaitReply(0xB5, 2, uart, 1000))
    }

    @Test fun `read builder matches classic G30 SHU layout`() {
        assertArrayEquals(
            byteArrayOf(0x5A, 0xA5.toByte(), 1, 0x3E, 0x20, 1, 0xB5.toByte(), 2),
            NinebotShuFrame.read(0xB5, 2)
        )
    }

    @Test fun `read builder rejects register and count outside the wire ranges`() {
        for (register in listOf(-1, 256)) {
            assertThrows(IllegalArgumentException::class.java) { NinebotShuFrame.read(register, 1) }
        }
        for (count in listOf(0, 256)) {
            assertThrows(IllegalArgumentException::class.java) { NinebotShuFrame.read(0xB5, count) }
        }
    }

    @Test fun `encrypted length includes the 6 byte trailer`() {
        assertEquals(14, NinebotShuFrame.encryptedLength(NinebotShuFrame.read(0xB5, 2)))
        assertNull(NinebotShuFrame.encryptedLength(byteArrayOf(0x5A, 0xA5.toByte())))
        assertEquals(268, NinebotShuFrame.encryptedLength(byteArrayOf(0x5A, 0xA5.toByte(), -1)))
        assertThrows(IllegalArgumentException::class.java) { NinebotShuFrame.encryptedLength(ByteArray(3)) }
        assertThrows(IllegalArgumentException::class.java) {
            NinebotShuFrame.encryptedLength(byteArrayOf(0x5A, 0, 1))
        }
    }

    @Test fun `accept only complete matching ESC register responses`() {
        val full = byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x20, 0x3E, 1,
            0xB5.toByte(), 0x10, 0x27)
        assertArrayEquals(byteArrayOf(0x10, 0x27), NinebotShuFrame.replyPayload(full, 0xB5))
        assertNull(NinebotShuFrame.replyPayload(full, 0xB0))
        assertNull(NinebotShuFrame.replyPayload(full.copyOfRange(0, 8), 0xB5))
        assertNull(NinebotShuFrame.replyPayload(full.copyOf().also { it[3] = 0x3E }, 0xB5))
        assertNull(NinebotShuFrame.replyPayload(full.copyOf().also { it[4] = 0x22 }, 0xB5))
        assertNull(NinebotShuFrame.replyPayload(full.copyOf().also { it[0] = 0 }, 0xB5))
        assertNull(NinebotShuFrame.replyPayload(full.copyOf().also { it[1] = 0 }, 0xB5))
        assertNull(NinebotShuFrame.replyPayload(full.copyOf(6), 0xB5))
    }

    @Test fun `accept read response 04 but reject unrelated commands`() {
        val reply = byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x20, 0x3E, 4, 0x1B, 12, 0)
        assertArrayEquals(byteArrayOf(12, 0), NinebotShuFrame.replyPayload(reply, 0x1B))
        reply[5] = 2
        assertNull(NinebotShuFrame.replyPayload(reply, 0x1B))
    }

    @Test fun `BLE fragments may split the two sync bytes and payload`() {
        val reply = byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x20, 0x3E, 1,
            0xB5.toByte(), 0x10, 0x27) + ByteArray(6)
        val buffer = NinebotEncryptedFrameBuffer()
        assertNull(buffer.push(reply.copyOfRange(0, 1)))
        assertNull(buffer.push(reply.copyOfRange(1, 2)))
        assertNull(buffer.push(reply.copyOfRange(2, 7)))
        assertArrayEquals(reply, buffer.push(reply.copyOfRange(7, reply.size)))
    }

    @Test fun `session rejects incomplete or combined ciphertext without consuming the first frame`() {
        val receiver = cipher()
        val session = NinebotEncryptedReadSession(receiver)
        val wire = cipher().encrypt(byteArrayOf(0x5A, 0xA5.toByte(), 2, 0x20, 0x3E, 1, 0x1B, 42, 0))
        assertNull(session.accept(0x1B, wire.copyOf(2)))
        assertNull(session.accept(0x1B, wire.copyOf(wire.size - 1)))
        assertNull(session.accept(0x1B, wire + wire))
        assertTrue(receiver.isFirstFrame)
        assertArrayEquals(byteArrayOf(42, 0), session.accept(0x1B, wire))
    }

    @Test fun `buffer recovers from bad sync and oversize notifications`() {
        val buffer = NinebotEncryptedFrameBuffer()
        assertNull(buffer.push(byteArrayOf()))
        assertThrows(IllegalArgumentException::class.java) { buffer.push(byteArrayOf(1)) }
        assertNull(buffer.push(byteArrayOf(0x5A)))
        assertThrows(IllegalArgumentException::class.java) { buffer.push(byteArrayOf(0)) }
        assertThrows(IllegalArgumentException::class.java) { buffer.push(ByteArray(269)) }
        val full = byteArrayOf(0x5A, 0xA5.toByte(), -1) + ByteArray(265)
        assertArrayEquals(full, buffer.push(full))
    }

    @Test fun `overflow cannot be sent to the decryptor`() {
        val buffer = NinebotEncryptedFrameBuffer()
        val header = byteArrayOf(0x5A, 0xA5.toByte(), 1)
        assertNull(buffer.push(header))
        assertThrows(IllegalArgumentException::class.java) {
            buffer.push(ByteArray(100))
        }
    }

    @Test fun `session encrypts a one-byte read request`() {
        val cipher = cipher()
        val session = NinebotEncryptedReadSession(cipher)
        val request = session.buildRead(0xB5, 2)
        assertEquals(14, request.size)
        assertEquals(0x5A, request[0].toInt() and 255)
        assertEquals(0xA5, request[1].toInt() and 255)
        assertEquals(1, request[2].toInt())
        assertTrue(cipher.currentMsgIt > 0)
    }
}
