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
    const val TYPE_ENCRYPTED = 'C' // AES-GCM ciphertext of an inner payload
    const val TYPE_GROUP = 'G'     // group payload (inner, group-key encrypted)
    const val TYPE_INVITE = 'I'    // group invite / membership sync
    const val TYPE_GROUP_UPDATE = 'U' // rename / add / remove / leave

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

    fun ack(uid: String, groupId: String = ""): String = build(TYPE_ACK, uid, groupId)
    fun read(uid: String): String = build(TYPE_READ, uid)
    fun edit(uid: String, newText: String): String = build(TYPE_EDIT, uid, newText)
    fun delete(uid: String): String = build(TYPE_DELETE, uid)
    fun reaction(uid: String, emoji: String): String = build(TYPE_REACTION, uid, emoji)
    fun typing(): String = build(TYPE_TYPING)
    fun profile(name: String, about: String, publicKeyB64: String = ""): String =
        build(TYPE_PROFILE, name.take(60), about.take(140), publicKeyB64)

    /** Encrypted envelope: inner payload is AES-GCM ciphertext, base64. */
    fun encrypted(cipherB64: String): String = build(TYPE_ENCRYPTED, cipherB64)

    /**
     * Group message envelope, addressed to the group ID. [inner] is the
     * group-key-encrypted inner wire payload (or empty when no key yet).
     * [senderName] rides outside so members can label bubbles even before
     * profile exchange; it is not secret.
     */
    fun group(groupId: String, senderName: String, innerCipherB64: String): String =
        build(TYPE_GROUP, groupId, senderName.take(60), innerCipherB64)

    /** Group invite: full membership + group key (sent pairwise-encrypted). */
    fun invite(
        groupId: String, name: String, creatorId: String,
        membersCsv: String, groupKeyB64: String
    ): String = build(TYPE_INVITE, groupId, name.take(60), creatorId, membersCsv, groupKeyB64)

    /**
     * Membership change. action: rename|add|remove|leave.
     * [groupKeyB64] carries the rotated key after a removal ("" otherwise).
     */
    fun groupUpdate(
        groupId: String, action: String, name: String,
        membersCsv: String, groupKeyB64: String
    ): String = build(TYPE_GROUP_UPDATE, groupId, action, name.take(60), membersCsv, groupKeyB64)
}
