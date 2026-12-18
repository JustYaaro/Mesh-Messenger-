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
    private var groupId: String? = null

    /** Store key for this chat: contact ID, or "G:<groupId>". */
    private val chatKey: String get() = groupId?.let { "G:$it" } ?: contactId
    private fun group(): Group? = groupId?.let { Store.group(this, it) }
    private lateinit var messagesList: RecyclerView
    private lateinit var messageInput: EditText
    private lateinit var sendButton: ImageButton
    private lateinit var adapter: MessagesAdapter
    private lateinit var subtitle: TextView

    private var replyingTo: ChatMessage? = null
    private var editing: ChatMessage? = null
    private var lastTypingSentAt = 0L

    private val refreshListener: () -> Unit = { refresh() }

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Settings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Settings.applyAppearance(this)
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)
        Glass.applyAurora(this, subtle = true)

        groupId = intent.getStringExtra(EXTRA_GROUP_ID)
        contactId = intent.getStringExtra(EXTRA_CONTACT_ID)
            ?: groupId
            ?: run {
                finish()
                return
            }
        findViewById<View>(R.id.chatHeaderCenter).setOnClickListener { showInfo() }
        Glass.pressable(findViewById(R.id.chatHeaderCenter), 0.96f)
        Glass.pressable(findViewById(R.id.backButton), 0.94f)
        subtitle = findViewById(R.id.chatSubtitle)
        findViewById<View>(R.id.backButton).setOnClickListener { finish() }

        adapter = MessagesAdapter { message -> showMessageMenu(message) }
        messagesList = findViewById(R.id.messagesList)
        messagesList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesList.adapter = adapter

        messageInput = findViewById(R.id.messageInput)
        sendButton = findViewById(R.id.sendButton)
        Glass.pressable(sendButton, 0.88f)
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
        MeshEngine.openChatId = chatKey
        MeshEngine.listeners.add(refreshListener)
        refresh()
        if (groupId == null) {
            // Read receipt for the latest incoming message.
            val latestIncoming = Store.messages(this, contactId)
                .lastOrNull { !it.outgoing && !it.deleted }
            if (latestIncoming != null) {
                MeshEngine.sendReadReceipt(contactId, latestIncoming.uid)
            }
            // Share our profile + key so encryption can start.
            MeshEngine.sendProfile(contactId)
        }
    }

    override fun onPause() {
        if (MeshEngine.openChatId == chatKey) MeshEngine.openChatId = null
        MeshEngine.listeners.remove(refreshListener)
        super.onPause()
    }

    private fun refreshHeader() {
        val group = group()
        if (group != null) {
            findViewById<TextView>(R.id.chatTitle).text = group.name
            Avatar.bind(findViewById(R.id.chatAvatar), group.name, group.id)
            val typingName = MeshEngine.groupTypingName(group.id)
            subtitle.text = when {
                group.left -> getString(R.string.you_left_group)
                typingName != null -> getString(R.string.name_typing, typingName)
                else -> getString(R.string.members_tap_info, group.members.size)
            }
            updateBanner()
            return
        }
        val contact = Store.contact(this, contactId)
        val name = contact?.displayName()
            ?: intent.getStringExtra(EXTRA_CONTACT_NAME)
            ?: Identity.format(contactId)
        findViewById<TextView>(R.id.chatTitle).text = name
        Avatar.bind(findViewById(R.id.chatAvatar), name, contactId)
        subtitle.text = when {
            contact?.blocked == true -> getString(R.string.blocked)
            MeshEngine.isTyping(contactId) -> getString(R.string.typing)
            !contact?.about.isNullOrBlank() -> contact!!.about
            else -> Identity.format(contactId)
        }
        updateBanner()
    }

    /** Honest encryption state banner — never claim what isn't true. */
    private fun updateBanner() {
        val banner = findViewById<TextView>(R.id.securityBanner)
        val group = group()
        val text = when {
            group != null && group.keyB64.isNotBlank() ->
                getString(R.string.group_encrypted_banner)
            group != null ->
                getString(R.string.waiting_group_key_banner)
            else -> {
                val contact = Store.contact(this, contactId)
                when {
                    !contact?.securityNotice.isNullOrBlank() ->
                        "⚠️ " + localizedNotice(contact!!)
                    Crypto.hasKeyFor(this, contactId) ->
                        getString(R.string.encrypted_banner)
                    else ->
                        getString(R.string.not_encrypted_banner)
                }
            }
        }
        banner.text = text
        banner.visibility = View.VISIBLE
    }

    /** Stored notice is a marker (or legacy English); show localized. */
    private fun localizedNotice(contact: Contact): String =
        if (contact.securityNotice.isBlank()) ""
        else getString(R.string.security_notice)

    private fun showInfo() {
        val group = group()
        if (group != null) showGroupInfo(group) else showContactInfo()
    }

    private fun showContactInfo() {
        val contact = Store.contact(this, contactId)
        val name = contact?.displayName() ?: Identity.format(contactId)
        val safety = Crypto.safetyNumber(this, contactId)
        val body = buildString {
            append(getString(R.string.mesh_id_line, Identity.format(contactId)) + "\n")
            if (!contact?.about.isNullOrBlank()) append(getString(R.string.about_line, contact!!.about) + "\n")
            append("\n")
            if (safety != null) {
                append(getString(R.string.safety_info, safety, name))
            } else {
                append(getString(R.string.not_encrypted_info, name))
            }
            if (!contact?.securityNotice.isNullOrBlank()) {
                append("\n\n⚠️ " + localizedNotice(contact!!))
            }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(body)
            .setPositiveButton(R.string.ok, null)
        if (!contact?.securityNotice.isNullOrBlank()) {
            builder.setNeutralButton(R.string.dismiss_warning) { _, _ ->
                Store.clearSecurityNotice(this, contactId)
                refresh()
            }
        }
        builder.show()
    }

    private fun showGroupInfo(group: Group) {
        val myId = Identity.myId(this)
        val isCreator = group.creatorId == myId
        val memberLines = group.members.joinToString("\n") { memberId ->
            val label = when {
                memberId == myId -> getString(R.string.you)
                else -> Store.contact(this, memberId)?.displayName()
                    ?: Identity.format(memberId)
            }
            val pending = Store.hasPendingInvite(this, memberId, group.id)
            "• $label (${Identity.format(memberId)})" +
                (if (memberId == group.creatorId) getString(R.string.creator_suffix) else "") +
                (if (pending) getString(R.string.invite_waiting_suffix) else "")
        }
        val actions = mutableListOf<String>()
        if (isCreator && !group.left) {
            actions += getString(R.string.add_member)
            actions += getString(R.string.remove_member)
            actions += getString(R.string.rename_group)
        }
        if (!group.left) actions += getString(R.string.leave_group)
        AlertDialog.Builder(this)
            .setTitle(group.name)
            .setMessage(
                getString(R.string.members_count, group.members.size) + "\n\n$memberLines\n\n" +
                    if (group.keyB64.isNotBlank()) {
                        getString(R.string.group_info_encrypted)
                    } else {
                        getString(R.string.waiting_group_key_creator)
                    }
            )
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.add_member) -> addGroupMember(group)
                    getString(R.string.remove_member) -> removeGroupMember(group)
                    getString(R.string.rename_group) -> renameGroup(group)
                    getString(R.string.leave_group) -> leaveGroup(group)
                }
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun addGroupMember(group: Group) {
        val candidates = Store.contacts(this)
            .filter { !it.blocked && it.id !in group.members }
        if (candidates.isEmpty()) {
            Toast.makeText(this, R.string.no_contacts_to_add, Toast.LENGTH_SHORT).show()
            return
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.add_member)
            .setItems(candidates.map { it.displayName() }.toTypedArray()) { _, which ->
                val member = candidates[which]
                val updated = group.copy(members = group.members + member.id)
                Store.saveGroup(this, updated)
                val sent = MeshEngine.inviteToGroup(updated, member.id)
                updated.members.forEach {
                    if (it != member.id) {
                        MeshEngine.sendGroupUpdate(updated, "add", it)
                    }
                }
                Toast.makeText(
                    this,
                    if (sent) getString(R.string.member_invited, member.displayName())
                    else getString(R.string.invite_queued, member.displayName()),
                    Toast.LENGTH_LONG
                ).show()
                refresh()
            }
            .show()
    }

    private fun removeGroupMember(group: Group) {
        val myId = Identity.myId(this)
        val candidates = group.members.filter { it != myId }
        if (candidates.isEmpty()) return
        val labels = candidates.map {
            Store.contact(this, it)?.displayName() ?: Identity.format(it)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.remove_member)
            .setItems(labels.toTypedArray()) { _, which ->
                val removedId = candidates[which]
                // Rotate the group key so the removed member can't read
                // future messages, then sync remaining members.
                val updated = group.copy(
                    members = group.members - removedId,
                    keyB64 = Crypto.newGroupKeyB64()
                )
                Store.saveGroup(this, updated)
                MeshEngine.sendGroupUpdate(updated, "remove", removedId)
                updated.members.forEach {
                    MeshEngine.sendGroupUpdate(updated, "remove", it, includeKey = true)
                }
                Toast.makeText(this, R.string.member_removed, Toast.LENGTH_SHORT)
                    .show()
                refresh()
            }
            .show()
    }

    private fun renameGroup(group: Group) {
        val input = EditText(this).apply {
            setText(group.name)
            setPadding(48, 32, 48, 32)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.rename_group)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val updated = group.copy(name = name)
                Store.saveGroup(this, updated)
                updated.members.forEach {
                    MeshEngine.sendGroupUpdate(updated, "rename", it)
                }
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun leaveGroup(group: Group) {
        val myId = Identity.myId(this)
        val updated = group.copy(members = group.members - myId, left = true)
        Store.saveGroup(this, updated)
        group.members.forEach {
            if (it != myId) MeshEngine.sendGroupUpdate(updated, "leave", it)
        }
        Toast.makeText(this, getString(R.string.you_left_named, group.name), Toast.LENGTH_SHORT).show()
        finish()
    }

    private fun maybeSendTyping() {
        if (messageInput.text.toString().isBlank()) return
        val now = System.currentTimeMillis()
        if (now - lastTypingSentAt < 3_000L) return
        lastTypingSentAt = now
        val group = group()
        if (group != null) {
            MeshEngine.sendToGroup(group, Wire.typing(), null)
        } else {
            MeshEngine.sendTyping(contactId)
        }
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
        Store.clearUnread(this, chatKey)
        refreshHeader()
        adapter.submit(Store.messages(this, chatKey))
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
            val group = group()
            val sent = if (group != null) {
                MeshEngine.sendToGroup(group, Wire.edit(target.uid, text), null) != null
            } else {
                MeshEngine.sendPayload(contactId, Wire.edit(target.uid, text), null)
            }
            if (!sent) {
                toastTooLong()
                return
            }
            Store.updateMessage(this, chatKey, target.uid) {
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
        val group = group()
        var storedPayload = payload
        val onAir: Boolean
        if (group != null) {
            if (group.left) {
                Toast.makeText(this, R.string.you_left_group, Toast.LENGTH_SHORT).show()
                return
            }
            val envelope = MeshEngine.sendToGroup(group, payload, packetId)
            if (envelope == null) {
                Toast.makeText(
                    this,
                    if (group.keyB64.isBlank()) {
                        getString(R.string.waiting_group_key_send)
                    } else getString(R.string.message_too_long),
                    Toast.LENGTH_LONG
                ).show()
                return
            }
            storedPayload = envelope
            onAir = true
        } else {
            onAir = MeshEngine.sendPayload(contactId, payload, packetId)
            if (!onAir && payload.length > MeshEngine.maxMessageChars()) {
                toastTooLong()
                return
            }
        }
        Store.addMessage(
            this,
            chatKey,
            ChatMessage(
                uid = uid,
                text = text,
                timestamp = System.currentTimeMillis(),
                outgoing = true,
                status = if (onAir) MsgStatus.SENT else MsgStatus.WAITING,
                replyToUid = reply?.uid ?: "",
                replyToText = reply?.text ?: "",
                payload = storedPayload
            )
        )
        messageInput.text.clear()
        clearReplyOrEdit()
        refresh()
    }

    private fun toastTooLong() {
        Toast.makeText(
            this,
            getString(R.string.message_too_long_max, MeshEngine.maxMessageChars()),
            Toast.LENGTH_LONG
        ).show()
    }

    // --------------------------------------------------------- message menu

    private fun showMessageMenu(message: ChatMessage) {
        val reactions = listOf("❤️", "😂", "😮", "😢", "👍", "👎")
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 12)
        }
        val reactionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        container.addView(reactionRow)

        val actions = mutableListOf<String>()
        if (!message.deleted) {
            actions += getString(R.string.reply)
            actions += getString(R.string.copy)
            actions += getString(R.string.forward)
            if (message.outgoing) actions += getString(R.string.edit)
        }
        actions += getString(R.string.delete_for_me)
        if (message.outgoing && !message.deleted) actions += getString(R.string.delete_for_everyone)

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.reply) -> startReply(message)
                    getString(R.string.copy) -> copyText(message.text)
                    getString(R.string.forward) -> forward(message)
                    getString(R.string.edit) -> startEdit(message)
                    getString(R.string.delete_for_me) -> {
                        Store.removeMessage(this, chatKey, message.uid)
                        refresh()
                    }
                    getString(R.string.delete_for_everyone) -> deleteForEveryone(message)
                }
            }
            .create()

        val density = resources.displayMetrics.density
        for (emoji in reactions) {
            val button = TextView(this).apply {
                text = emoji
                textSize = 26f
                gravity = Gravity.CENTER
                setBackgroundResource(R.drawable.bg_glass_circle)
                elevation = 4f * density
                layoutParams = LinearLayout.LayoutParams(
                    (54 * density).toInt(), (54 * density).toInt()
                ).apply {
                    marginStart = (4 * density).toInt()
                    marginEnd = (4 * density).toInt()
                }
                Glass.pressable(this, 0.88f)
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
        val group = group()
        if (group != null) {
            MeshEngine.sendToGroup(group, Wire.reaction(message.uid, newValue), null)
        } else {
            MeshEngine.sendPayload(contactId, Wire.reaction(message.uid, newValue), null)
        }
        Store.updateMessage(this, chatKey, message.uid) {
            it.copy(reactionMine = newValue)
        }
        refresh()
    }

    private fun startReply(message: ChatMessage) {
        replyingTo = message
        editing = null
        val bar = findViewById<View>(R.id.replyBar)
        bar.visibility = View.VISIBLE
        findViewById<TextView>(R.id.replyBarText).text = getString(R.string.replying_to, message.text)
        messageInput.requestFocus()
    }

    private fun startEdit(message: ChatMessage) {
        editing = message
        replyingTo = null
        val bar = findViewById<View>(R.id.replyBar)
        bar.visibility = View.VISIBLE
        findViewById<TextView>(R.id.replyBarText).text = getString(R.string.editing_message)
        messageInput.setText(message.text)
        messageInput.setSelection(messageInput.text.length)
        messageInput.requestFocus()
        updateSendButton()
    }

    private fun deleteForEveryone(message: ChatMessage) {
        val group = group()
        if (group != null) {
            MeshEngine.sendToGroup(group, Wire.delete(message.uid), null)
        } else {
            MeshEngine.sendPayload(contactId, Wire.delete(message.uid), null)
        }
        Store.updateMessage(this, chatKey, message.uid) {
            it.copy(text = "", deleted = true, reactionMine = "", reactionTheirs = "")
        }
        refresh()
    }

    private fun copyText(text: String) {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("message", text))
        Toast.makeText(this, R.string.copied, Toast.LENGTH_SHORT).show()
    }

    private fun forward(message: ChatMessage) {
        val contacts = Store.contacts(this).filter { !it.blocked }
        if (contacts.isEmpty()) {
            Toast.makeText(this, R.string.no_contacts_forward, Toast.LENGTH_SHORT).show()
            return
        }
        val names = contacts.map { it.displayName() }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.forward_to)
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
                    getString(R.string.forwarded_to, target.displayName()),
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
        private val seenUids = HashSet<String>()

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
                holder.dateChip.text = formatTimeLabel(holder.itemView.context, message.timestamp)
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
            // Group chats label incoming bubbles with the sender's name.
            if (!message.outgoing && message.senderName.isNotBlank()) {
                holder.senderName.visibility = View.VISIBLE
                holder.senderName.text = message.senderName
            } else {
                holder.senderName.visibility = View.GONE
            }
            for (child in listOf(
                holder.senderName, holder.quote, holder.text,
                holder.reaction, holder.status
            )) {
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
                message.deleted -> holder.itemView.context.getString(R.string.deleted_message)
                message.edited -> message.text + holder.itemView.context.getString(R.string.edited_suffix)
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
                holder.status.text = when {
                    message.ackedBy.isNotEmpty() ->
                        holder.itemView.context.getString(R.string.delivered_to, message.ackedBy.size)
                    message.status == MsgStatus.WAITING -> holder.itemView.context.getString(R.string.waiting_deliver)
                    message.status == MsgStatus.DELIVERED && message.relayHops > 0 ->
                        holder.itemView.context.getString(
                            R.string.delivered_relays, message.relayHops
                        )
                    message.status == MsgStatus.DELIVERED -> holder.itemView.context.getString(R.string.delivered)
                    message.status == MsgStatus.READ -> holder.itemView.context.getString(R.string.read)
                    else -> holder.itemView.context.getString(R.string.sent)
                }
            } else {
                holder.status.visibility = View.GONE
            }

            Glass.pressable(holder.text, 0.97f)
            holder.text.setOnLongClickListener {
                onLongPress(message)
                true
            }
            // Newest bubble rises in; already-seen ones stay put so
            // scrolling and refreshes never replay the animation.
            val isNew = seenUids.add(message.uid)
            if (isNew && position == messages.lastIndex && messages.size > 1) {
                Glass.entrance(holder.itemView)
            } else {
                holder.itemView.alpha = 1f
                holder.itemView.translationY = 0f
            }
        }

        private fun isSameDay(a: Long, b: Long): Boolean {
            val ca = Calendar.getInstance().apply { timeInMillis = a }
            val cb = Calendar.getInstance().apply { timeInMillis = b }
            return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
                ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
        }

        private fun formatTimeLabel(context: Context, timestamp: Long): String {
            val locale = Settings.locale(context)
            val timeFormat = SimpleDateFormat("h:mm a", locale)
            val now = System.currentTimeMillis()
            if (isSameDay(timestamp, now)) {
                return context.getString(
                    R.string.today_time, timeFormat.format(Date(timestamp))
                )
            }
            val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            if (isSameDay(timestamp, yesterday.timeInMillis)) {
                return context.getString(
                    R.string.yesterday_time, timeFormat.format(Date(timestamp))
                )
            }
            val weekAgo = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -7) }
            return if (timestamp > weekAgo.timeInMillis) {
                SimpleDateFormat("EEE h:mm a", locale).format(Date(timestamp))
            } else {
                SimpleDateFormat("MMM d, h:mm a", locale).format(Date(timestamp))
            }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val dateChip: TextView = view.findViewById(R.id.dateChip)
            val senderName: TextView = view.findViewById(R.id.senderNameText)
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
        const val EXTRA_GROUP_ID = "group_id"
    }
}
