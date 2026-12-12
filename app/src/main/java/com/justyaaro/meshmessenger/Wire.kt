package com.justyaaro.meshmessenger

import java.security.SecureRandom

/**
 * Application payloads carried inside packets. Format:
 *   0x01 + type char + fields separated by 0x1F.
 * Payloads without the 0x01 marker are legacy plain-text messages (v1/v2).
 * Unknown types are ignored by receivers, so newer features degrade
 * gracefully on older versions.
 */
object Wire {
    private const val MARK = "\u0001"
    private const val SEP = "\u001F"

    const val TYPE_MESSAGE = 'M'
    const val TYPE_ACK = 'A'       // delivered acknowledgement
    const val TYPE_READ = 'R'      // read receipt (up to uid)
    const val TYPE_EDIT = 'E'
    const val TYPE_DELETE = 'D'    // delete for everyone
    const val TYPE_REACTION = 'X'
    const val TYPE_TYPING = 'Y'
    const val TYPE_PROFILE = 'P'

    data class Parsed(val type: Char, val fields: List<String>)

    fun parse(payload: String): Parsed? {
        if (!payload.startsWith(MARK) || payload.length < 2) return null
        val type = payload[1]
        val rest = if (payload.length > 2) payload.substring(2) else ""
        return Parsed(type, if (rest.isEmpty()) emptyList() else rest.split(SEP))
    }

    private fun build(type: Char, vararg fields: String): String =
        MARK + type + fields.joinToString(SEP) { it.replace(SEP, " ") }

    /** Unique message id: sender + 24-bit packet id, e.g. "K7X29QPD:4839201". */
    fun newUid(senderId: String): Pair<String, Int> {
        val packetId = SecureRandom().nextInt(1 shl 24)
        return "$senderId:$packetId" to packetId
    }

    fun message(uid: String, replyToUid: String, replyToText: String, text: String): String =
        build(TYPE_MESSAGE, uid, replyToUid, replyToText.take(80), text)

    fun ack(uid: String): String = build(TYPE_ACK, uid)
    fun read(uid: String): String = build(TYPE_READ, uid)
    fun edit(uid: String, newText: String): String = build(TYPE_EDIT, uid, newText)
    fun delete(uid: String): String = build(TYPE_DELETE, uid)
    fun reaction(uid: String, emoji: String): String = build(TYPE_REACTION, uid, emoji)
    fun typing(): String = build(TYPE_TYPING)
    fun profile(name: String, about: String): String =
        build(TYPE_PROFILE, name.take(60), about.take(140))
}
