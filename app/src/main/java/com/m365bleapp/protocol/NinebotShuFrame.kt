package com.m365bleapp.protocol

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Classic Ninebot SHU register frames inside the encrypted 5A A5 envelope.
 * Unlike FrameCodec.P2 these frames have no extra BT_ID or plaintext CRC.
 * Experimental: no on-scooter G30 verification yet.
 */
internal object NinebotShuFrame {
    private const val FIXED_LENGTH = NinebotCryptoCipher.MIN_PLAINTEXT_LEN
    private const val TRAILER_LENGTH = 6
    const val MAX_WIRE_LENGTH = FIXED_LENGTH + TRAILER_LENGTH + 255
    private const val SOURCE = PlaintextRegisterSession.DEFAULT_SOURCE
    private const val READ: Byte = 0x01
    private const val READ_REPLY: Byte = 0x04

    // The ESC also has a register at 0x3B, but only the BMS reports health there.
    private fun device(register: Int): Byte =
        if (register == PlaintextTelemetryMapper.REG_HEALTH) PlaintextRegisterSession.ADDRESS_BMS
        else PlaintextRegisterSession.ADDRESS_ESC

    fun read(register: Int, count: Int): ByteArray {
        require(register in 0..255 && count in 1..255)
        return byteArrayOf(
            0x5A, 0xA5.toByte(), 1, SOURCE, device(register), READ,
            register.toByte(), count.toByte()
        )
    }

    fun encryptedLength(header: ByteArray): Int? {
        if (header.size < 3) return null
        require(header[0] == 0x5A.toByte() && header[1] == 0xA5.toByte())
        return FIXED_LENGTH + TRAILER_LENGTH + (header[2].toInt() and 255)
    }

    fun replyPayload(plain: ByteArray, register: Int): ByteArray? {
        if (plain.size < FIXED_LENGTH ||
            plain[0] != 0x5A.toByte() || plain[1] != 0xA5.toByte()) return null
        val length = plain[2].toInt() and 255
        if (plain.size != FIXED_LENGTH + length) return null
        if (plain[3] != device(register) || plain[4] != SOURCE) return null
        if (plain[5] != READ && plain[5] != READ_REPLY) return null
        if ((plain[6].toInt() and 255) != register) return null
        return plain.copyOfRange(FIXED_LENGTH, plain.size)
    }
}

/** One instance per BLE connection; do not call concurrently. */
internal class NinebotEncryptedReadSession(private val cipher: NinebotCryptoCipher) {
    fun buildRead(register: Int, count: Int): ByteArray =
        cipher.encrypt(NinebotShuFrame.read(register, count))

    fun accept(register: Int, ciphertext: ByteArray): ByteArray? {
        val expected = NinebotShuFrame.encryptedLength(ciphertext) ?: return null
        if (ciphertext.size != expected) return null
        return NinebotShuFrame.replyPayload(cipher.decrypt(ciphertext), register)
    }

    /** All fragments and late replies share the original request's timeout. */
    suspend fun awaitReply(
        register: Int,
        count: Int,
        uart: ReceiveChannel<ByteArray>,
        timeoutMs: Long,
    ): PlaintextTelemetryMapper.Update? = withTimeoutOrNull(timeoutMs) {
        val buffer = NinebotEncryptedFrameBuffer()
        for (chunk in uart) {
            ensureActive()
            val frame = try {
                buffer.push(chunk)
            } catch (_: IllegalArgumentException) {
                // A previous request's trailing fragment may arrive after its timeout.
                // The buffer resets on framing errors. Keep the same deadline.
                continue
            } ?: continue
            val payload = accept(register, frame) ?: continue
            if (payload.size != count) continue
            val update = PlaintextTelemetryMapper.decode(register, payload)
            if (update !is PlaintextTelemetryMapper.Update.Ignored) return@withTimeoutOrNull update
        }
        null
    }
}

/**
 * Reassemble one encrypted SHU frame from arbitrary BLE notification fragments.
 * Header bytes can arrive separately; a truncated or concatenated frame must
 * never be passed to the stateful decryptor.
 */
internal class NinebotEncryptedFrameBuffer {
    private var pending = ByteArray(0)

    fun push(chunk: ByteArray): ByteArray? {
        if (chunk.isEmpty()) return null
        if (chunk.size > NinebotShuFrame.MAX_WIRE_LENGTH - pending.size) {
            pending = ByteArray(0)
            throw IllegalArgumentException("Ninebot encrypted frame exceeds the wire length limit")
        }
        pending += chunk
        if (pending[0] != 0x5A.toByte() ||
            (pending.size >= 2 && pending[1] != 0xA5.toByte())) {
            pending = ByteArray(0)
            throw IllegalArgumentException("Invalid Ninebot SHU sync")
        }
        val expected = NinebotShuFrame.encryptedLength(pending) ?: return null
        if (pending.size > expected) {
            pending = ByteArray(0)
            throw IllegalArgumentException("Concatenated or overflowed Ninebot frame")
        }
        if (pending.size < expected) return null
        return pending.also { pending = ByteArray(0) }
    }
}
