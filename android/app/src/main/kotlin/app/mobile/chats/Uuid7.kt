package app.mobile.chats

import java.security.SecureRandom
import java.util.UUID

/**
 * A UUIDv7 (RFC 9562): 48 bits of Unix milliseconds, then random bits. The server takes only v7 as
 * a clientMsgId (`ClientMsgId` in packages/contracts/src/message.ts), and the time prefix keeps
 * ids of one sender roughly in sending order.
 */
object Uuid7 {
    private val random = SecureRandom()

    fun generate(nowMillis: Long): UUID {
        val bytes = ByteArray(16)
        random.nextBytes(bytes)
        for (i in 0 until 6) bytes[i] = (nowMillis ushr (8 * (5 - i))).toByte()
        bytes[6] = ((bytes[6].toInt() and 0x0F) or 0x70).toByte() // version 7
        bytes[8] = ((bytes[8].toInt() and 0x3F) or 0x80).toByte() // variant 10
        var most = 0L
        var least = 0L
        for (i in 0 until 8) most = (most shl 8) or (bytes[i].toLong() and 0xFF)
        for (i in 8 until 16) least = (least shl 8) or (bytes[i].toLong() and 0xFF)
        return UUID(most, least)
    }
}
