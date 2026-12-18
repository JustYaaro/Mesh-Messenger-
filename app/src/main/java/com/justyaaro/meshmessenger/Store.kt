package com.justyaaro.meshmessenger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Contact(
    val id: String,
    val name: String,
    val about: String = "",
    val profileName: String = "",
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val muted: Boolean = false,
    val blocked: Boolean = false,
    /** Base64 X.509 EC public key, once exchanged via profile or QR. */
    val pubKey: String = "",
    /** User-visible security notice (e.g. key changed), "" when none. */
    val securityNotice: String = "",
    /** Forward-secrecy ephemeral public key + epoch from their profile. */
    val ephPub: String = "",
    val ephEpoch: String = "",
    /** Protocol capabilities from their profile, e.g. "r2,g2". */
    val caps: String = "",
    /** User compared the safety number and marked this contact verified. */
    val verified: Boolean = false,
    /** Disappearing-message timer for this chat, seconds; 0 = off. */
    val disappearSeconds: Long = 0L,
    /** Custom chat folder name; "" = no folder (Phase 3). */
    val folder: String = "",
    /** Their app version from profile gossip (Phase 5); "" = unknown. */
    val appVersion: String = ""
) {
    /** Name the user saved wins; otherwise the name they shared via profile. */
    fun displayName(): String =
        if (name.isNotBlank() && name != Identity.format(id)) name
        else profileName.ifBlank { name.ifBlank { Identity.format(id) } }
}

object MsgStatus {
    const val WAITING = 0   // queued, not yet on air / no ack yet after retry window start
    const val SENT = 1      // broadcast on air
    const val DELIVERED = 2 // recipient ack received
    const val READ = 3      // read receipt received
}

data class ChatMessage(
    val uid: String,
    val text: String,
    val timestamp: Long,
    val outgoing: Boolean,
    val status: Int = MsgStatus.SENT,
    val edited: Boolean = false,
    val deleted: Boolean = false,
    val reactionMine: String = "",
    val reactionTheirs: String = "",
    val replyToUid: String = "",
    val replyToText: String = "",
    /** Full wire payload for outgoing messages, so retries resend identically. */
    val payload: String = "",
    /** Group chats: who sent this (Mesh ID + display name at send time). */
    val senderId: String = "",
    val senderName: String = "",
    /** Group chats: member IDs that acked delivery of this message. */
    val ackedBy: List<String> = emptyList(),
    /** Relays the delivery ack crossed; -1 = unknown, 0 = direct. */
    val relayHops: Int = -1,
    /** Disappearing messages: absolute expiry time; 0 = never. */
    val expiresAt: Long = 0L,
    /** Phase 3 kind: see MsgKind. Old records load as "text". */
    val kind: String = MsgKind.TEXT,
    /** Photo/voice payload, base64 of the whole compressed file. */
    val mediaB64: String = "",
    /**
     * Kind-specific structured data as a JSON string: location
     * {lat,lng,label}, contact {name,id,pub}, poll
     * {question,options,votes}, voice {durationMs}, media still
     * receiving {receiving,total,preview}, SOS {lat,lng,label}.
     */
    val extra: String = "",
    val starred: Boolean = false,
    /** Scheduled send time; 0 = send immediately / already sent. */
    val scheduledAt: Long = 0L
)

/** A group chat. Messages live under the "G:<id>" key in the messages map. */
data class Group(
    val id: String,
    val name: String,
    val creatorId: String,
    val members: List<String>,
    /** Base64 256-bit group key; "" while waiting for the invite key. */
    val keyB64: String = "",
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val muted: Boolean = false,
    val left: Boolean = false,
    /** Disappearing-message timer for this group, seconds; 0 = off. */
    val disappearSeconds: Long = 0L,
    val folder: String = ""
) {
    fun chatKey(): String = "G:$id"
}

/**
 * A broadcast channel (Phase 3): one owner posts signed announcements
 * to the whole mesh; everyone else reads. Messages live under the
 * "C:<id>" key. [ownerPub] is the owner's signing public key, pinned
 * on first sight — announcements signed by another key are dropped.
 */
data class Channel(
    val id: String,
    val name: String,
    val ownerId: String,
    val ownerPub: String = "",
    val mine: Boolean = false,
    val subscribed: Boolean = false,
    val pinned: Boolean = false,
    val archived: Boolean = false,
    val muted: Boolean = false,
    val folder: String = ""
) {
    fun chatKey(): String = "C:$id"
}

/** One in-progress photo/voice reassembly (persisted, vault-encrypted). */
data class MediaPartial(
    val key: String,
    val chatKey: String,
    val senderId: String,
    val senderName: String,
    val uid: String,
    val kind: String,
    val total: Int,
    val slices: Map<Int, String>,
    val previewB64: String = "",
    val durationMs: Long = 0L,
    val caption: String = "",
    val disappearSeconds: Long = 0L,
    val updatedAt: Long = 0L
)

/**
 * Local-only storage for contacts and messages, as JSON in
 * SharedPreferences, vault-encrypted at rest (see LocalVault):
 * legacy plaintext JSON is read as-is and rewritten encrypted on the
 * next write / migration sweep, so existing installs keep their ID,
 * contacts, messages and group keys. Everything lives on the phone,
 * nothing is uploaded anywhere. Old records load with defaults.
 */
