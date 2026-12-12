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
    val blocked: Boolean = false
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
    val payload: String = ""
)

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
                    blocked = obj.optBoolean("blocked", false)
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

    /** Profile shared by the contact themselves (display name + about). */
    @Synchronized
    fun applyProfile(context: Context, id: String, profileName: String, about: String) {
        ensureContact(context, id)
        updateContact(context, id) {
            it.copy(
                profileName = profileName.take(60),
                about = about.take(140)
            )
        }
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
                    payload = obj.optString("payload", "")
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
        val cutoff = System.currentTimeMillis() - 24 * 60 * 60 * 1000L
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
