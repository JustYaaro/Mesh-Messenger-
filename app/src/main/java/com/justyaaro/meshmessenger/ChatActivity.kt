package com.justyaaro.meshmessenger

import android.os.Bundle
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.ImageButton
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * WhatsApp-style chat screen: toolbar with avatar/name/ID, green bubbles
 * for mine, white/dark bubbles for theirs, date separators, rounded
 * input bar with a round send button.
 */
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
        findViewById<TextView>(R.id.chatTitle).text = contactName
        findViewById<TextView>(R.id.chatSubtitle).text = Identity.format(contactId)
        Avatar.bind(findViewById(R.id.chatAvatar), contactName, contactId)
        findViewById<ImageButton>(R.id.backButton).setOnClickListener { finish() }

        adapter = MessagesAdapter()
        messagesList = findViewById(R.id.messagesList)
        messagesList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesList.adapter = adapter

        messageInput = findViewById(R.id.messageInput)
        findViewById<ImageButton>(R.id.sendButton).setOnClickListener { send() }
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
        Store.clearUnread(this, contactId)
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
        private val dateFormat = SimpleDateFormat("dd MMMM yyyy", Locale.getDefault())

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

            // Date separator on the first message of each day.
            val previous = messages.getOrNull(position - 1)
            if (previous == null || !isSameDay(previous.timestamp, message.timestamp)) {
                holder.dateChip.visibility = View.VISIBLE
                holder.dateChip.text = formatDateChip(message.timestamp)
            } else {
                holder.dateChip.visibility = View.GONE
            }

            holder.row.gravity = if (message.outgoing) Gravity.END else Gravity.START
            holder.bubble.setBackgroundResource(
                if (message.outgoing) R.drawable.bg_bubble_out else R.drawable.bg_bubble_in
            )
            // Keep the bubble from stretching across the whole row.
            val maxWidth = (holder.itemView.resources.displayMetrics.widthPixels * 0.78f).toInt()
            holder.bubble.maxWidth = maxWidth
        }

        private fun isSameDay(a: Long, b: Long): Boolean {
            val ca = Calendar.getInstance().apply { timeInMillis = a }
            val cb = Calendar.getInstance().apply { timeInMillis = b }
            return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
                ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
        }

        private fun formatDateChip(timestamp: Long): String {
            val now = System.currentTimeMillis()
            if (isSameDay(timestamp, now)) return "Today"
            val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            if (isSameDay(timestamp, yesterday.timeInMillis)) return "Yesterday"
            return dateFormat.format(Date(timestamp))
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val dateChip: TextView = view.findViewById(R.id.dateChip)
            val row: LinearLayout = view.findViewById(R.id.messageRow)
            val bubble: LinearLayout = view.findViewById(R.id.bubble)
            val text: TextView = view.findViewById(R.id.messageText)
            val time: TextView = view.findViewById(R.id.messageTime)
        }
    }

    companion object {
        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_CONTACT_NAME = "contact_name"
    }
}
