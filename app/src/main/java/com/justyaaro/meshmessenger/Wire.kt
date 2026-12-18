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
    const val TYPE_PROFILE_REQUEST = 'Q' // please send your profile/key/ephemeral
    const val TYPE_DISAPPEAR = 'T' // disappearing-message timer change (seconds)
    // Phase 3 (v6.2). Unknown types are ignored by older versions.
    const val TYPE_MEDIA_CHUNK = 'F' // one slice of a photo/voice note
    const val TYPE_LOCATION = 'L'
    const val TYPE_CONTACT_CARD = 'K'
    const val TYPE_POLL = 'O'
    const val TYPE_POLL_VOTE = 'V'
    const val TYPE_STICKER = 'S'
    const val TYPE_SOS = '!'
    const val TYPE_BROADCAST = 'B' // signed channel announcement wrapper

    /**
     * Special packet recipient IDs (8 chars from the ID alphabet, so
     * they pack into the packet header like any Mesh ID). Every phone
     * reassembles + relays these; older phones relay/carry them as
     * ordinary packets for someone else, which is exactly right.
     */
    const val SOS_RECIPIENT = "EMERGENC"
    const val CHANNEL_RECIPIENT = "CHANNELS"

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

    /**
     * [disappearSeconds] is the chat's disappearing timer (0 = off),
     * carried with every message so the receiver expires its copy even
     * if it missed the timer-change payload. Older versions ignore the
     * extra field (and therefore do not expire their copy).
     */
    fun message(
        uid: String, replyToUid: String, replyToText: String, text: String,
        disappearSeconds: Long = 0L
    ): String = build(
        TYPE_MESSAGE, uid, replyToUid, replyToText.take(80), text,
        disappearSeconds.toString()
    )

    /** Disappearing-timer change for a chat (seconds, 0 = off). */
    fun disappear(seconds: Long): String = build(TYPE_DISAPPEAR, seconds.toString())

    /** Ask a contact to (re)send their profile packet. No fields. */
    fun profileRequest(): String = build(TYPE_PROFILE_REQUEST)

    fun ack(uid: String, groupId: String = ""): String = build(TYPE_ACK, uid, groupId)
    fun read(uid: String): String = build(TYPE_READ, uid)
    fun edit(uid: String, newText: String): String = build(TYPE_EDIT, uid, newText)
    fun delete(uid: String): String = build(TYPE_DELETE, uid)
    fun reaction(uid: String, emoji: String): String = build(TYPE_REACTION, uid, emoji)
    fun typing(): String = build(TYPE_TYPING)
    /**
     * Profile packet. [ephemeralKeyB64]/[ephemeralEpoch] are the current
     * forward-secrecy ephemeral public key and its epoch id, and [caps]
     * advertises protocol capabilities (e.g. "r2,g2"), and
     * [appVersion] is the sender's app version for mesh version gossip
     * (Phase 5: "a nearby phone is newer — ask them to share the
     * APK", no internet update check). Extra fields older versions
     * simply ignore. Profile packets are
     * plaintext by design (they bootstrap key exchange), so name/about/
     * keys in them are visible to relay phones — see README.
     */
    fun profile(
        name: String, about: String, publicKeyB64: String = "",
        ephemeralKeyB64: String = "", ephemeralEpoch: String = "",
        caps: String = "", appVersion: String = ""
    ): String {
        val version = VersionGossip.sanitize(appVersion)
        // No version to gossip: keep the legacy 6-field form.
        return if (version.isBlank()) {
            build(
                TYPE_PROFILE, name.take(60), about.take(140), publicKeyB64,
                ephemeralKeyB64, ephemeralEpoch, caps
            )
        } else {
            build(
                TYPE_PROFILE, name.take(60), about.take(140), publicKeyB64,
                ephemeralKeyB64, ephemeralEpoch, caps, version
            )
        }
    }

    /** Legacy encrypted envelope: static pairwise key, ciphertext only. */
    fun encrypted(cipherB64: String): String = build(TYPE_ENCRYPTED, cipherB64)

    /**
     * Ratcheted encrypted envelope (v2): fields are cipher, "2", the
     * sender's ephemeral epoch, the recipient ephemeral epoch the
     * sender used, and the chain counter. Only sent to contacts whose
     * profile advertised an ephemeral key, so older versions never
     * receive a form they cannot decrypt.
     */
    fun encryptedV2(
        cipherB64: String, senderEpoch: String,
        recipientEpoch: String, counter: Long
    ): String = build(
        TYPE_ENCRYPTED, cipherB64, "2", senderEpoch, recipientEpoch,
        counter.toString()
    )

    /**
     * Group message envelope, addressed to the group ID. [inner] is the
     * group-key-encrypted inner wire payload (or empty when no key yet).
     * [senderName] rides outside so members can label bubbles even before
     * profile exchange; it is not secret.
     */
    /**
     * [counter] >= 0 marks a v2 group payload whose key was derived
     * per-message from the group key + sender + counter. Only used
     * when every member advertised group-v2 support; older receivers
     * would fail to decrypt a derived-key payload, so they keep
     * receiving the legacy form (no counter field).
     */
    fun group(
        groupId: String, senderName: String, innerCipherB64: String,
        counter: Long = -1L
    ): String = if (counter >= 0L) {
        build(TYPE_GROUP, groupId, senderName.take(60), innerCipherB64, counter.toString())
    } else {
        build(TYPE_GROUP, groupId, senderName.take(60), innerCipherB64)
    }

    /** Group invite: full membership + group key (sent pairwise-encrypted). */
    fun invite(
        groupId: String, name: String, creatorId: String,
        membersCsv: String, groupKeyB64: String
    ): String = build(TYPE_INVITE, groupId, name.take(60), creatorId, membersCsv, groupKeyB64)

    /**
     * Membership change. action: rename|add|remove|leave.
     * [groupKeyB64] carries the rotated key after a removal ("" otherwise).
     */
    /**
     * One slice of a photo/voice note. [kind] is "photo"/"voice",
     * [dataB64] is this slice of the whole file's base64, [previewB64]
     * (chunk 0 only, photos) is a tiny JPEG so the receiver can show
     * something while the rest arrives, [durationMs] is voice length,
     * [caption] rides on chunk 0. Slices reassemble by [uid]+index;
     * see MediaChunks for sizing. Each chunk is its own wire message
     * because one payload fragments into at most 16 advertisements.
     */
    fun mediaChunk(
        uid: String, kind: String, index: Int, total: Int,
        dataB64: String, previewB64: String = "", durationMs: Long = 0L,
        caption: String = "", disappearSeconds: Long = 0L
    ): String = build(
        TYPE_MEDIA_CHUNK, uid, kind, index.toString(), total.toString(),
        dataB64, previewB64, durationMs.toString(), caption.take(200),
        disappearSeconds.toString()
    )

    fun location(
        uid: String, latitude: Double, longitude: Double, label: String,
        disappearSeconds: Long = 0L
    ): String = build(
        TYPE_LOCATION, uid, latitude.toString(), longitude.toString(),
        label.take(80), disappearSeconds.toString()
    )

    /** Contact card: tap to add. [pubKeyB64] may be "" if unknown. */
    fun contactCard(
        uid: String, name: String, meshId: String, pubKeyB64: String,
        disappearSeconds: Long = 0L
    ): String = build(
        TYPE_CONTACT_CARD, uid, name.take(60), meshId, pubKeyB64,
        disappearSeconds.toString()
    )

    fun poll(
        uid: String, question: String, options: List<String>,
        disappearSeconds: Long = 0L
    ): String = build(
        TYPE_POLL, uid, disappearSeconds.toString(),
        question.take(200), *options.map { it.take(60) }.toTypedArray()
    )

    fun pollVote(pollUid: String, optionIndex: Int): String =
        build(TYPE_POLL_VOTE, pollUid, optionIndex.toString())

    fun sticker(uid: String, emoji: String, disappearSeconds: Long = 0L): String =
        build(TYPE_STICKER, uid, emoji.take(16), disappearSeconds.toString())

    /**
     * SOS/emergency. Sent pairwise (encrypted where possible) to every
     * contact AND as a plaintext broadcast to [SOS_RECIPIENT] so any
     * nearby mesh phone hears it. Latitude/longitude are "" when the
     * sender has no location permission/fix.
     */
    fun sos(
        uid: String, text: String, latitude: String, longitude: String,
        label: String
    ): String = build(
        TYPE_SOS, uid, text.take(300), latitude, longitude, label.take(80)
    )

    /**
     * Signed channel announcement wrapper, addressed to
     * [CHANNEL_RECIPIENT]. [innerB64] is base64 of an inner wire
     * payload (message/media chunk/location/sticker) so field
     * separators inside it survive; [signatureB64] signs
     * ChannelSigning.signedData(channelId, innerB64) with the channel
     * owner's signing key ([signPubB64], pinned on first sight).
     */
    fun broadcast(
        channelId: String, channelName: String, innerB64: String,
        signPubB64: String, signatureB64: String
    ): String = build(
        TYPE_BROADCAST, channelId, channelName.take(60), innerB64,
        signPubB64, signatureB64
    )

    fun groupUpdate(
        groupId: String, action: String, name: String,
        membersCsv: String, groupKeyB64: String
    ): String = build(TYPE_GROUP_UPDATE, groupId, action, name.take(60), membersCsv, groupKeyB64)
}
