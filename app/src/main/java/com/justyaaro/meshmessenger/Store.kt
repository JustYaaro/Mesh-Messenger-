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
    val securityNotice: String = ""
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
    val relayHops: Int = -1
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
    val left: Boolean = false
) {
    fun chatKey(): String = "G:$id"
}

/**
 * Local-only storage for contacts and messages, as JSON in SharedPreferences.
 * Everything lives on the phone, nothing is uploaded anywhere.
 * Old v1/v2 records (text/ts/out only) load with defaults.
 */
object Store {

    private const val PREFS = "mesh_store"
    private const val KEY_CONTACTS = "contacts"
    private const val KEY_MESSAGES = "messages"
    private const val KEY_UNREAD = "unread"
    private const val KEY_HEARD = "heard"
    private const val KEY_GROUPS = "groups"
    private const val KEY_PENDING_INVITES = "pending_invites"

    // ------------------------------------------------------------- contacts

    @Synchronized
    fun contacts(context: Context): List<Contact> {
        val raw = prefs(context).getString(KEY_CONTACTS, "[]") ?: "[]"
        val array = JSONArray(raw)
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
                    securityNotice = obj.optString("securityNotice", "")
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
     * public key). Returns true when this gave us a NEW key for the
     * contact (first key, or a changed key) so callers can flush queued
     * group invites. A changed key sets a user-visible security notice.
     */
    @Synchronized
    fun applyProfile(
        context: Context, id: String, profileName: String,
        about: String, pubKey: String = ""
    ): Boolean {
        ensureContact(context, id)
        val before = contact(context, id)?.pubKey ?: ""
        val keyChanged = pubKey.isNotBlank() && before.isNotBlank() && before != pubKey
        updateContact(context, id) {
            it.copy(
                profileName = profileName.take(60),
                about = about.take(140),
                pubKey = if (pubKey.isNotBlank()) pubKey else it.pubKey,
                // Marker only; UI shows the localized notice text.
                securityNotice = if (keyChanged) "key_changed" else it.securityNotice
            )
        }
        return pubKey.isNotBlank() && before != pubKey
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
            )
        }
        prefs(context).edit().putString(KEY_CONTACTS, array.toString()).apply()
    }

    // ------------------------------------------------------------- messages

    @Synchronized
    fun messages(context: Context, contactId: String): List<ChatMessage> {
        val all = JSONObject(prefs(context).getString(KEY_MESSAGES, "{}") ?: "{}")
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
                    relayHops = obj.optInt("relayHops", -1)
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

    @Synchronized
    fun saveMessages(context: Context, contactId: String, list: List<ChatMessage>) {
        val all = JSONObject(prefs(context).getString(KEY_MESSAGES, "{}") ?: "{}")
        val array = JSONArray()
        list.forEach { array.put(messageJson(it)) }
        all.put(contactId, array)
        prefs(context).edit().putString(KEY_MESSAGES, all.toString()).apply()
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
        val all = JSONObject(prefs(context).getString(KEY_MESSAGES, "{}") ?: "{}")
        all.remove(contactId)
        prefs(context).edit().putString(KEY_MESSAGES, all.toString()).apply()
    }

    @Synchronized
    fun clearAllChats(context: Context) {
        prefs(context).edit()
            .putString(KEY_MESSAGES, "{}")
            .putString(KEY_UNREAD, "{}")
            .apply()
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
                    m.payload.isNotEmpty() && m.timestamp > cutoff
                ) {
                    result.add(contact.id to m)
                }
            }
        }
        for (group in groups(context)) {
            if (group.left) continue
            for (m in messages(context, group.chatKey())) {
                if (m.outgoing && !m.deleted && m.status < MsgStatus.DELIVERED &&
                    m.payload.isNotEmpty() && m.timestamp > cutoff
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
        JSONObject(prefs(context).getString(KEY_UNREAD, "{}") ?: "{}").optInt(contactId, 0)

    @Synchronized
    fun incrementUnread(context: Context, contactId: String) {
        val all = JSONObject(prefs(context).getString(KEY_UNREAD, "{}") ?: "{}")
        all.put(contactId, all.optInt(contactId, 0) + 1)
        prefs(context).edit().putString(KEY_UNREAD, all.toString()).apply()
    }

    @Synchronized
    fun clearUnread(context: Context, contactId: String) {
        val all = JSONObject(prefs(context).getString(KEY_UNREAD, "{}") ?: "{}")
        if (all.has(contactId)) {
            all.remove(contactId)
            prefs(context).edit().putString(KEY_UNREAD, all.toString()).apply()
        }
    }

    // ---------------------------------------------------------------- groups

    @Synchronized
    fun groups(context: Context): List<Group> {
        val array = JSONArray(prefs(context).getString(KEY_GROUPS, "[]") ?: "[]")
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
                    left = obj.optBoolean("left", false)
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
            )
        }
        prefs(context).edit().putString(KEY_GROUPS, array.toString()).apply()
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
            )
        }
        prefs(context).edit().putString(KEY_GROUPS, array.toString()).apply()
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
        val all = JSONObject(prefs(context).getString(KEY_PENDING_INVITES, "{}") ?: "{}")
        val list = all.optJSONArray(memberId) ?: JSONArray()
        val existing = (0 until list.length()).map { list.optString(it) }
        if (groupId !in existing) {
            list.put(groupId)
            all.put(memberId, list)
            prefs(context).edit().putString(KEY_PENDING_INVITES, all.toString()).apply()
        }
    }

    @Synchronized
    fun takePendingInvites(context: Context, memberId: String): List<String> {
        val all = JSONObject(prefs(context).getString(KEY_PENDING_INVITES, "{}") ?: "{}")
        val list = all.optJSONArray(memberId) ?: return emptyList()
        val result = (0 until list.length()).map { list.optString(it) }
        all.remove(memberId)
        prefs(context).edit().putString(KEY_PENDING_INVITES, all.toString()).apply()
        return result
    }

    @Synchronized
    fun hasPendingInvite(context: Context, memberId: String, groupId: String): Boolean {
        val all = JSONObject(prefs(context).getString(KEY_PENDING_INVITES, "{}") ?: "{}")
        val list = all.optJSONArray(memberId) ?: return false
        return (0 until list.length()).any { list.optString(it) == groupId }
    }

    // -------------------------------------------------------- nearby (heard)

    /** Mesh IDs heard over BLE recently: id -> last-heard time. */
    @Synchronized
    fun heard(context: Context): Map<String, Long> {
        val all = JSONObject(prefs(context).getString(KEY_HEARD, "{}") ?: "{}")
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
        val all = JSONObject(prefs(context).getString(KEY_HEARD, "{}") ?: "{}")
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
        prefs(context).edit().putString(KEY_HEARD, all.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
