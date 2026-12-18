package com.justyaaro.meshmessenger

import java.security.SecureRandom

/**
 * One BLE broadcast packet. Messages longer than a single advertisement are
 * split into numbered chunks ("fragments") and reassembled by the receiver.
 *
 * Binary layout (16-byte header, then payload):
 *   byte 0      magic 0x4D ('M') — also used as the scan-filter match
 *   byte 1      high nibble: protocol version (1), low nibble: TTL (hops left)
 *   bytes 2-4   message ID, 24-bit random, same for all chunks of a message
 *   bytes 5-9   sender ID, 8 chars x 5 bits packed into 5 bytes
 *   bytes 10-14 recipient ID, packed the same way
 *   byte 15     high nibble: chunk index, low nibble: chunk total - 1
 *   bytes 16+   UTF-8 payload fragment
 *
 * The header is kept tiny on purpose: a legacy BLE advertisement has room
 * for only ~24 bytes of manufacturer data, leaving 8 payload bytes per
 * packet on old phones. Extended advertising (most modern phones) allows
 * far larger payloads, so fragments are sized to what the phone supports.
 */
data class Packet(
    val ttl: Int,
    val messageId: Int,
    val senderId: String,
    val recipientId: String,
    val chunkIndex: Int,
    val chunkTotal: Int,
    val payload: ByteArray
) {
    fun encode(): ByteArray {
        val out = ByteArray(HEADER_SIZE + payload.size)
        out[0] = MAGIC
        out[1] = ((VERSION shl 4) or (ttl and 0x0F)).toByte()
        out[2] = (messageId shr 16).toByte()
        out[3] = (messageId shr 8).toByte()
        out[4] = messageId.toByte()
        packId(senderId, out, 5)
        packId(recipientId, out, 10)
        out[15] = ((chunkIndex shl 4) or (chunkTotal - 1)).toByte()
        payload.copyInto(out, HEADER_SIZE)
        return out
    }

    /** Same packet with one hop used up, for relaying. */
    fun relayed(): Packet = copy(ttl = ttl - 1)

    companion object {
        const val MAGIC: Byte = 0x4D
        const val VERSION = 1
        const val HEADER_SIZE = 16
        const val DEFAULT_TTL = 5
        const val MAX_CHUNKS = 16

        fun decode(bytes: ByteArray): Packet? {
            if (bytes.size < HEADER_SIZE) return null
            if (bytes[0] != MAGIC) return null
            val version = (bytes[1].toInt() shr 4) and 0x0F
            if (version != VERSION) return null
            val ttl = bytes[1].toInt() and 0x0F
            val messageId = ((bytes[2].toInt() and 0xFF) shl 16) or
                ((bytes[3].toInt() and 0xFF) shl 8) or
                (bytes[4].toInt() and 0xFF)
            val senderId = unpackId(bytes, 5) ?: return null
            val recipientId = unpackId(bytes, 10) ?: return null
            val chunkIndex = (bytes[15].toInt() shr 4) and 0x0F
            val chunkTotal = (bytes[15].toInt() and 0x0F) + 1
            if (chunkIndex >= chunkTotal) return null
            val payload = bytes.copyOfRange(HEADER_SIZE, bytes.size)
            return Packet(ttl, messageId, senderId, recipientId, chunkIndex, chunkTotal, payload)
        }

        /**
         * Splits [text] into chunk packets of at most [maxPayload] bytes each.
         * Returns null if the text needs more than [MAX_CHUNKS] chunks at
         * this payload size (caller should tell the user to shorten it).
         */
        fun fragment(
            senderId: String,
            recipientId: String,
            text: String,
            maxPayload: Int,
            fixedMessageId: Int? = null,
            ttl: Int = DEFAULT_TTL
        ): List<Packet>? {
            val data = text.toByteArray(Charsets.UTF_8)
            val total = maxOf(1, (data.size + maxPayload - 1) / maxPayload)
            if (total > MAX_CHUNKS) return null
            val messageId = fixedMessageId ?: SecureRandom().nextInt(1 shl 24)
            return (0 until total).map { index ->
                val start = index * maxPayload
                val end = minOf(start + maxPayload, data.size)
                Packet(
                    ttl = ttl.coerceIn(0, 15),
                    messageId = messageId,
                    senderId = senderId,
                    recipientId = recipientId,
                    chunkIndex = index,
                    chunkTotal = total,
                    payload = data.copyOfRange(start, end)
                )
            }
        }

        // 8 characters x 5 bits = 40 bits = 5 bytes, most-significant first.
        private fun packId(id: String, out: ByteArray, offset: Int) {
            var bits = 0L
            for (c in id) {
                val value = Identity.ALPHABET.indexOf(c).coerceAtLeast(0)
                bits = (bits shl 5) or value.toLong()
            }
            for (i in 0 until 5) {
                out[offset + i] = (bits shr (32 - i * 8)).toByte()
            }
        }

        private fun unpackId(bytes: ByteArray, offset: Int): String? {
            var bits = 0L
            for (i in 0 until 5) {
                bits = (bits shl 8) or (bytes[offset + i].toLong() and 0xFF)
            }
            val sb = StringBuilder()
            for (i in 0 until Identity.ID_LENGTH) {
                val shift = 35 - i * 5
                val value = ((bits shr shift) and 0x1F).toInt()
                sb.append(Identity.ALPHABET[value])
            }
            return sb.toString()
        }
    }
}