object Store {

    private const val PREFS = "mesh_store"
    private const val KEY_CONTACTS = "contacts"
    private const val KEY_MESSAGES = "messages"
    private const val KEY_UNREAD = "unread"
    private const val KEY_HEARD = "heard"
    private const val KEY_GROUPS = "groups"
    private const val KEY_PENDING_INVITES = "pending_invites"
    private const val KEY_DRAFTS = "drafts"
    private const val KEY_CHANNELS = "channels"
    private const val KEY_MEDIA_PARTIALS = "media_partials"
    private const val KEY_CHAT_THEMES = "chat_themes"

    private val ALL_KEYS = listOf(
        KEY_CONTACTS, KEY_MESSAGES, KEY_UNREAD, KEY_HEARD,
        KEY_GROUPS, KEY_PENDING_INVITES, KEY_DRAFTS, KEY_CHANNELS,
        KEY_MEDIA_PARTIALS, KEY_CHAT_THEMES
    )

    /** Keys included in an encrypted backup (see Backup). */
    val BACKUP_KEYS = listOf(
        KEY_CONTACTS, KEY_MESSAGES, KEY_UNREAD, KEY_HEARD,
        KEY_GROUPS, KEY_PENDING_INVITES, KEY_DRAFTS, KEY_CHANNELS,
        KEY_CHAT_THEMES
    )

    /** Decrypted raw JSON for one store key (backup export). */
    fun rawValue(context: Context, key: String): String =
        read(context, key, if (key == KEY_CONTACTS || key == KEY_GROUPS ||
            key == KEY_CHANNELS) "[]" else "{}")

    /** Restores one store key from a backup (vault-encrypted on write). */
    fun restoreRawValue(context: Context, key: String, value: String) {
        if (key in BACKUP_KEYS) write(context, key, value)
    }

    private fun read(context: Context, key: String, default: String): String {
        val raw = LocalVault.getString(prefs(context), PREFS, key, default)
            ?: return default
        // Corruption recovery (Phase 5): if the stored JSON no longer
        // parses (torn write, storage damage), fall back to the
        // previous committed copy instead of returning garbage that
        // callers would treat as empty and then overwrite.
        val trimmed = raw.trimStart()
        if (trimmed.startsWith("[") || trimmed.startsWith("{")) {
            val parses = try {
                if (trimmed.startsWith("[")) JSONArray(raw)
                else JSONObject(raw)
                true
            } catch (e: Exception) {
                false
            }
            if (!parses) {
                val previous = LocalVault.getPreviousString(
                    prefs(context), PREFS, key
                )
                if (previous != null) return previous
            }
        }
        return raw
    }

    /**
     * Crash-safe write (Phase 5): commit() flushes to disk before
     * returning instead of apply()'s async write, so a crash or kill
     * right after sending/storing cannot silently lose the record.
     * LocalVault also keeps the previous value for recovery above.
     * Writes are whole-JSON and infrequent enough for this to be
     * cheap insurance.
     */
    private fun write(context: Context, key: String, value: String) {
        LocalVault.putString(prefs(context), PREFS, key, value, commit = true)
    }

    /**
     * Startup recovery check: forces a read of the core keys so a
     * corrupt value is recovered from its previous copy (see [read])
     * before anything overwrites it. Returns how many keys needed
     * recovery. Never throws.
     */
    fun verifyAndRecover(context: Context): Int {
        var recovered = 0
        for (key in ALL_KEYS) {
            try {
                val raw = LocalVault.getString(
                    prefs(context), PREFS, key, null
                ) ?: continue
                val trimmed = raw.trimStart()
                if (!trimmed.startsWith("[") && !trimmed.startsWith("{")) {
                    continue
                }
                val parses = try {
                    if (trimmed.startsWith("[")) JSONArray(raw)
                    else JSONObject(raw)
                    true
                } catch (e: Exception) {
                    false
                }
                if (!parses &&
                    LocalVault.getPreviousString(prefs(context), PREFS, key)
                        != null
                ) {
                    recovered++
                }
            } catch (e: Exception) {
                // Recovery must never stop the mesh from starting.
            }
        }
        return recovered
    }

    /** Proactive plaintext -> vault-encrypted migration sweep. */
    fun migrateEncryption(context: Context) {
        LocalVault.migrate(context, PREFS, ALL_KEYS)
        LocalVault.migrate(
            context, "mesh_identity", listOf("my_id", "my_name", "my_about")
        )
        LocalVault.migrate(context, "mesh_carry", listOf("entries"))
    }

    // ------------------------------------------------------------- contacts

