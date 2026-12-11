package com.justyaaro.meshmessenger

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

class ChatActivity : AppCompatActivity() {

    private lateinit var contactId: String
    private lateinit var messagesList: RecyclerView
    private lateinit var messageInput: EditText
    private lateinit var adapter: MessagesAdapter

    private val refreshListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        contactId = intent.getStringExtra(EXTRA_CONTACT_ID) ?: run {
            finish()
            return
        }
        val contactName = intent.getStringExtra(EXTRA_CONTACT_NAME) ?: Identity.format(contactId)
        findViewById<TextView>(R.id.chatTitle).text =
            "$contactName  ·  ${Identity.format(contactId)}"

        adapter = MessagesAdapter()
        messagesList = findViewById(R.id.messagesList)
        messagesList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesList.adapter = adapter

        messageInput = findViewById(R.id.messageInput)
        findViewById<Button>(R.id.sendButton).setOnClickListener { send() }
    }

    override fun onResume() {
        super.onResume()
        MeshEngine.listeners.add(refreshListener)
        refresh()
    }

    override fun onPause() {
        MeshEngine.listeners.remove(refreshListener)
        super.onPause()
    }

    private fun refresh() {
        adapter.submit(Store.messages(this, contactId))
        if (adapter.itemCount > 0) messagesList.scrollToPosition(adapter.itemCount - 1)
    }

    private fun send() {
        val text = messageInput.text.toString().trim()
        if (text.isEmpty()) return
        if (!MeshEngine.sendText(contactId, text)) {
            Toast.makeText(
                this,
                "Message too long for this phone's Bluetooth broadcast " +
                    "(max about ${MeshEngine.maxMessageChars()} characters).",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        Store.addMessage(
            this,
            contactId,
            ChatMessage(text, System.currentTimeMillis(), outgoing = true)
        )
        messageInput.text.clear()
        refresh()
    }

    private class MessagesAdapter : RecyclerView.Adapter<MessagesAdapter.Holder>() {

        private var messages: List<ChatMessage> = emptyList()
        private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())

        fun submit(list: List<ChatMessage>) {
            messages = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_message, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = messages.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val message = messages[position]
            holder.text.text = message.text
            holder.time.text = timeFormat.format(Date(message.timestamp))
            val gravity = if (message.outgoing) Gravity.END else Gravity.START
            holder.row.gravity = gravity
            holder.text.setBackgroundColor(
                if (message.outgoing) 0xFFD7F0F2.toInt() else 0xFFE8E8E8.toInt()
            )
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val row: LinearLayout = view.findViewById(R.id.messageRow)
            val text: TextView = view.findViewById(R.id.messageText)
            val time: TextView = view.findViewById(R.id.messageTime)
        }
    }

    companion object {
        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_CONTACT_NAME = "contact_name"
    }
}
