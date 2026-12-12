package com.justyaaro.meshmessenger

import android.graphics.Color
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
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
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * iMessage-style chat screen: frosted header with centered avatar/name,
 * blue bubbles for mine, gray for theirs, grouped consecutive messages,
 * subtle centered time labels, pill input with a blue send arrow that
 * appears when there is text to send.
 */
class ChatActivity : AppCompatActivity() {

    private lateinit var contactId: String
    private lateinit var messagesList: RecyclerView
    private lateinit var messageInput: EditText
    private lateinit var sendButton: ImageButton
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
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }

        adapter = MessagesAdapter()
        messagesList = findViewById(R.id.messagesList)
        messagesList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesList.adapter = adapter

        messageInput = findViewById(R.id.messageInput)
        sendButton = findViewById(R.id.sendButton)
        sendButton.setOnClickListener { send() }
        updateSendButton()
        messageInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = updateSendButton()
        })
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

    private fun updateSendButton() {
        val hasText = messageInput.text.toString().trim().isNotEmpty()
        sendButton.animate()
            .alpha(if (hasText) 1f else 0.35f)
            .scaleX(if (hasText) 1f else 0.85f)
            .scaleY(if (hasText) 1f else 0.85f)
            .setDuration(150)
            .start()
        sendButton.isEnabled = hasText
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
        private val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
        private val dayTimeFormat = SimpleDateFormat("EEE h:mm a", Locale.getDefault())
        private val dateTimeFormat = SimpleDateFormat("MMM d, h:mm a", Locale.getDefault())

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
            val previous = messages.getOrNull(position - 1)
            val next = messages.getOrNull(position + 1)
            val density = holder.itemView.resources.displayMetrics.density

            // Centered iOS time label when the conversation pauses
            // (new day or a gap of 15+ minutes).
            val showTime = previous == null ||
                !isSameDay(previous.timestamp, message.timestamp) ||
                message.timestamp - previous.timestamp > 15 * 60 * 1000L
            if (showTime) {
                holder.dateChip.visibility = View.VISIBLE
                holder.dateChip.text = formatTimeLabel(message.timestamp)
            } else {
                holder.dateChip.visibility = View.GONE
            }

            // Grouping: consecutive messages from the same side within
            // 2 minutes sit tight; only the last of a group gets the
            // iMessage tail corner.
            val groupedWithPrevious = previous != null &&
                previous.outgoing == message.outgoing &&
                message.timestamp - previous.timestamp <= 2 * 60 * 1000L &&
                !showTime
            val lastInGroup = next == null ||
                next.outgoing != message.outgoing ||
                next.timestamp - message.timestamp > 2 * 60 * 1000L

            val params = holder.itemView.layoutParams as ViewGroup.MarginLayoutParams
            params.topMargin = ((if (groupedWithPrevious) 2 else 8) * density).toInt()
            holder.itemView.layoutParams = params

            holder.row.gravity = if (message.outgoing) Gravity.END else Gravity.START
            holder.text.text = message.text
            holder.text.setBackgroundResource(
                when {
                    message.outgoing && lastInGroup -> R.drawable.bg_bubble_out
                    message.outgoing -> R.drawable.bg_bubble_out_group
                    lastInGroup -> R.drawable.bg_bubble_in
                    else -> R.drawable.bg_bubble_in_group
                }
            )
            holder.text.setTextColor(
                if (message.outgoing) Color.WHITE
                else ContextCompat.getColor(holder.itemView.context, R.color.ios_bubble_in_text)
            )
            val maxWidth = (holder.itemView.resources.displayMetrics.widthPixels * 0.72f).toInt()
            holder.text.maxWidth = maxWidth
        }

        private fun isSameDay(a: Long, b: Long): Boolean {
            val ca = Calendar.getInstance().apply { timeInMillis = a }
            val cb = Calendar.getInstance().apply { timeInMillis = b }
            return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
                ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
        }

        private fun formatTimeLabel(timestamp: Long): String {
            val now = System.currentTimeMillis()
            if (isSameDay(timestamp, now)) {
                return "Today ${timeFormat.format(Date(timestamp))}"
            }
            val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            if (isSameDay(timestamp, yesterday.timeInMillis)) {
                return "Yesterday ${timeFormat.format(Date(timestamp))}"
            }
            val weekAgo = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -7) }
            return if (timestamp > weekAgo.timeInMillis) {
                dayTimeFormat.format(Date(timestamp))
            } else {
                dateTimeFormat.format(Date(timestamp))
            }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val dateChip: TextView = view.findViewById(R.id.dateChip)
            val row: LinearLayout = view.findViewById(R.id.messageRow)
            val text: TextView = view.findViewById(R.id.messageText)
        }
    }

    companion object {
        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_CONTACT_NAME = "contact_name"
    }
}