    @Synchronized
    fun contacts(context: Context): List<Contact> {
        val raw = read(context, KEY_CONTACTS, "[]")
        val array = try {
            JSONArray(raw)
        } catch (e: Exception) {
            return emptyList()
        }
        val result = mutableListOf<Contact>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val id = obj.getString("id")
            result.add(
                Contact(
                    id = id,
                    name = obj.optString("name", Identity.format(id)),
                    about = obj.optString("about", ""),
                    profileName = obj.optString("profileName", ""),
                    pinned = obj.optBoolean("pinned", false),
                    archived = obj.optBoolean("archived", false),
                    muted = obj.optBoolean("muted", false),
                    blocked = obj.optBoolean("blocked", false),
                    pubKey = obj.optString("pubKey", ""),
                    securityNotice = obj.optString("securityNotice", ""),
                    ephPub = obj.optString("ephPub", ""),
                    ephEpoch = obj.optString("ephEpoch", ""),
                    caps = obj.optString("caps", ""),
                    verified = obj.optBoolean("verified", false),
                    disappearSeconds = obj.optLong("disappearSeconds", 0L),
                    folder = obj.optString("folder", ""),
                    appVersion = VersionGossip.sanitize(
                        obj.optString("appVersion", "")
                    )
                )
            )
        }
        return result
    }

    @Synchronized
    fun contact(context: Context, id: String): Contact? =
        contacts(context).firstOrNull { it.id == id }

    /** Adds or renames a contact, preserving flags/profile data. */
    @Synchronized
    fun upsertContact(context: Context, id: String, name: String) {
        val list = contacts(context).toMutableList()
        val existing = list.indexOfFirst { it.id == id }
        if (existing >= 0) {
            list[existing] = list[existing].copy(
                name = name.ifBlank { Identity.format(id) }
            )
        } else {
            list.add(Contact(id, name.ifBlank { Identity.format(id) }))
        }
        saveContacts(context, list)
    }

    @Synchronized
    fun ensureContact(context: Context, id: String) {
        if (contacts(context).none { it.id == id }) {
            upsertContact(context, id, Identity.format(id))
        }
    }

    @Synchronized
    fun updateContact(context: Context, id: String, change: (Contact) -> Contact) {
        val list = contacts(context).toMutableList()
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return
        list[index] = change(list[index])
        saveContacts(context, list)
    }

    /**
     * Profile shared by the contact themselves (display name + about +
     * public key + forward-secrecy ephemeral + capabilities). Returns
     * true when this gave us something NEW (first/changed key, or a
     * new ephemeral epoch) so callers can reply with our profile and
     * flush queued group invites. A changed long-term key sets a
     * user-visible security notice and clears the verified flag until
     * the user acknowledges / re-verifies; an ephemeral rotation alone
     * is routine and raises no warning.
     */
    @Synchronized
    fun applyProfile(
        context: Context, id: String, profileName: String,
        about: String, pubKey: String = "",
        ephPub: String = "", ephEpoch: String = "", caps: String = "",
        appVersion: String = ""
    ): Boolean {
        ensureContact(context, id)
        val existing = contact(context, id)
        val before = existing?.pubKey ?: ""
        val keyChanged = pubKey.isNotBlank() && before.isNotBlank() && before != pubKey
        val ephChanged = ephEpoch.isNotBlank() && existing?.ephEpoch != ephEpoch
        updateContact(context, id) {
            it.copy(
                profileName = profileName.take(60),
                about = about.take(140),
                pubKey = if (pubKey.isNotBlank()) pubKey else it.pubKey,
                // Marker only; UI shows the localized notice text.
                securityNotice = if (keyChanged) "key_changed" else it.securityNotice,
                // A new long-term key without a fresh ephemeral (e.g.
                // QR add) invalidates the old identity's ephemeral.
                ephPub = when {
                    ephPub.isNotBlank() -> ephPub
                    keyChanged -> ""
                    else -> it.ephPub
                },
                ephEpoch = when {
                    ephEpoch.isNotBlank() -> ephEpoch
                    keyChanged -> ""
                    else -> it.ephEpoch
                },
                caps = if (caps.isNotBlank()) caps else it.caps,
                appVersion = VersionGossip.sanitize(appVersion)
                    .ifBlank { it.appVersion },
                verified = if (keyChanged) false else it.verified
            )
        }
        return (pubKey.isNotBlank() && before != pubKey) || ephChanged
    }

    @Synchronized
    fun setVerified(context: Context, id: String, verified: Boolean) {
        updateContact(context, id) { it.copy(verified = verified) }
    }

    /** Per-chat disappearing timer; [chatKey] is a contact ID or "G:<id>". */
    @Synchronized
    fun setDisappearTimer(context: Context, chatKey: String, seconds: Long) {
        if (chatKey.startsWith("G:")) {
            updateGroup(context, chatKey.removePrefix("G:")) {
                it.copy(disappearSeconds = seconds)
            }
        } else {
            updateContact(context, chatKey) { it.copy(disappearSeconds = seconds) }
        }
    }

    fun disappearTimer(context: Context, chatKey: String): Long =
        if (chatKey.startsWith("G:")) {
            group(context, chatKey.removePrefix("G:"))?.disappearSeconds ?: 0L
        } else {
            contact(context, chatKey)?.disappearSeconds ?: 0L
        }

    @Synchronized
    fun clearSecurityNotice(context: Context, id: String) {
        updateContact(context, id) { it.copy(securityNotice = "") }
    }

    @Synchronized
    fun deleteContact(context: Context, id: String) {
        saveContacts(context, contacts(context).filter { it.id != id })
        clearHistory(context, id)
        clearUnread(context, id)
    }

    private fun saveContacts(context: Context, list: List<Contact>) {
        val array = JSONArray()
        for (c in list) {
            array.put(
                JSONObject()
                    .put("id", c.id).put("name", c.name)
                    .put("about", c.about).put("profileName", c.profileName)
                    .put("pinned", c.pinned).put("archived", c.archived)
                    .put("muted", c.muted).put("blocked", c.blocked)
                    .put("pubKey", c.pubKey).put("securityNotice", c.securityNotice)
                    .put("ephPub", c.ephPub).put("ephEpoch", c.ephEpoch)
                    .put("caps", c.caps).put("verified", c.verified)
                    .put("disappearSeconds", c.disappearSeconds)
                    .put("folder", c.folder)
                    .put("appVersion", c.appVersion)
            )
        }
        write(context, KEY_CONTACTS, array.toString())
    }

    // ------------------------------------------------------------- messages

    @Synchronized
    fun messages(context: Context, contactId: String): List<ChatMessage> {
        val all = try {
            JSONObject(read(context, KEY_MESSAGES, "{}"))
        } catch (e: Exception) {
            return emptyList()
        }
        val array = all.optJSONArray(contactId) ?: return emptyList()
        val result = mutableListOf<ChatMessage>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val ts = obj.getLong("ts")
            result.add(
                ChatMessage(
                    uid = obj.optString("uid", "legacy-$ts-$i"),
                    text = obj.optString("text", ""),
                    timestamp = ts,
                    outgoing = obj.optBoolean("out", false),
                    status = obj.optInt("status", MsgStatus.SENT),
                    edited = obj.optBoolean("edited", false),
                    deleted = obj.optBoolean("deleted", false),
                    reactionMine = obj.optString("rMine", ""),
                    reactionTheirs = obj.optString("rTheirs", ""),
                    replyToUid = obj.optString("replyUid", ""),
                    replyToText = obj.optString("replyText", ""),
                    payload = obj.optString("payload", ""),
                    senderId = obj.optString("senderId", ""),
                    senderName = obj.optString("senderName", ""),
                    ackedBy = obj.optString("ackedBy", "")
                        .split(",").filter { it.isNotBlank() },
                    relayHops = obj.optInt("relayHops", -1),
                    expiresAt = obj.optLong("expiresAt", 0L),
                    kind = obj.optString("kind", MsgKind.TEXT)
                        .ifBlank { MsgKind.TEXT },
                    mediaB64 = obj.optString("mediaB64", ""),
                    extra = obj.optString("extra", ""),
                    starred = obj.optBoolean("starred", false),
                    scheduledAt = obj.optLong("scheduledAt", 0L)
                )
            )
        }
        return result
    }

    private fun messageJson(m: ChatMessage): JSONObject = JSONObject()
        .put("uid", m.uid).put("text", m.text).put("ts", m.timestamp)
        .put("out", m.outgoing).put("status", m.status)
        .put("edited", m.edited).put("deleted", m.deleted)
        .put("rMine", m.reactionMine).put("rTheirs", m.reactionTheirs)
        .put("replyUid", m.replyToUid).put("replyText", m.replyToText)
        .put("payload", m.payload)
        .put("senderId", m.senderId).put("senderName", m.senderName)
        .put("ackedBy", m.ackedBy.joinToString(","))
        .put("relayHops", m.relayHops)
        .put("expiresAt", m.expiresAt)
        .put("kind", m.kind).put("mediaB64", m.mediaB64)
        .put("extra", m.extra).put("starred", m.starred)
        .put("scheduledAt", m.scheduledAt)

    @Synchronized
    fun saveMessages(context: Context, contactId: String, list: List<ChatMessage>) {
        val all = JSONObject(read(context, KEY_MESSAGES, "{}"))
        val array = JSONArray()
        list.forEach { array.put(messageJson(it)) }
        all.put(contactId, array)
        write(context, KEY_MESSAGES, all.toString())
    }

    /** Adds a message; returns false if the uid already exists (dedupe). */
    @Synchronized
    fun addMessage(context: Context, contactId: String, message: ChatMessage): Boolean {
        val list = messages(context, contactId)
        if (list.any { it.uid == message.uid }) return false
        saveMessages(context, contactId, list + message)
        return true
    }

    @Synchronized
    fun updateMessage(
        context: Context,
        contactId: String,
        uid: String,
        change: (ChatMessage) -> ChatMessage
    ): Boolean {
        val list = messages(context, contactId).toMutableList()
        val index = list.indexOfFirst { it.uid == uid }
        if (index < 0) return false
        list[index] = change(list[index])
        saveMessages(context, contactId, list)
        return true
    }

    /** Mark own messages up to [uid] (inclusive) with at least [status]. */
    @Synchronized
    fun markStatusUpTo(context: Context, contactId: String, uid: String, status: Int) {
        val list = messages(context, contactId)
        val targetIndex = list.indexOfFirst { it.uid == uid }
        if (targetIndex < 0) return
        val updated = list.mapIndexed { i, m ->
            if (i <= targetIndex && m.outgoing && m.status < status) m.copy(status = status)
            else m
        }
        saveMessages(context, contactId, updated)
    }

    @Synchronized
    fun removeMessage(context: Context, contactId: String, uid: String) {
        saveMessages(
            context, contactId,
            messages(context, contactId).filter { it.uid != uid }
        )
    }

    @Synchronized
    fun clearHistory(context: Context, contactId: String) {
        val all = JSONObject(read(context, KEY_MESSAGES, "{}"))
        all.remove(contactId)
        write(context, KEY_MESSAGES, all.toString())
    }

    @Synchronized
    fun clearAllChats(context: Context) {
        write(context, KEY_MESSAGES, "{}")
        write(context, KEY_UNREAD, "{}")
    }

    /**
     * Deletes disappearing messages whose timer ran out, in every
     * chat. Returns how many were removed. Called from the retry
     * loop and whenever a chat list/chat is shown, so expiry happens
     * even if the chat is never opened again. Note: copies already
     * carried by relay phones cannot be recalled; the receiver's
     * timer starts when the message reaches it.
     */
    @Volatile
    private var lastPurgeAt = 0L

    @Synchronized
    fun purgeExpired(context: Context): Int {
        val now = System.currentTimeMillis()
        // Throttled: UI refresh paths call this often and it scans
        // every chat. 10s granularity is plenty for minute+ timers.
        if (now - lastPurgeAt < 10_000L) return 0
        lastPurgeAt = now
        val all = try {
            JSONObject(read(context, KEY_MESSAGES, "{}"))
        } catch (e: Exception) {
            return 0
        }
        var removed = 0
        val keys = all.keys()
        val chatKeys = mutableListOf<String>()
        while (keys.hasNext()) chatKeys.add(keys.next())
        for (chatKey in chatKeys) {
            val array = all.optJSONArray(chatKey) ?: continue
            val kept = JSONArray()
            for (i in 0 until array.length()) {
                val obj = array.optJSONObject(i) ?: continue
                if (Disappearing.isExpired(obj.optLong("expiresAt", 0L), now)) {
                    removed++
                } else {
                    kept.put(obj)
                }
            }
            if (kept.length() != array.length()) all.put(chatKey, kept)
        }
        if (removed > 0) write(context, KEY_MESSAGES, all.toString())
        return removed
    }

    @Synchronized
    fun lastMessage(context: Context, contactId: String): ChatMessage? =
        messages(context, contactId).lastOrNull()

    /** Outgoing messages still waiting for a delivery ack (store-and-forward). */
    @Synchronized
    fun pendingOutgoing(context: Context): List<Pair<String, ChatMessage>> {
        // 72 hours: with store-carry-forward on relay phones, a message
        // can legitimately take a day or more to find its recipient.
        val cutoff = System.currentTimeMillis() - 72 * 60 * 60 * 1000L
        val result = mutableListOf<Pair<String, ChatMessage>>()
        for (contact in contacts(context)) {
            if (contact.blocked) continue
            for (m in messages(context, contact.id)) {
                if (m.outgoing && !m.deleted && m.status < MsgStatus.DELIVERED &&
                    (m.payload.isNotEmpty() || m.mediaB64.isNotEmpty()) &&
                    m.timestamp > cutoff &&
                    !Scheduling.isPending(m.scheduledAt, System.currentTimeMillis()) &&
                    !Disappearing.isExpired(m.expiresAt, System.currentTimeMillis())
                ) {
                    result.add(contact.id to m)
                }
            }
        }
        for (group in groups(context)) {
            if (group.left) continue
            for (m in messages(context, group.chatKey())) {
                if (m.outgoing && !m.deleted && m.status < MsgStatus.DELIVERED &&
                    (m.payload.isNotEmpty() || m.mediaB64.isNotEmpty()) &&
                    m.timestamp > cutoff &&
                    !Scheduling.isPending(m.scheduledAt, System.currentTimeMillis()) &&
                    !Disappearing.isExpired(m.expiresAt, System.currentTimeMillis())
                ) {
                    result.add(group.id to m)
                }
            }
        }
        return result
    }

    // --------------------------------------------------------------- unread

    @Synchronized
    fun unreadCount(context: Context, contactId: String): Int =
        JSONObject(read(context, KEY_UNREAD, "{}")).optInt(contactId, 0)

    @Synchronized
    fun incrementUnread(context: Context, contactId: String) {
        val all = JSONObject(read(context, KEY_UNREAD, "{}"))
        all.put(contactId, all.optInt(contactId, 0) + 1)
        write(context, KEY_UNREAD, all.toString())
    }

    @Synchronized
    fun clearUnread(context: Context, contactId: String) {
        val all = JSONObject(read(context, KEY_UNREAD, "{}"))
        if (all.has(contactId)) {
            all.remove(contactId)
            write(context, KEY_UNREAD, all.toString())
        }
    }

    // ---------------------------------------------------------------- groups

    @Synchronized
    fun groups(context: Context): List<Group> {
        val array = try {
            JSONArray(read(context, KEY_GROUPS, "[]"))
        } catch (e: Exception) {
            return emptyList()
        }
        val result = mutableListOf<Group>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            val members = mutableListOf<String>()
            val memberArray = obj.optJSONArray("members") ?: JSONArray()
            for (j in 0 until memberArray.length()) members.add(memberArray.optString(j))
            result.add(
                Group(
                    id = obj.getString("id"),
                    name = obj.optString("name", "").ifBlank { context.getString(R.string.group_default) },
                    creatorId = obj.optString("creatorId", ""),
                    members = members,
                    keyB64 = obj.optString("keyB64", ""),
                    pinned = obj.optBoolean("pinned", false),
                    archived = obj.optBoolean("archived", false),
                    muted = obj.optBoolean("muted", false),
                    left = obj.optBoolean("left", false),
                    disappearSeconds = obj.optLong("disappearSeconds", 0L),
                    folder = obj.optString("folder", ""),
                    appVersion = VersionGossip.sanitize(
                        obj.optString("appVersion", "")
                    )
                )
            )
        }
        return result
    }

    @Synchronized
    fun group(context: Context, id: String): Group? =
        groups(context).firstOrNull { it.id == id }

    @Synchronized
    fun saveGroup(context: Context, group: Group) {
        val list = groups(context).toMutableList()
        val index = list.indexOfFirst { it.id == group.id }
        if (index >= 0) list[index] = group else list.add(group)
        val array = JSONArray()
        for (g in list) {
            array.put(
                JSONObject()
                    .put("id", g.id).put("name", g.name)
                    .put("creatorId", g.creatorId)
                    .put("members", JSONArray(g.members))
                    .put("keyB64", g.keyB64)
                    .put("pinned", g.pinned).put("archived", g.archived)
                    .put("muted", g.muted).put("left", g.left)
                    .put("disappearSeconds", g.disappearSeconds)
                    .put("folder", g.folder)
            )
        }
        write(context, KEY_GROUPS, array.toString())
    }

    @Synchronized
    fun updateGroup(context: Context, id: String, change: (Group) -> Group) {
        val existing = group(context, id) ?: return
        saveGroup(context, change(existing))
    }

    @Synchronized
    fun deleteGroup(context: Context, id: String) {
        val list = groups(context).filter { it.id != id }
        // Reuse saveGroup's serializer by writing the filtered list directly.
        val array = JSONArray()
        for (g in list) {
            array.put(
                JSONObject()
                    .put("id", g.id).put("name", g.name)
                    .put("creatorId", g.creatorId)
                    .put("members", JSONArray(g.members))
                    .put("keyB64", g.keyB64)
                    .put("pinned", g.pinned).put("archived", g.archived)
                    .put("muted", g.muted).put("left", g.left)
                    .put("disappearSeconds", g.disappearSeconds)
                    .put("folder", g.folder)
            )
        }
        write(context, KEY_GROUPS, array.toString())
        clearHistory(context, "G:$id")
        clearUnread(context, "G:$id")
    }

    /**
     * Group invites waiting for a member's public key: the group key must
     * only travel inside pairwise encryption, so invites to members whose
     * key we don't hold yet queue here (memberId -> groupIds) and flush
     * when their profile/key arrives.
     */
    @Synchronized
    fun queuePendingInvite(context: Context, memberId: String, groupId: String) {
        val all = JSONObject(read(context, KEY_PENDING_INVITES, "{}"))
        val list = all.optJSONArray(memberId) ?: JSONArray()
        val existing = (0 until list.length()).map { list.optString(it) }
        if (groupId !in existing) {
            list.put(groupId)
            all.put(memberId, list)
            write(context, KEY_PENDING_INVITES, all.toString())
        }
    }

    @Synchronized
    fun takePendingInvites(context: Context, memberId: String): List<String> {
        val all = JSONObject(read(context, KEY_PENDING_INVITES, "{}"))
        val list = all.optJSONArray(memberId) ?: return emptyList()
        val result = (0 until list.length()).map { list.optString(it) }
        all.remove(memberId)
        write(context, KEY_PENDING_INVITES, all.toString())
        return result
    }

    @Synchronized
    fun hasPendingInvite(context: Context, memberId: String, groupId: String): Boolean {
        val all = JSONObject(read(context, KEY_PENDING_INVITES, "{}"))
        val list = all.optJSONArray(memberId) ?: return false
        return (0 until list.length()).any { list.optString(it) == groupId }
    }

    // -------------------------------------------------------- nearby (heard)

    /** Mesh IDs heard over BLE recently: id -> last-heard time. */
    @Synchronized
    fun heard(context: Context): Map<String, Long> {
        val all = JSONObject(read(context, KEY_HEARD, "{}"))
        val result = mutableMapOf<String, Long>()
        val keys = all.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            result[key] = all.optLong(key, 0L)
        }
        return result
    }

    @Synchronized
    fun markHeard(context: Context, id: String) {
        val all = JSONObject(read(context, KEY_HEARD, "{}"))
        val now = System.currentTimeMillis()
        // Only write when meaningfully newer, to avoid prefs churn per packet.
        if (now - all.optLong(id, 0L) < 30_000L) return
        all.put(id, now)
        // Prune entries older than 7 days.
        val cutoff = now - 7 * 24 * 60 * 60 * 1000L
        val keys = all.keys()
        val stale = mutableListOf<String>()
        while (keys.hasNext()) {
            val key = keys.next()
            if (all.optLong(key, 0L) < cutoff) stale.add(key)
        }
        stale.forEach { all.remove(it) }
        write(context, KEY_HEARD, all.toString())
    }

    // ------------------------------------------------- drafts (Phase 3)

    @Synchronized
    fun draft(context: Context, chatKey: String): String =
        JSONObject(read(context, KEY_DRAFTS, "{}")).optString(chatKey, "")

    @Synchronized
    fun setDraft(context: Context, chatKey: String, text: String) {
        val all = JSONObject(read(context, KEY_DRAFTS, "{}"))
        if (text.isBlank()) {
            if (!all.has(chatKey)) return
            all.remove(chatKey)
        } else {
            if (all.optString(chatKey, "") == text) return
            all.put(chatKey, text.take(4000))
        }
        write(context, KEY_DRAFTS, all.toString())
    }

    // --------------------------------------- per-chat themes (Phase 4)

    /** Wallpaper/theme preset for one chat; AURORA when never themed. */
    @Synchronized
    fun chatTheme(context: Context, chatKey: String): ChatTheme =
        ChatTheme.fromId(
            JSONObject(read(context, KEY_CHAT_THEMES, "{}"))
                .optString(chatKey, "")
        )

    @Synchronized
    fun setChatTheme(context: Context, chatKey: String, theme: ChatTheme) {
        val all = JSONObject(read(context, KEY_CHAT_THEMES, "{}"))
        if (theme == ChatTheme.AURORA) {
            if (!all.has(chatKey)) return
            all.remove(chatKey)
        } else {
            if (all.optString(chatKey, "") == theme.id) return
            all.put(chatKey, theme.id)
        }
        write(context, KEY_CHAT_THEMES, all.toString())
    }

    // ------------------------------------------- channels (Phase 3)

    @Synchronized
    fun channels(context: Context): List<Channel> {
        val array = try {
            JSONArray(read(context, KEY_CHANNELS, "[]"))
        } catch (e: Exception) {
            return emptyList()
        }
        val result = mutableListOf<Channel>()
        for (i in 0 until array.length()) {
            val obj = array.optJSONObject(i) ?: continue
            result.add(
                Channel(
                    id = obj.optString("id", ""),
                    name = obj.optString("name", ""),
                    ownerId = obj.optString("ownerId", ""),
                    ownerPub = obj.optString("ownerPub", ""),
                    mine = obj.optBoolean("mine", false),
                    subscribed = obj.optBoolean("subscribed", false),
                    pinned = obj.optBoolean("pinned", false),
                    archived = obj.optBoolean("archived", false),
                    muted = obj.optBoolean("muted", false),
                    folder = obj.optString("folder", "")
                )
            )
        }
        return result.filter { it.id.isNotBlank() }
    }

    @Synchronized
    fun channel(context: Context, id: String): Channel? =
        channels(context).firstOrNull { it.id == id }

    @Synchronized
    fun saveChannel(context: Context, channel: Channel) {
        val list = channels(context).toMutableList()
        val index = list.indexOfFirst { it.id == channel.id }
        if (index >= 0) list[index] = channel else list.add(channel)
        val array = JSONArray()
        for (c in list) {
            array.put(
                JSONObject()
                    .put("id", c.id).put("name", c.name)
                    .put("ownerId", c.ownerId).put("ownerPub", c.ownerPub)
                    .put("mine", c.mine).put("subscribed", c.subscribed)
                    .put("pinned", c.pinned).put("archived", c.archived)
                    .put("muted", c.muted).put("folder", c.folder)
            )
        }
        write(context, KEY_CHANNELS, array.toString())
    }

    @Synchronized
    fun updateChannel(context: Context, id: String, change: (Channel) -> Channel) {
        val existing = channel(context, id) ?: return
        saveChannel(context, change(existing))
    }

    @Synchronized
    fun deleteChannel(context: Context, id: String) {
        val kept = channels(context).filter { it.id != id }
        // Rewrite via saveChannel on a scratch copy is wasteful; write directly.
        val array = JSONArray()
        for (c in kept) {
            array.put(
                JSONObject()
                    .put("id", c.id).put("name", c.name)
                    .put("ownerId", c.ownerId).put("ownerPub", c.ownerPub)
                    .put("mine", c.mine).put("subscribed", c.subscribed)
                    .put("pinned", c.pinned).put("archived", c.archived)
                    .put("muted", c.muted).put("folder", c.folder)
            )
        }
        write(context, KEY_CHANNELS, array.toString())
        clearHistory(context, "C:$id")
        clearUnread(context, "C:$id")
        setDraft(context, "C:$id", "")
    }

    // ------------------------------------ media partials (Phase 3)

    private fun loadPartials(context: Context): MutableMap<String, MediaPartial> {
        val all = try {
            JSONObject(read(context, KEY_MEDIA_PARTIALS, "{}"))
        } catch (e: Exception) {
            JSONObject()
        }
        val result = mutableMapOf<String, MediaPartial>()
        val keys = all.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val obj = all.optJSONObject(key) ?: continue
            val slices = mutableMapOf<Int, String>()
            val sliceObj = obj.optJSONObject("slices") ?: JSONObject()
            val sliceKeys = sliceObj.keys()
            while (sliceKeys.hasNext()) {
                val sliceKey = sliceKeys.next()
                sliceKey.toIntOrNull()?.let {
                    slices[it] = sliceObj.optString(sliceKey, "")
                }
            }
            result[key] = MediaPartial(
                key = key,
                chatKey = obj.optString("chatKey", ""),
                senderId = obj.optString("senderId", ""),
                senderName = obj.optString("senderName", ""),
                uid = obj.optString("uid", ""),
                kind = obj.optString("kind", MsgKind.PHOTO),
                total = obj.optInt("total", 0),
                slices = slices,
                previewB64 = obj.optString("previewB64", ""),
                durationMs = obj.optLong("durationMs", 0L),
                caption = obj.optString("caption", ""),
                disappearSeconds = obj.optLong("disappearSeconds", 0L),
                updatedAt = obj.optLong("updatedAt", 0L)
            )
        }
        return result
    }

    private fun savePartials(context: Context, partials: Map<String, MediaPartial>) {
        val all = JSONObject()
        for ((key, partial) in partials) {
            val slices = JSONObject()
            for ((index, slice) in partial.slices) {
                slices.put(index.toString(), slice)
            }
            all.put(
                key,
                JSONObject()
                    .put("chatKey", partial.chatKey)
                    .put("senderId", partial.senderId)
                    .put("senderName", partial.senderName)
                    .put("uid", partial.uid).put("kind", partial.kind)
                    .put("total", partial.total).put("slices", slices)
                    .put("previewB64", partial.previewB64)
                    .put("durationMs", partial.durationMs)
                    .put("caption", partial.caption)
                    .put("disappearSeconds", partial.disappearSeconds)
                    .put("updatedAt", partial.updatedAt)
            )
        }
        write(context, KEY_MEDIA_PARTIALS, all.toString())
    }

    /**
     * Adds one media slice. Returns the updated partial, or null when
     * the chunk is out of bounds / over the size caps. Partials expire
     * after 72 hours and at most 20 are kept (oldest dropped), so a
     * flood of half-sent photos cannot fill storage.
     */
    @Synchronized
    fun addMediaSlice(
        context: Context, chatKey: String, senderId: String,
        senderName: String, uid: String, kind: String, index: Int,
        total: Int, slice: String, previewB64: String,
        durationMs: Long, caption: String, disappearSeconds: Long
    ): MediaPartial? {
        if (total < 1 || total > MediaChunks.MAX_CHUNKS) return null
        if (index !in 0 until total) return null
        if (slice.length > MediaChunks.MAX_JOINED_CHARS) return null
        val now = System.currentTimeMillis()
        val partials = loadPartials(context)
        val cutoff = now - 72 * 60 * 60 * 1000L
        partials.entries.removeAll { it.value.updatedAt < cutoff }
        val key = "$senderId|$uid"
        val existing = partials[key]
        if (existing != null && existing.total != total) return null
        val slices = (existing?.slices ?: emptyMap()).toMutableMap()
        slices[index] = slice
        if (slices.values.sumOf { it.length } > MediaChunks.MAX_JOINED_CHARS) {
            return null
        }
        val updated = MediaPartial(
            key = key, chatKey = chatKey, senderId = senderId,
            senderName = senderName.ifBlank { existing?.senderName ?: "" },
            uid = uid, kind = kind, total = total, slices = slices,
            previewB64 = previewB64.ifBlank { existing?.previewB64 ?: "" },
            durationMs = if (durationMs > 0L) durationMs
            else existing?.durationMs ?: 0L,
            caption = caption.ifBlank { existing?.caption ?: "" },
            disappearSeconds = disappearSeconds,
            updatedAt = now
        )
        partials[key] = updated
        while (partials.size > 20) {
            val oldest = partials.values.minByOrNull { it.updatedAt } ?: break
            if (oldest.key == key) break
            partials.remove(oldest.key)
        }
        savePartials(context, partials)
        return updated
    }

    @Synchronized
    fun removeMediaPartial(context: Context, senderId: String, uid: String) {
        val partials = loadPartials(context)
        if (partials.remove("$senderId|$uid") != null) {
            savePartials(context, partials)
        }
    }

    // ------------------------------------- cross-chat queries (Phase 3)

    /** Every chat key that has messages (contacts, "G:..", "C:.."). */
    @Synchronized
    fun allChatKeys(context: Context): List<String> {
        val all = try {
            JSONObject(read(context, KEY_MESSAGES, "{}"))
        } catch (e: Exception) {
            return emptyList()
        }
        val keys = mutableListOf<String>()
        val iterator = all.keys()
        while (iterator.hasNext()) keys.add(iterator.next())
        return keys
    }

    /** Starred messages across all chats, newest first: chatKey to message. */
    @Synchronized
    fun starredMessages(context: Context): List<Pair<String, ChatMessage>> {
        val result = mutableListOf<Pair<String, ChatMessage>>()
        for (chatKey in allChatKeys(context)) {
            for (message in messages(context, chatKey)) {
                if (message.starred && !message.deleted) {
                    result.add(chatKey to message)
                }
            }
        }
        return result.sortedByDescending { it.second.timestamp }
    }

    /** Scheduled messages whose time has come: chatKey to message. */
    @Synchronized
    fun dueScheduled(context: Context, nowMs: Long): List<Pair<String, ChatMessage>> {
        val result = mutableListOf<Pair<String, ChatMessage>>()
        for (chatKey in allChatKeys(context)) {
            for (message in messages(context, chatKey)) {
                if (message.outgoing && !message.deleted &&
                    Scheduling.isDue(message.scheduledAt, nowMs)
                ) {
                    result.add(chatKey to message)
                }
            }
        }
        return result
    }

    /** Custom folder names in use across contacts/groups/channels. */
    @Synchronized
    fun folderNames(context: Context): List<String> =
        (contacts(context).map { it.folder } +
            groups(context).map { it.folder } +
            channels(context).map { it.folder })
            .filter { it.isNotBlank() }.distinct().sorted()


    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
