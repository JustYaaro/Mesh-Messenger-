package com.justyaaro.meshmessenger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.graphics.Color
import android.graphics.Typeface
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
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * iMessage-style chat: blue bubbles mine, gray theirs, reactions, replies,
 * edit/delete, forward, typing indicator, and honest delivery states
 * (Waiting / Sent / Delivered / Read) driven only by real acks.
 */
class ChatActivity : AppCompatActivity() {

    private lateinit var contactId: String
    private lateinit var messagesList: RecyclerView
    private lateinit var messageInput: EditText
    private lateinit var sendButton: ImageButton
    private lateinit var adapter: MessagesAdapter
    private lateinit var subtitle: TextView

    private var replyingTo: ChatMessage? = null
    private var editing: ChatMessage? = null
    private var lastTypingSentAt = 0L

    private val refreshListener: () -> Unit = { refresh() }

    override fun onCreate(savedInstanceState: Bundle?) {
        Settings.applyAppearance(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        contactId = intent.getStringExtra(EXTRA_CONTACT_ID) ?: run {
            finish()
            return
        }
        subtitle = findViewById(R.id.chatSubtitle)
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }

        adapter = MessagesAdapter { message -> showMessageMenu(message) }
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
            override fun afterTextChanged(s: Editable?) {
                updateSendButton()
                maybeSendTyping()
            }
        })
        findViewById<View>(R.id.replyBarCancel).setOnClickListener { clearReplyOrEdit() }
        refreshHeader()
    }

    override fun onResume() {
        super.onResume()
        MeshEngine.openChatId = contactId
        MeshEngine.listeners.add(refreshListener)
        refresh()
        // Read receipt for the latest incoming message.
        val latestIncoming = Store.messages(this, contactId)
            .lastOrNull { !it.outgoing && !it.deleted }
        if (latestIncoming != null) {
            MeshEngine.sendReadReceipt(contactId, latestIncoming.uid)
        }
        // Share our profile so they see our real name/about.
        MeshEngine.sendProfile(contactId)
    }

    override fun onPause() {
        if (MeshEngine.openChatId == contactId) MeshEngine.openChatId = null
        MeshEngine.listeners.remove(refreshListener)
        super.onPause()
    }

    private fun refreshHeader() {
        val contact = Store.contact(this, contactId)
        val name = contact?.displayName()
            ?: intent.getStringExtra(EXTRA_CONTACT_NAME)
            ?: Identity.format(contactId)
        findViewById<TextView>(R.id.chatTitle).text = name
        Avatar.bind(findViewById(R.id.chatAvatar), name, contactId)
        subtitle.text = when {
            contact?.blocked == true -> "Blocked"
            MeshEngine.isTyping(contactId) -> "typing…"
            !contact?.about.isNullOrBlank() -> contact!!.about
            else -> Identity.format(contactId)
        }
    }

    private fun maybeSendTyping() {
        if (messageInput.text.toString().isBlank()) return
        val now = System.currentTimeMillis()
        if (now - lastTypingSentAt < 3_000L) return
        lastTypingSentAt = now
        MeshEngine.sendTyping(contactId)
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
        refreshHeader()
        adapter.submit(Store.messages(this, contactId))
        if (adapter.itemCount > 0) messagesList.scrollToPosition(adapter.itemCount - 1)
    }

    private fun clearReplyOrEdit() {
        replyingTo = null
        editing = null
        findViewById<View>(R.id.replyBar).visibility = View.GONE
        messageInput.hint = getString(R.string.message_hint)
    }

    private fun send() {
        val text = messageInput.text.toString().trim()
        if (text.isEmpty()) return

        editing?.let { target ->
            if (!MeshEngine.sendPayload(contactId, Wire.edit(target.uid, text), null)) {
                toastTooLong()
                return
            }
            Store.updateMessage(this, contactId, target.uid) {
                it.copy(text = text, edited = true)
            }
            messageInput.text.clear()
            clearReplyOrEdit()
            refresh()
            return
        }

        val (uid, packetId) = Wire.newUid(Identity.myId(this))
        val reply = replyingTo
        val payload = Wire.message(
            uid = uid,
            replyToUid = reply?.uid ?: "",
            replyToText = reply?.text ?: "",
            text = text
        )
        val onAir = MeshEngine.sendPayload(contactId, payload, packetId)
        if (!onAir && payload.length > MeshEngine.maxMessageChars()) {
            toastTooLong()
            return
        }
        Store.addMessage(
            this,
            contactId,
            ChatMessage(
                uid = uid,
                text = text,
                timestamp = System.currentTimeMillis(),
                outgoing = true,
                status = if (onAir) MsgStatus.SENT else MsgStatus.WAITING,
                replyToUid = reply?.uid ?: "",
                replyToText = reply?.text ?: "",
                payload = payload
            )
        )
        messageInput.text.clear()
        clearReplyOrEdit()
        refresh()
    }

    private fun toastTooLong() {
        Toast.makeText(
            this,
            "Message too long for this phone's Bluetooth broadcast " +
                "(max about ${MeshEngine.maxMessageChars()} characters).",
            Toast.LENGTH_LONG
        ).show()
    }

    // --------------------------------------------------------- message menu

    private fun showMessageMenu(message: ChatMessage) {
        val reactions = listOf("❤️", "😂", "😮", "😢", "👍", "👎")
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(24, 16, 24, 8)
        }
        val reactionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        container.addView(reactionRow)

        val actions = mutableListOf<String>()
        if (!message.deleted) {
            actions += "Reply"
            actions += "Copy"
            actions += "Forward"
            if (message.outgoing) actions += "Edit"
        }
        actions += "Delete for me"
        if (message.outgoing && !message.deleted) actions += "Delete for everyone"

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Reply" -> startReply(message)
                    "Copy" -> copyText(message.text)
                    "Forward" -> forward(message)
                    "Edit" -> startEdit(message)
                    "Delete for me" -> {
                        Store.removeMessage(this, contactId, message.uid)
                        refresh()
                    }
                    "Delete for everyone" -> deleteForEveryone(message)
                }
            }
            .create()

        for (emoji in reactions) {
            val button = TextView(this).apply {
                text = emoji
                textSize = 28f
                setPadding(18, 10, 18, 10)
                setOnClickListener {
                    toggleReaction(message, emoji)
                    dialog.dismiss()
                }
            }
            reactionRow.addView(button)
        }
        dialog.show()
    }

    private fun toggleReaction(message: ChatMessage, emoji: String) {
        val newValue = if (message.reactionMine == emoji) "" else emoji
        MeshEngine.sendPayload(contactId, Wire.reaction(message.uid, newValue), null)
        Store.updateMessage(this, contactId, message.uid) {
            it.copy(reactionMine = newValue)
        }
        refresh()
    }

    private fun startReply(message: ChatMessage) {
        replyingTo = message
        editing = null
        val bar = findViewById<View>(R.id.replyBar)
        bar.visibility = View.VISIBLE
        findViewById<TextView>(R.id.replyBarText).text = "Replying to: ${message.text}"
        messageInput.requestFocus()
    }

    private fun startEdit(message: ChatMessage) {
        editing = message
        replyingTo = null
        val bar = findViewById<View>(R.id.replyBar)
        bar.visibility = View.VISIBLE
        findViewById<TextView>(R.id.replyBarText).text = "Editing message"
        messageInput.setText(message.text)
        messageInput.setSelection(messageInput.text.length)
        messageInput.requestFocus()
        updateSendButton()
    }

    private fun deleteForEveryone(message: ChatMessage) {
        MeshEngine.sendPayload(contactId, Wire.delete(message.uid), null)
        Store.updateMessage(this, contactId, message.uid) {
            it.copy(text = "", deleted = true, reactionMine = "", reactionTheirs = "")
        }
        refresh()
    }

    private fun copyText(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("message", text))
        Toast.makeText(this, "Copied", Toast.LENGTH_SHORT).show()
    }

    private fun forward(message: ChatMessage) {
        val contacts = Store.contacts(this).filter { !it.blocked }
        if (contacts.isEmpty()) {
            Toast.makeText(this, "No contacts to forward to", Toast.LENGTH_SHORT).show()
            return
        }
        val names = contacts.map { it.displayName() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle("Forward to")
            .setItems(names) { _, which ->
                val target = contacts[which]
                val (uid, packetId) = Wire.newUid(Identity.myId(this))
                val payload = Wire.message(uid, "", "", message.text)
                val onAir = MeshEngine.sendPayload(target.id, payload, packetId)
                Store.addMessage(
                    this,
                    target.id,
                    ChatMessage(
                        uid = uid,
                        text = message.text,
                        timestamp = System.currentTimeMillis(),
                        outgoing = true,
                        status = if (onAir) MsgStatus.SENT else MsgStatus.WAITING,
                        payload = payload
                    )
                )
                Toast.makeText(
                    this,
                    "Forwarded to ${target.displayName()}",
                    Toast.LENGTH_SHORT
                ).show()
            }
            .show()
    }

    // -------------------------------------------------------------- adapter

    private class MessagesAdapter(
        private val onLongPress: (ChatMessage) -> Unit
    ) : RecyclerView.Adapter<MessagesAdapter.Holder>() {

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

            val showTime = previous == null ||
                !isSameDay(previous.timestamp, message.timestamp) ||
                message.timestamp - previous.timestamp > 15 * 60 * 1000L
            if (showTime) {
                holder.dateChip.visibility = View.VISIBLE
                holder.dateChip.text = formatTimeLabel(message.timestamp)
            } else {
                holder.dateChip.visibility = View.GONE
            }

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

            val align = if (message.outgoing) Gravity.END else Gravity.START
            holder.row.gravity = align
            for (child in listOf(holder.quote, holder.text, holder.reaction, holder.status)) {
                val lp = child.layoutParams as LinearLayout.LayoutParams
                lp.gravity = align
                child.layoutParams = lp
            }

            // Quoted reply snippet.
            if (message.replyToText.isNotBlank() && !message.deleted) {
                holder.quote.visibility = View.VISIBLE
                holder.quote.text = message.replyToText
            } else {
                holder.quote.visibility = View.GONE
            }

            holder.text.text = when {
                message.deleted -> "This message was deleted"
                message.edited -> message.text + "  (edited)"
                else -> message.text
            }
            holder.text.setTypeface(
                null,
                if (message.deleted) Typeface.ITALIC else Typeface.NORMAL
            )
            holder.text.setBackgroundResource(
                when {
                    message.outgoing && lastInGroup -> R.drawable.bg_bubble_out
                    message.outgoing -> R.drawable.bg_bubble_out_group
                    lastInGroup -> R.drawable.bg_bubble_in
                    else -> R.drawable.bg_bubble_in_group
                }
            )
            holder.text.setTextColor(
                if (message.outgoing && !message.deleted) Color.WHITE
                else ContextCompat.getColor(holder.itemView.context, R.color.ios_bubble_in_text)
            )
            val maxWidth = (holder.itemView.resources.displayMetrics.widthPixels * 0.72f).toInt()
            holder.text.maxWidth = maxWidth
            holder.quote.maxWidth = maxWidth

            // Reactions from both sides.
            val reactions = listOf(message.reactionMine, message.reactionTheirs)
                .filter { it.isNotBlank() }
            if (reactions.isNotEmpty() && !message.deleted) {
                holder.reaction.visibility = View.VISIBLE
                holder.reaction.text = reactions.joinToString(" ")
            } else {
                holder.reaction.visibility = View.GONE
            }

            // Delivery state under the last own message only (iMessage style).
            val isLastOwn = message.outgoing &&
                messages.drop(position + 1).none { it.outgoing }
            if (isLastOwn && !message.deleted) {
                holder.status.visibility = View.VISIBLE
                holder.status.text = when (message.status) {
                    MsgStatus.WAITING -> "Waiting to deliver…"
                    MsgStatus.SENT -> "Sent"
                    MsgStatus.DELIVERED -> "Delivered"
                    MsgStatus.READ -> "Read"
                    else -> "Sent"
                }
            } else {
                holder.status.visibility = View.GONE
            }

            holder.text.setOnLongClickListener {
                onLongPress(message)
                true
            }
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
            val quote: TextView = view.findViewById(R.id.quoteText)
            val text: TextView = view.findViewById(R.id.messageText)
            val reaction: TextView = view.findViewById(R.id.reactionText)
            val status: TextView = view.findViewById(R.id.statusText)
        }
    }

    companion object {
        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_CONTACT_NAME = "contact_name"
    }
}
