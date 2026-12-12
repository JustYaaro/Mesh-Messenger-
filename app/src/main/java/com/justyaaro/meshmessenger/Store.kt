package com.justyaaro.meshmessenger

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

data class Contact(val id: String, val name: String)

data class ChatMessage(val text: String, val timestamp: Long, val outgoing: Boolean)

/**
 * Local-only storage for contacts and messages, as JSON in SharedPreferences.
 * Deliberately dependency-free (no Room) for v1; everything lives on the
 * phone, nothing is uploaded anywhere.
 */
object Store {

    private const val PREFS = "mesh_store"
    private const val KEY_CONTACTS = "contacts"
    private const val KEY_MESSAGES = "messages"
    private const val KEY_UNREAD = "unread"

    @Synchronized
    fun contacts(context: Context): List<Contact> {
        val raw = prefs(context).getString(KEY_CONTACTS, "[]") ?: "[]"
        val array = JSONArray(raw)
        val result = mutableListOf<Contact>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            result.add(Contact(obj.getString("id"), obj.optString("name", obj.getString("id"))))
        }
        return result
    }

    /** Adds or renames a contact. */
    @Synchronized
    fun upsertContact(context: Context, id: String, name: String) {
        val list = contacts(context).toMutableList()
        val existing = list.indexOfFirst { it.id == id }
        val contact = Contact(id, name.ifBlank { Identity.format(id) })
        if (existing >= 0) list[existing] = contact else list.add(contact)
        saveContacts(context, list)
    }

    /** Creates a contact named by its ID if we have never seen it (incoming message). */
    @Synchronized
    fun ensureContact(context: Context, id: String) {
        if (contacts(context).none { it.id == id }) {
            upsertContact(context, id, Identity.format(id))
        }
    }

    @Synchronized
    fun messages(context: Context, contactId: String): List<ChatMessage> {
        val all = JSONObject(prefs(context).getString(KEY_MESSAGES, "{}") ?: "{}")
        val array = all.optJSONArray(contactId) ?: return emptyList()
        val result = mutableListOf<ChatMessage>()
        for (i in 0 until array.length()) {
            val obj = array.getJSONObject(i)
            result.add(
                ChatMessage(
                    text = obj.getString("text"),
                    timestamp = obj.getLong("ts"),
                    outgoing = obj.getBoolean("out")
                )
            )
        }
        return result
    }

    @Synchronized
    fun addMessage(context: Context, contactId: String, message: ChatMessage) {
        val all = JSONObject(prefs(context).getString(KEY_MESSAGES, "{}") ?: "{}")
        val array = all.optJSONArray(contactId) ?: JSONArray()
        array.put(
            JSONObject()
                .put("text", message.text)
                .put("ts", message.timestamp)
                .put("out", message.outgoing)
        )
        all.put(contactId, array)
        prefs(context).edit().putString(KEY_MESSAGES, all.toString()).apply()
    }

    /** Most recent message with a contact, for the chat-list preview. */
    @Synchronized
    fun lastMessage(context: Context, contactId: String): ChatMessage? =
        messages(context, contactId).lastOrNull()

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

    private fun saveContacts(context: Context, list: List<Contact>) {
        val array = JSONArray()
        for (contact in list) {
            array.put(JSONObject().put("id", contact.id).put("name", contact.name))
        }
        prefs(context).edit().putString(KEY_CONTACTS, array.toString()).apply()
    }

    private fun prefs(context: Context) =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
}
