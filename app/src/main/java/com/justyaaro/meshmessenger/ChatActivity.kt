package com.justyaaro.meshmessenger

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.drawable.Drawable
import android.graphics.drawable.GradientDrawable
import android.location.Location
import android.location.LocationListener
import android.location.LocationManager
import android.net.Uri
import android.os.Handler
import android.os.Looper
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
import android.widget.ImageView
import android.widget.ScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.OnBackPressedCallback
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * iMessage-style chat: blue bubbles mine, gray theirs, reactions, replies,
 * edit/delete, forward, typing indicator, and honest delivery states
 * (Waiting / Sent / Delivered / Read) driven only by real acks.
 */
class ChatActivity : SecureActivity() {

    private lateinit var contactId: String
    private var groupId: String? = null
    private var channelId: String? = null

    /** Store key: contact ID, "G:<groupId>" or "C:<channelId>". */
    private val chatKey: String
        get() = channelId?.let { "C:$it" } ?: groupId?.let { "G:$it" }
            ?: contactId
    private fun group(): Group? = groupId?.let { Store.group(this, it) }
    private fun channel(): Channel? =
        channelId?.let { Store.channel(this, it) }
    private lateinit var messagesList: RecyclerView
    private lateinit var messageInput: EditText
    private lateinit var sendButton: ImageButton
    private lateinit var cameraButton: ImageButton
    private lateinit var adapter: MessagesAdapter
    private lateinit var subtitle: TextView

    private var replyingTo: ChatMessage? = null
    private var editing: ChatMessage? = null
    /** Last mic/send state; null until first layout, so no morph then. */
    private var sendButtonHasText: Boolean? = null
    private var lastTypingSentAt = 0L
    private var lastDraftSavedAt = 0L

    private val voiceRecorder by lazy { MediaTools.VoiceRecorder(this) }
    private val voicePlayer by lazy { MediaTools.VoicePlayer(this) }
    private var pendingLocationAction: ((Location?) -> Unit)? = null
    private var locationListener: LocationListener? = null
    private val mainHandler = Handler(Looper.getMainLooper())

    private val photoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) preparePhoto(uri)
        }
    private val cameraLauncher =
        registerForActivityResult(
            ActivityResultContracts.TakePicturePreview()
        ) { bitmap: Bitmap? ->
            if (bitmap != null) prepareCameraPhoto(bitmap)
        }
    private val audioPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            if (granted) showVoiceDialog()
            else Toast.makeText(
                this, R.string.voice_permission_needed, Toast.LENGTH_LONG
            ).show()
        }
    private val locationPermissionLauncher =
        registerForActivityResult(
            ActivityResultContracts.RequestPermission()
        ) { granted ->
            val action = pendingLocationAction
            pendingLocationAction = null
            if (granted) {
                fetchLocation { location -> action?.invoke(location) }
            } else {
                Toast.makeText(
                    this, R.string.location_permission_needed,
                    Toast.LENGTH_LONG
                ).show()
                action?.invoke(null)
            }
        }

    private val refreshListener: () -> Unit = { refresh() }

    // Phase 4 design state.
    private var auroraAnimator: Glass.AuroraAnimator? = null
    private var resumed = false
    private val activityListener: (String, Boolean) -> Unit =
        { _, _ ->
            auroraAnimator?.setActivity(
                MeshEngine.neighbourCount(), MeshEngine.packetsLastMinute()
            )
        }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_chat)

        groupId = intent.getStringExtra(EXTRA_GROUP_ID)
        channelId = intent.getStringExtra(EXTRA_CHANNEL_ID)
        contactId = intent.getStringExtra(EXTRA_CONTACT_ID)
            ?: groupId
            ?: channelId
            ?: run {
                finish()
                return
            }
        // Per-chat wallpaper/theme (Phase 4) behind the glass.
        auroraAnimator = Glass.AuroraAnimator(
            this,
            Glass.applyAurora(
                this, subtle = true, theme = Store.chatTheme(this, chatKey)
            )
        )
        // Glass focusing in: brief RenderEffect blur pulse (API 31+).
        window.decorView.post { Glass.blurPulse(window.decorView) }
        onBackPressedDispatcher.addCallback(
            this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finish()
                    Glass.closeTransition(this@ChatActivity)
                }
            }
        )
        findViewById<View>(R.id.themeButton).setOnClickListener {
            showThemePicker()
        }
        Glass.pressable(findViewById(R.id.themeButton), 0.9f)
        findViewById<View>(R.id.chatHeaderCenter).setOnClickListener { showInfo() }
        findViewById<View>(R.id.securityBanner).setOnClickListener { showInfo() }
        Glass.pressable(findViewById(R.id.chatHeaderCenter), 0.96f)
        Glass.pressable(findViewById(R.id.backButton), 0.94f)
        subtitle = findViewById(R.id.chatSubtitle)
        findViewById<View>(R.id.backButton).setOnClickListener {
            finish()
            Glass.closeTransition(this)
        }

        adapter = MessagesAdapter(
            onLongPress = { message -> showMessageMenu(message) },
            onTap = { message -> onMessageTap(message) }
        )
        messagesList = findViewById(R.id.messagesList)
        messagesList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesList.adapter = adapter

        messageInput = findViewById(R.id.messageInput)
        // Restore this chat's draft (Phase 3) before wiring watchers.
        val draft = Store.draft(this, chatKey)
        if (draft.isNotEmpty()) {
            messageInput.setText(draft)
            messageInput.setSelection(draft.length)
        }
        val attachButton = findViewById<View>(R.id.attachButton)
        Glass.pressable(attachButton, 0.88f)
        attachButton.setOnClickListener { showAttachmentSheet() }
        val emojiButton = findViewById<View>(R.id.emojiButton)
        Glass.pressable(emojiButton, 0.88f)
        emojiButton.setOnClickListener { showEmojiPicker() }
        cameraButton = findViewById(R.id.cameraButton)
        Glass.pressable(cameraButton, 0.88f)
        cameraButton.setOnClickListener {
            if (canPost()) cameraLauncher.launch(null)
        }
        sendButton = findViewById(R.id.sendButton)
        Glass.pressable(sendButton, 0.88f)
        sendButton.setOnClickListener {
            // WhatsApp behaviour: mic when empty, send when typing.
            if (messageInput.text.toString().trim().isEmpty()) {
                if (canPost()) startVoiceNote()
            } else {
                send()
            }
        }
        updateSendButton()
        messageInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                updateSendButton()
                maybeSendTyping()
                // Persist the draft (throttled; onPause saves the rest).
                val now = System.currentTimeMillis()
                if (editing == null && now - lastDraftSavedAt > 1_000L) {
                    lastDraftSavedAt = now
                    Store.setDraft(
                        this@ChatActivity, chatKey,
                        messageInput.text.toString()
                    )
                }
            }
        })
        findViewById<View>(R.id.replyBarCancel).setOnClickListener { clearReplyOrEdit() }
        refreshHeader()
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        MeshEngine.openChatId = chatKey
        MeshEngine.listeners.add(refreshListener)
        MeshEngine.activityListeners.add(activityListener)
        auroraAnimator?.setActivity(
            MeshEngine.neighbourCount(), MeshEngine.packetsLastMinute()
        )
        auroraAnimator?.start()
        refresh()
        if (groupId == null && channelId == null) {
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
        resumed = false
        if (MeshEngine.openChatId == chatKey) MeshEngine.openChatId = null
        MeshEngine.listeners.remove(refreshListener)
        MeshEngine.activityListeners.remove(activityListener)
        auroraAnimator?.stop()
        if (editing == null && ::messageInput.isInitialized) {
            Store.setDraft(this, chatKey, messageInput.text.toString())
        }
        voicePlayer.stop()
        if (voiceRecorder.isRecording) voiceRecorder.cancel()
        stopLocationUpdates()
        super.onPause()
    }

    private fun refreshHeader() {
        val channel = channel()
        if (channel != null) {
            findViewById<TextView>(R.id.chatTitle).text = channel.name
            Avatar.bind(findViewById(R.id.chatAvatar), channel.name, channel.id)
            subtitle.text = getString(R.string.channel_subtitle) +
                if (channel.subscribed && !channel.mine) {
                    " · " + getString(R.string.channel_subscribe)
                } else ""
            messageInput.hint = if (channel.mine) {
                getString(R.string.message_hint)
            } else {
                getString(R.string.channel_read_only)
            }
            updateBanner()
            return
        }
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
        val channel = channel()
        val text = when {
            channel != null -> getString(R.string.channel_create_desc)
            group != null && group.keyB64.isNotBlank() ->
                getString(R.string.group_encrypted_banner)
            group != null ->
                getString(R.string.waiting_group_key_banner)
            else -> {
                val contact = Store.contact(this, contactId)
                when {
                    !contact?.securityNotice.isNullOrBlank() ->
                        "⚠️ " + localizedNotice(contact!!)
                    contact?.verified == true ->
                        getString(R.string.verified_banner)
                    Crypto.hasKeyFor(this, contactId) ->
                        getString(R.string.encrypted_banner)
                    else ->
                        getString(R.string.not_encrypted_banner)
                }
            }
        }
        val timer = Store.disappearTimer(this, chatKey)
        banner.text = text +
            if (timer > 0L) {
                " · " + getString(
                    R.string.disappearing_banner,
                    SecurityUi.disappearLabel(this, timer)
                )
            } else ""
        banner.visibility = View.VISIBLE
    }

    /** Stored notice is a marker (or legacy English); show localized. */
    private fun localizedNotice(contact: Contact): String =
        if (contact.securityNotice.isBlank()) ""
        else getString(R.string.security_notice)

    /**
     * Per-chat theme + bubble style picker (Phase 4). Applies live:
     * wallpaper aurora repaints, bubbles recolor, choice is stored
     * per chat in Store (bubble style is global in Settings). Local
     * only — the other phone keeps its own look.
     */
    private fun showThemePicker() {
        val density = resources.displayMetrics.density
        fun dp(value: Int): Int = (value * density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(20), dp(8), dp(20), dp(12))
        }
        column.addView(TextView(this).apply {
            text = getString(R.string.chat_theme_desc)
            textSize = 14f
            setTextColor(
                ContextCompat.getColor(
                    this@ChatActivity, R.color.ios_secondary_label
                )
            )
            setPadding(0, 0, 0, dp(10))
        })

        val themeChecks = mutableListOf<TextView>()
        val styleChecks = mutableListOf<TextView>()
        fun refreshChecks() {
            val currentTheme = Store.chatTheme(this, chatKey)
            ChatTheme.values().forEachIndexed { index, theme ->
                themeChecks[index].text =
                    if (theme == currentTheme) "✓" else ""
            }
            val currentStyle = Settings.bubbleStyle(this)
            BubbleStyle.values().forEachIndexed { index, style ->
                styleChecks[index].text =
                    if (style == currentStyle) "✓" else ""
            }
        }
        fun pickerRow(
            label: String, swatch: Drawable?, onPick: () -> Unit
        ): View {
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                isClickable = true
                isFocusable = true
                contentDescription = label
                setBackgroundResource(R.drawable.bg_glass_row)
                elevation = dp(3).toFloat()
                setPadding(dp(14), dp(10), dp(14), dp(10))
                layoutParams = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.MATCH_PARENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(8) }
                Glass.pressable(this, 0.98f)
                setOnClickListener {
                    Haptics.perform(this, Haptics.Kind.TAB)
                    onPick()
                    refreshChecks()
                }
            }
            if (swatch != null) {
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(dp(44), dp(44))
                    background = swatch
                    contentDescription = null
                })
            }
            row.addView(TextView(this).apply {
                text = label
                textSize = 17f
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity, R.color.ios_label
                    )
                )
                layoutParams = LinearLayout.LayoutParams(
                    0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(14) }
            })
            val check = TextView(this).apply {
                textSize = 19f
                setTypeface(null, Typeface.BOLD)
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity, R.color.ios_blue
                    )
                )
                minWidth = dp(28)
                gravity = Gravity.CENTER
            }
            row.addView(check)
            // Caller records the check view for refreshChecks().
            row.tag = check
            return row
        }

        val themeNames = mapOf(
            ChatTheme.AURORA to R.string.theme_aurora,
            ChatTheme.OCEAN to R.string.theme_ocean,
            ChatTheme.SUNSET to R.string.theme_sunset,
            ChatTheme.FOREST to R.string.theme_forest,
            ChatTheme.VIOLET to R.string.theme_violet,
            ChatTheme.ROSE to R.string.theme_rose,
            ChatTheme.MONO to R.string.theme_mono
        )
        for (theme in ChatTheme.values()) {
            val blobs = theme.blobs(Glass.isDark(this))
            val swatchBase = GradientDrawable(
                GradientDrawable.Orientation.TL_BR,
                intArrayOf(blobs[0], blobs[1], theme.accentEnd)
            ).apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(14).toFloat()
                setStroke(dp(1), 0x59FFFFFF)
            }
            val swatch = Glass.glassLayers(
                swatchBase,
                FloatArray(8) { dp(14).toFloat() },
                resources.displayMetrics.density,
                Glass.isDark(this)
            )
            val row = pickerRow(getString(themeNames.getValue(theme)), swatch) {
                Store.setChatTheme(this, chatKey, theme)
                auroraAnimator?.stop()
                auroraAnimator = Glass.AuroraAnimator(
                    this,
                    Glass.applyAurora(this, subtle = true, theme = theme)
                )
                auroraAnimator?.setActivity(
                    MeshEngine.neighbourCount(),
                    MeshEngine.packetsLastMinute()
                )
                if (resumed) auroraAnimator?.start()
                refresh()
            }
            themeChecks.add(row.tag as TextView)
            column.addView(row)
        }

        column.addView(TextView(this).apply {
            text = getString(R.string.bubble_style)
            textSize = 13f
            letterSpacing = 0.06f
            setTextColor(
                ContextCompat.getColor(
                    this@ChatActivity, R.color.ios_secondary_label
                )
            )
            setPadding(dp(4), dp(14), 0, dp(8))
        })
        val styleNames = mapOf(
            BubbleStyle.GLASS to R.string.bubble_style_glass,
            BubbleStyle.GRADIENT to R.string.bubble_style_gradient,
            BubbleStyle.SOLID to R.string.bubble_style_solid
        )
        for (style in BubbleStyle.values()) {
            val row = pickerRow(getString(styleNames.getValue(style)), null) {
                Settings.setBubbleStyle(this, style)
                refresh()
            }
            styleChecks.add(row.tag as TextView)
            column.addView(row)
        }
        refreshChecks()

        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.chat_theme)
            .setView(ScrollView(this).apply { addView(column) })
            .setNegativeButton(R.string.close, null)
            .show()
        Glass.blurBehind(dialog)
    }

    private fun showInfo() {
        val channel = channel()
        val group = group()
        when {
            channel != null -> showChannelInfo(channel)
            group != null -> showGroupInfo(group)
            else -> showContactInfo()
        }
    }

    private fun showChannelInfo(channel: Channel) {
        val ownerLabel = if (channel.mine) {
            getString(R.string.you)
        } else {
            Store.contact(this, channel.ownerId)?.displayName()
                ?: Identity.format(channel.ownerId)
        }
        val actions = mutableListOf<String>()
        if (!channel.mine) {
            actions += if (channel.subscribed) {
                getString(R.string.channel_unsubscribe)
            } else {
                getString(R.string.channel_subscribe)
            }
        }
        actions += getString(R.string.channel_delete)
        AlertDialog.Builder(this)
            .setTitle(channel.name)
            .setMessage(
                getString(R.string.channel_owner_line, ownerLabel) +
                    "\n\n" + getString(R.string.channel_create_desc)
            )
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.channel_subscribe) -> {
                        Store.updateChannel(this, channel.id) {
                            it.copy(subscribed = true)
                        }
                        Toast.makeText(
                            this, R.string.channel_subscribed,
                            Toast.LENGTH_SHORT
                        ).show()
                        refresh()
                    }
                    getString(R.string.channel_unsubscribe) -> {
                        Store.updateChannel(this, channel.id) {
                            it.copy(subscribed = false)
                        }
                        Toast.makeText(
                            this, R.string.channel_unsubscribed,
                            Toast.LENGTH_SHORT
                        ).show()
                        refresh()
                    }
                    getString(R.string.channel_delete) -> {
                        Store.deleteChannel(this, channel.id)
                        finish()
                    }
                }
            }
            .setNegativeButton(R.string.close, null)
            .show()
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
            if (contact?.verified == true) {
                append("\n\n" + getString(R.string.verified_line))
            }
            append(
                "\n\n" + getString(
                    R.string.disappearing_line,
                    SecurityUi.disappearLabel(
                        this@ChatActivity,
                        Store.disappearTimer(this@ChatActivity, contactId)
                    )
                )
            )
            if (!contact?.securityNotice.isNullOrBlank()) {
                append("\n\n⚠️ " + localizedNotice(contact!!))
            }
        }
        val builder = AlertDialog.Builder(this)
            .setTitle(name)
            .setMessage(body)
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.disappearing_messages) { _, _ ->
                pickDisappearingTimer()
            }
        when {
            !contact?.securityNotice.isNullOrBlank() ->
                builder.setNeutralButton(R.string.dismiss_warning) { _, _ ->
                    // Acknowledging a key change is explicit: the
                    // warning stays until the user taps this.
                    Store.clearSecurityNotice(this, contactId)
                    refresh()
                }
            safety != null && contact?.verified != true ->
                builder.setNeutralButton(R.string.mark_verified) { _, _ ->
                    Store.setVerified(this, contactId, true)
                    refresh()
                }
            safety != null ->
                builder.setNeutralButton(R.string.remove_verification) { _, _ ->
                    Store.setVerified(this, contactId, false)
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
        if (!group.left) actions += getString(R.string.disappearing_messages)
        if (!group.left) actions += getString(R.string.leave_group)
        AlertDialog.Builder(this)
            .setTitle(group.name)
            .setMessage(
                getString(R.string.members_count, group.members.size) + "\n\n$memberLines\n\n" +
                    getString(
                        R.string.disappearing_line,
                        SecurityUi.disappearLabel(this, group.disappearSeconds)
                    ) + "\n\n" +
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
                    getString(R.string.disappearing_messages) ->
                        pickDisappearingTimer()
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
        if (channelId != null) return
        val group = group()
        if (group != null) {
            MeshEngine.sendToGroup(group, Wire.typing(), null)
        } else {
            MeshEngine.sendTyping(contactId)
        }
    }

    private fun updateSendButton() {
        val hasText = messageInput.text.toString().trim().isNotEmpty()
        // Mic <-> send morph, camera hides while typing (WhatsApp).
        // This runs on every keystroke, so only a real state change
        // swaps the icon and plays the morph; re-typing inside the
        // same state must not restart anything.
        val changed = sendButtonHasText != null &&
            sendButtonHasText != hasText
        sendButtonHasText = hasText
        sendButton.setImageResource(
            if (hasText) R.drawable.ic_arrow_up else R.drawable.ic_mic
        )
        if (changed && !Glass.reducedMotion(this)) {
            sendButton.animate().cancel()
            sendButton.scaleX = 0.85f
            sendButton.scaleY = 0.85f
            sendButton.animate().scaleX(1f).scaleY(1f)
                .setStartDelay(0).setDuration(140)
                .setInterpolator(Glass.spring).start()
        }
        sendButton.contentDescription = getString(
            if (hasText) R.string.send else R.string.voice_label
        )
        sendButton.isEnabled = true
        if (::cameraButton.isInitialized) {
            cameraButton.visibility =
                if (hasText) View.GONE else View.VISIBLE
        }
    }

    /** False (with a toast) when this chat is a read-only channel. */
    private fun canPost(): Boolean {
        val channel = channel()
        if (channel != null && !channel.mine) {
            Toast.makeText(
                this, R.string.channel_read_only, Toast.LENGTH_SHORT
            ).show()
            return false
        }
        return true
    }

    private fun startVoiceNote() {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.RECORD_AUDIO
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            showVoiceDialog()
        } else {
            audioPermissionLauncher.launch(Manifest.permission.RECORD_AUDIO)
        }
    }

    /** Emoji grid that inserts into the message box, WhatsApp-style. */
    private fun showEmojiPicker() {
        val emojis = listOf(
            "😀", "😂", "🤣", "😊", "😍", "😘", "😎", "🤔",
            "😴", "😭", "😡", "🥳", "😇", "🤗", "🙏", "👍",
            "👎", "👏", "🔥", "❤️", "💯", "🎉", "👀", "💀",
            "😅", "😉", "🙂", "😌", "🥺", "😤", "🤯", "🫡"
        )
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(14), dp(10), dp(14), dp(6))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.emoji_label)
            .setView(column)
            .setPositiveButton(R.string.done, null)
            .create()
        emojis.chunked(8).forEach { rowEmojis ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            rowEmojis.forEach { emoji ->
                row.addView(TextView(this).apply {
                    text = emoji
                    textSize = 26f
                    gravity = Gravity.CENTER
                    background = getDrawable(
                        android.R.drawable.list_selector_background
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        0, dp(48), 1f
                    )
                    setOnClickListener {
                        val start = messageInput.selectionStart
                            .coerceAtLeast(0)
                        val end = messageInput.selectionEnd
                            .coerceAtLeast(start)
                        messageInput.text.replace(start, end, emoji)
                        messageInput.requestFocus()
                    }
                })
            }
            column.addView(row)
        }
        dialog.show()
        Glass.blurBehind(dialog)
    }

    /**
     * Per-chat disappearing timer: stored locally and sent to the
     * other side (pairwise-encrypted, or group-key encrypted for a
     * group) so both phones expire the same messages. The timer also
     * rides with every message, so a missed control payload heals on
     * the next message.
     */
    private fun pickDisappearingTimer() {
        SecurityUi.showDisappearPicker(
            this, Store.disappearTimer(this, chatKey)
        ) { seconds ->
            Store.setDisappearTimer(this, chatKey, seconds)
            val group = group()
            if (group != null) {
                MeshEngine.sendToGroup(group, Wire.disappear(seconds), null)
            } else {
                MeshEngine.sendPayload(contactId, Wire.disappear(seconds), null)
            }
            Toast.makeText(
                this,
                getString(
                    R.string.disappearing_set,
                    SecurityUi.disappearLabel(this, seconds)
                ),
                Toast.LENGTH_SHORT
            ).show()
            refresh()
        }
    }

    private fun refresh() {
        Store.purgeExpired(this)
        Store.clearUnread(this, chatKey)
        refreshHeader()
        adapter.theme = Store.chatTheme(this, chatKey)
        adapter.bubbleStyle = Settings.bubbleStyle(this)
        auroraAnimator?.setActivity(
            MeshEngine.neighbourCount(), MeshEngine.packetsLastMinute()
        )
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
        val disappearSeconds = Store.disappearTimer(this, chatKey)
        val payload = Wire.message(
            uid = uid,
            replyToUid = reply?.uid ?: "",
            replyToText = reply?.let { previewText(it) } ?: "",
            text = text,
            disappearSeconds = disappearSeconds
        )
        val group = group()
        val channel = channel()
        var storedPayload = payload
        val onAir: Boolean
        if (channel != null) {
            if (!channel.mine) {
                Toast.makeText(
                    this, R.string.channel_read_only, Toast.LENGTH_SHORT
                ).show()
                return
            }
            onAir = MeshEngine.sendChannelAnnouncement(
                channel, payload, alsoToContacts = true
            )
        } else if (group != null) {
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
        val sentAt = System.currentTimeMillis()
        Store.addMessage(
            this,
            chatKey,
            ChatMessage(
                uid = uid,
                text = text,
                timestamp = sentAt,
                outgoing = true,
                status = if (onAir) MsgStatus.SENT else MsgStatus.WAITING,
                replyToUid = reply?.uid ?: "",
                replyToText = reply?.let { previewText(it) } ?: "",
                payload = storedPayload,
                expiresAt = Disappearing.expiresAt(sentAt, disappearSeconds),
                kind = if (channel != null) MsgKind.CHANNEL
                else MsgKind.TEXT
            )
        )
        Store.setDraft(this, chatKey, "")
        messageInput.text.clear()
        clearReplyOrEdit()
        Haptics.perform(sendButton, Haptics.Kind.SEND)
        refresh()
    }


    /** Short human preview of any message kind (quotes, lists, search). */
    private fun previewText(message: ChatMessage): String = when {
        message.deleted -> getString(R.string.deleted_message)
        message.kind == MsgKind.PHOTO ->
            message.text.ifBlank { getString(R.string.photo_label) }
        message.kind == MsgKind.VOICE -> getString(R.string.voice_label)
        message.kind == MsgKind.LOCATION -> getString(R.string.location_label)
        message.kind == MsgKind.CONTACT ->
            getString(R.string.contact_card_label, message.text)
        message.kind == MsgKind.POLL ->
            getString(R.string.poll_label, message.text)
        message.kind == MsgKind.SOS ->
            getString(R.string.sos_notification, message.text)
        else -> message.text
    }

    /**
     * Dispatches one small rich payload to this chat (direct/group/
     * channel) and stores the outgoing copy. Returns false when the
     * payload cannot go on air (too long / read-only channel).
     */
    private fun sendRich(
        kind: String, text: String, extra: String, payload: String,
        uid: String
    ): Boolean {
        val group = group()
        val channel = channel()
        var storedPayload = payload
        val onAir: Boolean
        when {
            channel != null -> {
                if (!channel.mine) {
                    Toast.makeText(
                        this, R.string.channel_read_only, Toast.LENGTH_SHORT
                    ).show()
                    return false
                }
                onAir = MeshEngine.sendChannelAnnouncement(
                    channel, payload, alsoToContacts = true
                )
            }
            group != null -> {
                if (group.left) {
                    Toast.makeText(
                        this, R.string.you_left_group, Toast.LENGTH_SHORT
                    ).show()
                    return false
                }
                val envelope = MeshEngine.sendToGroup(group, payload, null)
                if (envelope == null) {
                    toastTooLong()
                    return false
                }
                storedPayload = envelope
                onAir = true
            }
            else -> {
                onAir = MeshEngine.sendPayload(contactId, payload, null)
                if (!onAir) {
                    toastTooLong()
                    return false
                }
            }
        }
        val sentAt = System.currentTimeMillis()
        val disappearSeconds = if (channel != null) 0L
        else Store.disappearTimer(this, chatKey)
        Store.addMessage(
            this, chatKey,
            ChatMessage(
                uid = uid, text = text, timestamp = sentAt, outgoing = true,
                status = if (onAir) MsgStatus.SENT else MsgStatus.WAITING,
                payload = storedPayload, kind = kind, extra = extra,
                expiresAt = Disappearing.expiresAt(sentAt, disappearSeconds)
            )
        )
        warnIfOldVersion()
        Haptics.perform(sendButton, Haptics.Kind.SEND)
        refresh()
        return true
    }

    private fun warnIfOldVersion() {
        if (groupId != null || channelId != null) return
        val caps = Store.contact(this, contactId)?.caps ?: return
        if (caps.isNotBlank() && "m3" !in caps.split(",")) {
            Toast.makeText(
                this, R.string.media_old_version, Toast.LENGTH_LONG
            ).show()
        }
    }

    private fun sendMediaMessage(
        kind: String, mediaB64: String, previewB64: String,
        durationMs: Long, caption: String
    ) {
        val group = group()
        val channel = channel()
        if (channel != null && !channel.mine) {
            Toast.makeText(
                this, R.string.channel_read_only, Toast.LENGTH_SHORT
            ).show()
            return
        }
        if (group != null && group.left) {
            Toast.makeText(this, R.string.you_left_group, Toast.LENGTH_SHORT)
                .show()
            return
        }
        if (group != null && group.keyB64.isBlank()) {
            Toast.makeText(
                this, R.string.waiting_group_key_send, Toast.LENGTH_LONG
            ).show()
            return
        }
        val (uid, _) = Wire.newUid(Identity.myId(this))
        val disappearSeconds = if (channel != null) 0L
        else Store.disappearTimer(this, chatKey)
        val started = MeshEngine.sendMediaChunks(
            recipientId = contactId, group = group, channel = channel,
            uid = uid, kind = kind, mediaB64 = mediaB64,
            previewB64 = previewB64, durationMs = durationMs,
            caption = caption, disappearSeconds = disappearSeconds
        )
        if (!started) {
            Toast.makeText(
                this, R.string.media_legacy_phone, Toast.LENGTH_LONG
            ).show()
            return
        }
        val sentAt = System.currentTimeMillis()
        Store.addMessage(
            this, chatKey,
            ChatMessage(
                uid = uid,
                text = caption.ifBlank {
                    if (kind == MsgKind.PHOTO) {
                        getString(R.string.photo_label)
                    } else {
                        getString(R.string.voice_label)
                    }
                },
                timestamp = sentAt, outgoing = true,
                status = MsgStatus.SENT, kind = kind,
                mediaB64 = mediaB64,
                extra = JSONObject()
                    .put("durationMs", durationMs).toString(),
                expiresAt = Disappearing.expiresAt(sentAt, disappearSeconds)
            )
        )
        Toast.makeText(
            this, R.string.media_sending_note, Toast.LENGTH_LONG
        ).show()
        warnIfOldVersion()
        refresh()
    }

    // ------------------------------------------------ attachment sheet

    private fun showAttachmentSheet() {
        if (!canPost()) return
        val channel = channel()
        val density = resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        // WhatsApp-style grid of coloured glass tiles, 4 per row.
        data class Tile(
            val icon: Int, val tileBg: Int,
            val label: String, val action: () -> Unit
        )
        val tiles = mutableListOf(
            Tile(
                R.drawable.ic_gallery, R.drawable.bg_feature_tile_blue,
                getString(R.string.attach_gallery)
            ) { photoLauncher.launch("image/*") },
            Tile(
                R.drawable.ic_camera_white, R.drawable.bg_feature_tile_pink,
                getString(R.string.camera_label)
            ) { cameraLauncher.launch(null) },
            Tile(
                R.drawable.ic_location_pin, R.drawable.bg_feature_tile_teal,
                getString(R.string.attach_location)
            ) {
                withLocation { location ->
                    if (location == null) {
                        Toast.makeText(
                            this, R.string.location_failed,
                            Toast.LENGTH_LONG
                        ).show()
                    } else {
                        confirmSendLocation(location)
                    }
                }
            },
            Tile(
                R.drawable.ic_contact_card, R.drawable.bg_feature_tile_purple,
                getString(R.string.attach_contact)
            ) { pickContactCard() }
        )
        if (channel == null) {
            tiles += Tile(
                R.drawable.ic_poll, R.drawable.bg_feature_tile_orange,
                getString(R.string.attach_poll)
            ) { showPollCreator() }
        }
        tiles += Tile(
            R.drawable.ic_sticker, R.drawable.bg_feature_tile_green,
            getString(R.string.attach_sticker)
        ) { showStickerPicker() }
        if (channel == null) {
            tiles += Tile(
                R.drawable.ic_schedule, R.drawable.bg_feature_tile_blue,
                getString(R.string.attach_schedule)
            ) { showScheduler() }
        }
        tiles += Tile(
            R.drawable.ic_sos, R.drawable.bg_feature_tile_red,
            getString(R.string.attach_sos)
        ) { showSosDialog() }

        val sheet = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = getDrawable(R.drawable.bg_sheet)
            setPadding(dp(18), dp(12), dp(18), dp(20))
        }
        // Grabber, like a real bottom sheet.
        sheet.addView(View(this).apply {
            background = getDrawable(R.drawable.bg_grabber)
            layoutParams = LinearLayout.LayoutParams(dp(44), dp(5)).apply {
                gravity = Gravity.CENTER_HORIZONTAL
                bottomMargin = dp(16)
            }
        })
        val dialog = AlertDialog.Builder(this)
            .setView(sheet)
            .create()
        tiles.chunked(4).forEach { rowTiles ->
            val row = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            rowTiles.forEach { tile ->
                val cell = LinearLayout(this).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    layoutParams = LinearLayout.LayoutParams(
                        0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                    ).apply { bottomMargin = dp(16) }
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        dialog.dismiss()
                        tile.action()
                    }
                }
                cell.addView(ImageView(this).apply {
                    setImageResource(tile.icon)
                    background = getDrawable(tile.tileBg)
                    elevation = dp(4).toFloat()
                    setPadding(dp(15), dp(15), dp(15), dp(15))
                    contentDescription = tile.label
                    layoutParams = LinearLayout.LayoutParams(dp(58), dp(58))
                })
                cell.addView(TextView(this).apply {
                    text = tile.label
                    textSize = 12.5f
                    gravity = Gravity.CENTER
                    maxLines = 2
                    setTextColor(
                        ContextCompat.getColor(
                            this@ChatActivity, R.color.ios_label
                        )
                    )
                    layoutParams = LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.MATCH_PARENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply { topMargin = dp(7) }
                })
                Glass.pressable(cell, 0.92f)
                row.addView(cell)
            }
            // Keep a short last row left-aligned at the same tile size.
            repeat(4 - rowTiles.size) {
                row.addView(View(this).apply {
                    layoutParams = LinearLayout.LayoutParams(0, 1, 1f)
                })
            }
            sheet.addView(row)
        }
        dialog.show()
        Glass.blurBehind(dialog)
        // Sit at the bottom like WhatsApp's attach sheet.
        dialog.window?.apply {
            setBackgroundDrawableResource(android.R.color.transparent)
            setGravity(Gravity.BOTTOM)
            attributes = attributes.apply {
                width = (resources.displayMetrics.widthPixels * 0.96f).toInt()
                y = dp(10)
            }
        }
    }

    private fun preparePhoto(uri: Uri) {
        Toast.makeText(
            this, R.string.media_sending_note, Toast.LENGTH_SHORT
        ).show()
        Thread {
            val compressed = MediaTools.compressPhoto(this, uri)
            runOnUiThread { confirmPhoto(compressed) }
        }.start()
    }

    private fun prepareCameraPhoto(bitmap: Bitmap) {
        Toast.makeText(
            this, R.string.media_sending_note, Toast.LENGTH_SHORT
        ).show()
        Thread {
            val compressed = MediaTools.compressBitmap(bitmap)
            runOnUiThread { confirmPhoto(compressed) }
        }.start()
    }

    private fun confirmPhoto(compressed: MediaTools.CompressedPhoto?) {
        if (isFinishing || isDestroyed) return
        if (compressed == null) {
            Toast.makeText(
                this, R.string.photo_too_big, Toast.LENGTH_LONG
            ).show()
            return
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        MediaTools.decodeB64Image(compressed.previewB64)?.let {
            container.addView(ImageView(this).apply {
                setImageBitmap(it)
                adjustViewBounds = true
                maxHeight = 420
            })
        }
        val captionInput = EditText(this).apply {
            hint = getString(R.string.photo_caption_hint)
        }
        container.addView(captionInput)
        AlertDialog.Builder(this)
            .setTitle(R.string.attach_photo)
            .setView(container)
            .setPositiveButton(R.string.send) { _, _ ->
                sendMediaMessage(
                    MsgKind.PHOTO, compressed.jpegB64,
                    compressed.previewB64, 0L,
                    captionInput.text.toString().trim()
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showVoiceDialog() {
        val status = TextView(this).apply {
            text = getString(R.string.voice_tap_record)
            setPadding(48, 32, 48, 8)
            textSize = 16f
        }
        var tick: Runnable? = null
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.attach_voice)
            .setView(status)
            .setPositiveButton(R.string.voice_record, null)
            .setNegativeButton(R.string.cancel) { _, _ ->
                voiceRecorder.cancel()
            }
            .setOnDismissListener {
                tick?.let { mainHandler.removeCallbacks(it) }
            }
            .create()
        dialog.setOnShowListener {
            val button = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
            button.setOnClickListener {
                if (!voiceRecorder.isRecording) {
                    if (!voiceRecorder.start()) {
                        Toast.makeText(
                            this, R.string.voice_failed, Toast.LENGTH_LONG
                        ).show()
                        dialog.dismiss()
                        return@setOnClickListener
                    }
                    button.text = getString(R.string.voice_stop_send)
                    tick = object : Runnable {
                        override fun run() {
                            if (!voiceRecorder.isRecording) return
                            status.text = getString(
                                R.string.voice_recording,
                                MediaTools.formatDuration(
                                    voiceRecorder.elapsedMs()
                                )
                            )
                            if (voiceRecorder.elapsedMs() >=
                                MediaChunks.MAX_VOICE_MS
                            ) {
                                button.performClick()
                                return
                            }
                            mainHandler.postDelayed(this, 250L)
                        }
                    }
                    mainHandler.post(tick!!)
                } else {
                    val recorded = voiceRecorder.stop()
                    dialog.dismiss()
                    if (recorded == null) {
                        Toast.makeText(
                            this, R.string.voice_failed, Toast.LENGTH_LONG
                        ).show()
                    } else {
                        sendMediaMessage(
                            MsgKind.VOICE, recorded.first, "",
                            recorded.second, ""
                        )
                    }
                }
            }
        }
        dialog.show()
    }

    // -------------------------------------------------------- location

    /** Runs [action] with a fix, or null when denied/unavailable. */
    private fun withLocation(action: (Location?) -> Unit) {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) == PackageManager.PERMISSION_GRANTED
        ) {
            fetchLocation(action)
        } else {
            pendingLocationAction = action
            locationPermissionLauncher.launch(
                Manifest.permission.ACCESS_FINE_LOCATION
            )
        }
    }

    private fun fetchLocation(action: (Location?) -> Unit) {
        val manager = getSystemService(Context.LOCATION_SERVICE)
            as? LocationManager
        if (manager == null) {
            action(null)
            return
        }
        var delivered = false
        fun deliver(location: Location?) {
            if (delivered) return
            delivered = true
            stopLocationUpdates()
            action(location)
        }
        try {
            val providers = listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).filter { provider ->
                try {
                    manager.isProviderEnabled(provider)
                } catch (e: Exception) {
                    false
                }
            }
            var best: Location? = null
            for (provider in providers) {
                val last = try {
                    manager.getLastKnownLocation(provider)
                } catch (e: SecurityException) {
                    null
                }
                if (last != null &&
                    System.currentTimeMillis() - last.time < 5 * 60_000L &&
                    (best == null || last.time > best.time)
                ) {
                    best = last
                }
            }
            if (best != null) {
                deliver(best)
                return
            }
            if (providers.isEmpty()) {
                deliver(null)
                return
            }
            Toast.makeText(
                this, R.string.location_finding, Toast.LENGTH_SHORT
            ).show()
            val listener = object : LocationListener {
                override fun onLocationChanged(location: Location) {
                    deliver(location)
                }
                @Deprecated("Deprecated in Java")
                override fun onStatusChanged(
                    provider: String?, status: Int, extras: android.os.Bundle?
                ) {
                }
                override fun onProviderEnabled(provider: String) {}
                override fun onProviderDisabled(provider: String) {}
            }
            locationListener = listener
            for (provider in providers) {
                try {
                    manager.requestLocationUpdates(
                        provider, 0L, 0f, listener, Looper.getMainLooper()
                    )
                } catch (e: Exception) {
                    // Provider unavailable; others may still answer.
                }
            }
            mainHandler.postDelayed({ deliver(null) }, 15_000L)
        } catch (e: SecurityException) {
            deliver(null)
        }
    }

    private fun stopLocationUpdates() {
        val listener = locationListener ?: return
        locationListener = null
        try {
            val manager = getSystemService(Context.LOCATION_SERVICE)
                as? LocationManager
            manager?.removeUpdates(listener)
        } catch (e: Exception) {
            // Already removed / permission revoked.
        }
    }

    /** Recent last-known fix, or null. Never blocks, never prompts. */
    private fun quickLocation(): Location? {
        if (ContextCompat.checkSelfPermission(
                this, Manifest.permission.ACCESS_FINE_LOCATION
            ) != PackageManager.PERMISSION_GRANTED
        ) return null
        return try {
            val manager = getSystemService(Context.LOCATION_SERVICE)
                as? LocationManager ?: return null
            listOf(
                LocationManager.GPS_PROVIDER,
                LocationManager.NETWORK_PROVIDER,
                LocationManager.PASSIVE_PROVIDER
            ).mapNotNull { provider ->
                try {
                    manager.getLastKnownLocation(provider)
                } catch (e: Exception) {
                    null
                }
            }.filter {
                System.currentTimeMillis() - it.time < 10 * 60_000L
            }.maxByOrNull { it.time }
        } catch (e: Exception) {
            null
        }
    }

    private fun confirmSendLocation(location: Location) {
        val input = EditText(this).apply {
            hint = getString(R.string.location_label_hint)
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.location_send)
            .setMessage(
                getString(
                    R.string.location_coordinates,
                    "%.6f".format(location.latitude),
                    "%.6f".format(location.longitude)
                )
            )
            .setView(input)
            .setPositiveButton(R.string.send) { _, _ ->
                val label = input.text.toString().trim()
                val (uid, _) = Wire.newUid(Identity.myId(this))
                sendRich(
                    MsgKind.LOCATION,
                    label.ifBlank { getString(R.string.location_label) },
                    JSONObject()
                        .put("lat", location.latitude)
                        .put("lng", location.longitude)
                        .put("label", label).toString(),
                    Wire.location(
                        uid, location.latitude, location.longitude, label,
                        if (channelId != null) 0L
                        else Store.disappearTimer(this, chatKey)
                    ),
                    uid
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------- contact card / poll

    private fun pickContactCard() {
        val contacts = Store.contacts(this).filter { !it.blocked }
        val labels = listOf(getString(R.string.contact_card_mine)) +
            contacts.map { it.displayName() }
        AlertDialog.Builder(this)
            .setTitle(R.string.contact_card_pick)
            .setItems(labels.toTypedArray()) { _, which ->
                val (name, id, pub) = if (which == 0) {
                    Triple(
                        Identity.myName(this).ifBlank {
                            Identity.format(Identity.myId(this))
                        },
                        Identity.myId(this),
                        Crypto.myPublicKeyB64(this)
                    )
                } else {
                    val contact = contacts[which - 1]
                    Triple(contact.displayName(), contact.id, contact.pubKey)
                }
                val (uid, _) = Wire.newUid(Identity.myId(this))
                sendRich(
                    MsgKind.CONTACT, name,
                    JSONObject().put("name", name).put("id", id)
                        .put("pub", pub).toString(),
                    Wire.contactCard(
                        uid, name, id, pub,
                        if (channelId != null) 0L
                        else Store.disappearTimer(this, chatKey)
                    ),
                    uid
                )
            }
            .show()
    }

    private fun showPollCreator() {
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(48, 24, 48, 8)
        }
        val questionInput = EditText(this).apply {
            hint = getString(R.string.poll_question_hint)
        }
        val optionsInput = EditText(this).apply {
            hint = getString(R.string.poll_options_hint)
            minLines = 3
        }
        container.addView(questionInput)
        container.addView(optionsInput)
        AlertDialog.Builder(this)
            .setTitle(R.string.attach_poll)
            .setView(container)
            .setPositiveButton(R.string.poll_create) { _, _ ->
                val question = questionInput.text.toString().trim()
                val options = Polls.cleanOptions(
                    optionsInput.text.toString().lines()
                )
                if (!Polls.isValid(question, options)) {
                    Toast.makeText(
                        this, R.string.poll_invalid, Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                val (uid, _) = Wire.newUid(Identity.myId(this))
                sendRich(
                    MsgKind.POLL, question,
                    JSONObject().put("question", question)
                        .put("options", JSONArray(options))
                        .put("votes", JSONObject()).toString(),
                    Wire.poll(
                        uid, question, options,
                        Store.disappearTimer(this, chatKey)
                    ),
                    uid
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showStickerPicker() {
        val scroll = ScrollView(this)
        val column = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 16, 36, 16)
        }
        scroll.addView(column)
        val dialog = AlertDialog.Builder(this)
            .setTitle(R.string.attach_sticker)
            .setView(scroll)
            .setNegativeButton(R.string.cancel, null)
            .create()
        val density = resources.displayMetrics.density
        for ((packName, stickers) in Stickers.PACKS) {
            column.addView(TextView(this).apply {
                text = packName
                textSize = 13f
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity, R.color.ios_secondary_label
                    )
                )
                setPadding(0, (12 * density).toInt(), 0, (4 * density).toInt())
            })
            var row: LinearLayout? = null
            stickers.forEachIndexed { index, sticker ->
                if (index % 6 == 0) {
                    row = LinearLayout(this).apply {
                        orientation = LinearLayout.HORIZONTAL
                    }
                    column.addView(row)
                }
                row?.addView(TextView(this).apply {
                    text = sticker
                    textSize = 34f
                    gravity = Gravity.CENTER
                    layoutParams = LinearLayout.LayoutParams(
                        0, (56 * density).toInt(), 1f
                    )
                    Glass.pressable(this, 0.85f)
                    setOnClickListener {
                        dialog.dismiss()
                        val (uid, _) = Wire.newUid(
                            Identity.myId(this@ChatActivity)
                        )
                        sendRich(
                            MsgKind.STICKER, sticker, "",
                            Wire.sticker(
                                uid, sticker,
                                if (channelId != null) 0L else
                                    Store.disappearTimer(
                                        this@ChatActivity, chatKey
                                    )
                            ),
                            uid
                        )
                    }
                })
            }
        }
        dialog.show()
    }

    // ------------------------------------------------- schedule / SOS

    private fun showScheduler() {
        val text = messageInput.text.toString().trim()
        if (text.isEmpty()) {
            Toast.makeText(
                this, R.string.schedule_need_text, Toast.LENGTH_LONG
            ).show()
            return
        }
        val now = System.currentTimeMillis()
        val labels = listOf(
            getString(R.string.schedule_in_15),
            getString(R.string.schedule_in_1h),
            getString(R.string.schedule_in_3h),
            getString(R.string.schedule_tomorrow),
            getString(R.string.schedule_pick_time)
        )
        AlertDialog.Builder(this)
            .setTitle(R.string.schedule_title)
            .setMessage(getString(R.string.schedule_desc))
            .setItems(labels.toTypedArray()) { _, which ->
                val sendAt = when (which) {
                    0 -> now + 15 * 60_000L
                    1 -> now + 60 * 60_000L
                    2 -> now + 3 * 60 * 60_000L
                    3 -> Calendar.getInstance().apply {
                        add(Calendar.DAY_OF_YEAR, 1)
                        set(Calendar.HOUR_OF_DAY, 9)
                        set(Calendar.MINUTE, 0)
                        set(Calendar.SECOND, 0)
                    }.timeInMillis
                    else -> -1L
                }
                if (sendAt > 0L) {
                    scheduleMessage(text, sendAt)
                } else {
                    val calendar = Calendar.getInstance()
                    android.app.TimePickerDialog(
                        this,
                        { _, hour, minute ->
                            val chosen = Calendar.getInstance().apply {
                                set(Calendar.HOUR_OF_DAY, hour)
                                set(Calendar.MINUTE, minute)
                                set(Calendar.SECOND, 0)
                                if (timeInMillis <=
                                    System.currentTimeMillis()
                                ) {
                                    add(Calendar.DAY_OF_YEAR, 1)
                                }
                            }
                            scheduleMessage(text, chosen.timeInMillis)
                        },
                        calendar.get(Calendar.HOUR_OF_DAY),
                        calendar.get(Calendar.MINUTE), false
                    ).show()
                }
            }
            .show()
    }

    private fun scheduleMessage(text: String, sendAt: Long) {
        val (uid, _) = Wire.newUid(Identity.myId(this))
        val payload = Wire.message(
            uid, "", "", text,
            disappearSeconds = Store.disappearTimer(this, chatKey)
        )
        Store.addMessage(
            this, chatKey,
            ChatMessage(
                uid = uid, text = text,
                timestamp = System.currentTimeMillis(), outgoing = true,
                status = MsgStatus.WAITING, payload = payload,
                scheduledAt = sendAt
            )
        )
        Store.setDraft(this, chatKey, "")
        messageInput.text.clear()
        Toast.makeText(
            this,
            getString(
                R.string.scheduled_for,
                SimpleDateFormat(
                    "MMM d, h:mm a", Settings.locale(this)
                ).format(Date(sendAt))
            ),
            Toast.LENGTH_LONG
        ).show()
        refresh()
    }

    private fun showSosDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.sos_message_hint)
            setPadding(48, 32, 48, 16)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.sos_title)
            .setMessage(getString(R.string.sos_desc))
            .setView(input)
            .setPositiveButton(R.string.sos_send) { _, _ ->
                val text = input.text.toString().trim()
                    .ifBlank { getString(R.string.sos_default_text) }
                // Emergency: never wait on a permission dialog or a
                // GPS fix. Attach a recent last-known location only
                // when permission is already granted.
                val location = quickLocation()
                Haptics.perform(messagesList, Haptics.Kind.SOS)
                val addressed = MeshEngine.sendSos(
                    text,
                    location?.latitude?.toString() ?: "",
                    location?.longitude?.toString() ?: "",
                    if (location != null) {
                        getString(R.string.location_label)
                    } else ""
                )
                Toast.makeText(
                    this, getString(R.string.sos_sent, addressed),
                    Toast.LENGTH_LONG
                ).show()
                refresh()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ------------------------------------------------------ bubble tap

    private fun onMessageTap(message: ChatMessage) {
        if (message.deleted) return
        when (message.kind) {
            MsgKind.PHOTO -> {
                val bitmap = MediaTools.decodeB64Image(message.mediaB64)
                    ?: return
                val image = ImageView(this).apply {
                    setImageBitmap(bitmap)
                    adjustViewBounds = true
                }
                AlertDialog.Builder(this)
                    .setView(image)
                    .setPositiveButton(R.string.ok, null)
                    .show()
            }
            MsgKind.VOICE -> {
                if (voicePlayer.playingUid == message.uid) {
                    voicePlayer.stop()
                    refresh()
                } else if (!voicePlayer.play(message.uid, message.mediaB64) {
                        runOnUiThread { refresh() }
                    }
                ) {
                    Toast.makeText(
                        this, R.string.voice_failed, Toast.LENGTH_SHORT
                    ).show()
                } else {
                    refresh()
                }
            }
            MsgKind.LOCATION, MsgKind.SOS -> {
                val extra = try {
                    JSONObject(message.extra)
                } catch (e: Exception) {
                    JSONObject()
                }
                val lat = extra.optString("lat", "")
                val lng = extra.optString("lng", "")
                if (lat.isBlank() || lng.isBlank()) return
                copyText("$lat, $lng")
                Toast.makeText(
                    this, R.string.location_copied, Toast.LENGTH_SHORT
                ).show()
                try {
                    startActivity(
                        Intent(
                            Intent.ACTION_VIEW,
                            Uri.parse("geo:$lat,$lng?q=$lat,$lng")
                        )
                    )
                } catch (e: Exception) {
                    // No maps app: coordinates are already copied.
                }
            }
            MsgKind.CONTACT -> {
                val extra = try {
                    JSONObject(message.extra)
                } catch (e: Exception) {
                    return
                }
                val id = extra.optString("id", "")
                val name = extra.optString("name", "")
                if (id.length != Identity.ID_LENGTH ||
                    id == Identity.myId(this)
                ) return
                AlertDialog.Builder(this)
                    .setMessage(
                        getString(
                            R.string.contact_card_add_q, name,
                            Identity.format(id)
                        )
                    )
                    .setPositiveButton(R.string.add) { _, _ ->
                        Store.upsertContact(this, id, name)
                        val pub = extra.optString("pub", "")
                        if (pub.isNotBlank()) {
                            val existingAbout =
                                Store.contact(this, id)?.about ?: ""
                            Store.applyProfile(
                                this, id, name, existingAbout, pub
                            )
                        }
                        MeshEngine.sendProfile(id)
                        Toast.makeText(
                            this, R.string.contact_card_added,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            MsgKind.POLL -> showPollVote(message)
            else -> Unit
        }
    }

    private fun showPollVote(message: ChatMessage) {
        val extra = try {
            JSONObject(message.extra)
        } catch (e: Exception) {
            return
        }
        val optionsArray = extra.optJSONArray("options") ?: return
        val options = (0 until optionsArray.length())
            .map { optionsArray.optString(it) }
        val votesObj = extra.optJSONObject("votes") ?: JSONObject()
        val votes = mutableMapOf<String, Int>()
        val keys = votesObj.keys()
        while (keys.hasNext()) {
            val voter = keys.next()
            votes[voter] = votesObj.optInt(voter, -1)
        }
        val tally = Polls.tally(options.size, votes)
        val myId = Identity.myId(this)
        val labels = options.mapIndexed { index, option ->
            val mine = if (votes[myId] == index) {
                " · " + getString(R.string.poll_your_vote)
            } else ""
            "$option — ${tally[index]}$mine"
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(message.text)
            .setItems(labels) { _, which ->
                val updated = Polls.applyVote(
                    votes, myId, which, options.size
                )
                val newVotes = JSONObject()
                for ((voter, pick) in updated) newVotes.put(voter, pick)
                extra.put("votes", newVotes)
                Store.updateMessage(this, chatKey, message.uid) {
                    it.copy(extra = extra.toString())
                }
                val group = group()
                if (group != null) {
                    MeshEngine.sendToGroup(
                        group, Wire.pollVote(message.uid, which), null
                    )
                } else if (channelId == null) {
                    MeshEngine.sendPayload(
                        contactId, Wire.pollVote(message.uid, which), null
                    )
                }
                refresh()
            }
            .setNegativeButton(R.string.close, null)
            .show()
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
        val isScheduled = Scheduling.isPending(
            message.scheduledAt, System.currentTimeMillis()
        )
        if (!message.deleted) {
            actions += getString(R.string.reply)
            if (message.kind == MsgKind.TEXT ||
                message.kind == MsgKind.CHANNEL ||
                message.kind == MsgKind.STICKER
            ) {
                actions += getString(R.string.copy)
            }
            if (message.kind == MsgKind.TEXT) {
                actions += getString(R.string.forward)
            }
            actions += if (message.starred) {
                getString(R.string.unstar)
            } else {
                getString(R.string.star)
            }
            if (message.outgoing && message.kind == MsgKind.TEXT &&
                !isScheduled
            ) {
                actions += getString(R.string.edit)
            }
            if (isScheduled) {
                actions += getString(R.string.scheduled_send_now)
                actions += getString(R.string.scheduled_cancel)
            }
        }
        actions += getString(R.string.delete_for_me)
        if (message.outgoing && !message.deleted && channelId == null &&
            !isScheduled
        ) {
            actions += getString(R.string.delete_for_everyone)
        }

        val dialog = AlertDialog.Builder(this)
            .setView(container)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.reply) -> startReply(message)
                    getString(R.string.copy) -> copyText(message.text)
                    getString(R.string.forward) -> forward(message)
                    getString(R.string.star), getString(R.string.unstar) -> {
                        Store.updateMessage(this, chatKey, message.uid) {
                            it.copy(starred = !it.starred)
                        }
                        refresh()
                    }
                    getString(R.string.scheduled_send_now) -> {
                        Store.updateMessage(this, chatKey, message.uid) {
                            it.copy(
                                scheduledAt = System.currentTimeMillis() - 1L
                            )
                        }
                        Toast.makeText(
                            this, R.string.waiting_deliver,
                            Toast.LENGTH_SHORT
                        ).show()
                    }
                    getString(R.string.scheduled_cancel) -> {
                        Store.removeMessage(this, chatKey, message.uid)
                        refresh()
                    }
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
        Haptics.perform(messagesList, Haptics.Kind.REACTION)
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
        findViewById<TextView>(R.id.replyBarText).text =
            getString(R.string.replying_to, previewText(message))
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
            it.copy(
                text = "", deleted = true, reactionMine = "",
                reactionTheirs = "", mediaB64 = "", extra = ""
            )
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
                val disappearSeconds = Store.disappearTimer(this, target.id)
                val payload = Wire.message(
                    uid, "", "", message.text,
                    disappearSeconds = disappearSeconds
                )
                val onAir = MeshEngine.sendPayload(target.id, payload, packetId)
                val sentAt = System.currentTimeMillis()
                Store.addMessage(
                    this,
                    target.id,
                    ChatMessage(
                        uid = uid,
                        text = message.text,
                        timestamp = sentAt,
                        outgoing = true,
                        status = if (onAir) MsgStatus.SENT else MsgStatus.WAITING,
                        payload = payload,
                        expiresAt = Disappearing.expiresAt(sentAt, disappearSeconds)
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
        private val onLongPress: (ChatMessage) -> Unit,
        private val onTap: (ChatMessage) -> Unit
    ) : RecyclerView.Adapter<MessagesAdapter.Holder>() {

        private var messages: List<ChatMessage> = emptyList()
        private val seenUids = HashSet<String>()

        /** Phase 4 look, set by the activity before every submit. */
        var theme: ChatTheme = ChatTheme.AURORA
        var bubbleStyle: BubbleStyle = BubbleStyle.GLASS
        private var initialSubmitDone = false
        private val bubbleCache = HashMap<String, Drawable>()
        private val bitmapCache =
            HashMap<String, android.graphics.Bitmap>()

        fun submit(list: List<ChatMessage>) {
            messages = list
            if (!initialSubmitDone) {
                // History present at open is not "new": no entrance
                // replay, no receive haptic for old messages. Only
                // arrivals after this point animate/buzz.
                seenUids.addAll(list.map { it.uid })
                initialSubmitDone = true
            }
            notifyDataSetChanged()
        }

        /**
         * Bubble material (Phase 4): theme accent + style
         * (glass/gradient/solid), 22dp corners with a 7dp tail on
         * the last bubble of a group. Cached per combination; the
         * cache is tiny (2 sides x 3 styles x 2 tails).
         */
        private fun bubbleBackground(
            context: Context, outgoing: Boolean, lastInGroup: Boolean
        ): Drawable {
            val dark = Glass.isDark(context)
            val key = "${theme.id}|${bubbleStyle.id}|$outgoing|$lastInGroup|$dark"
            // Clone from the cached constant state: sharing one
            // Drawable instance between bubbles makes them fight
            // over bounds (wrong corners on differently sized rows).
            bubbleCache[key]?.let { cached ->
                return cached.constantState?.newDrawable() ?: cached
            }
            val density = context.resources.displayMetrics.density
            val big = 22f * density
            val tail = 7f * density
            val radii = if (outgoing) {
                floatArrayOf(big, big, big, big, tail, tail, big, big)
            } else {
                floatArrayOf(big, big, big, big, big, big, tail, tail)
            }
            if (!lastInGroup) {
                for (i in radii.indices) radii[i] = big
            }
            val base: GradientDrawable
            if (outgoing) {
                base = when (bubbleStyle) {
                    // Slightly translucent so the aurora tints the
                    // glass; still deep enough for white text.
                    BubbleStyle.GLASS -> GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        intArrayOf(
                            withAlpha(theme.accentStart, 0.94f),
                            withAlpha(theme.accentEnd, 0.97f)
                        )
                    )
                    BubbleStyle.GRADIENT -> GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(theme.blobs(dark)[1], theme.accentEnd)
                    )
                    BubbleStyle.SOLID -> GradientDrawable().apply {
                        setColor(theme.accentEnd)
                    }
                }
                base.setStroke(
                    (1f * density).toInt().coerceAtLeast(1), 0x59FFFFFF
                )
            } else {
                val blobs = theme.blobs(dark)
                base = when (bubbleStyle) {
                    BubbleStyle.GLASS -> GradientDrawable(
                        GradientDrawable.Orientation.TOP_BOTTOM,
                        if (dark) {
                            intArrayOf(0xC7454550.toInt(), 0x8C2E2E36.toInt())
                        } else {
                            intArrayOf(0xE0FFFFFF.toInt(), 0xADFFFFFF.toInt())
                        }
                    )
                    BubbleStyle.GRADIENT -> GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(
                            withAlpha(blobs[0], if (dark) 0.55f else 0.45f),
                            withAlpha(blobs[2], if (dark) 0.45f else 0.35f)
                        )
                    )
                    BubbleStyle.SOLID -> GradientDrawable().apply {
                        setColor(if (dark) 0xFF2C2C34.toInt() else 0xFFFFFFFF.toInt())
                    }
                }
                base.setStroke(
                    (1f * density).toInt().coerceAtLeast(1),
                    if (dark) 0x47FFFFFF else 0xE6FFFFFF.toInt()
                )
            }
            base.cornerRadii = radii
            // Liquid Glass v3 stack (refraction, sheen, bottom edge,
            // inner rim) for glass/gradient; SOLID stays exactly the
            // flat material the user picked in bubble style settings.
            val result: Drawable = if (bubbleStyle == BubbleStyle.SOLID) {
                base
            } else {
                Glass.glassLayers(base, radii, density, dark)
            }
            if (bubbleCache.size > 24) bubbleCache.clear()
            bubbleCache[key] = result
            return result.constantState?.newDrawable() ?: result
        }

        private fun withAlpha(color: Int, fraction: Float): Int =
            Color.argb(
                (255 * fraction).toInt().coerceIn(0, 255),
                Color.red(color), Color.green(color), Color.blue(color)
            )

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
            for (child in listOf<View>(
                holder.senderName, holder.quote, holder.image, holder.text,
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

            val ctx = holder.itemView.context
            val extra = try {
                JSONObject(message.extra)
            } catch (e: Exception) {
                JSONObject()
            }
            // Photo image (or its tiny preview while receiving).
            val showImage = message.kind == MsgKind.PHOTO &&
                !message.deleted && message.mediaB64.isNotEmpty()
            if (showImage) {
                val cacheKey = message.uid + ":" +
                    message.mediaB64.length
                var bitmap = bitmapCache[cacheKey]
                if (bitmap == null) {
                    bitmap = MediaTools.decodeB64Image(message.mediaB64)
                    if (bitmap != null) {
                        if (bitmapCache.size > 24) bitmapCache.clear()
                        bitmapCache[cacheKey] = bitmap
                    }
                }
                if (bitmap != null) {
                    holder.image.visibility = View.VISIBLE
                    holder.image.setImageBitmap(bitmap)
                    holder.image.alpha =
                        if (extra.has("receiving")) 0.55f else 1f
                } else {
                    holder.image.visibility = View.GONE
                }
            } else {
                holder.image.visibility = View.GONE
            }
            val richText = when {
                message.deleted -> ctx.getString(R.string.deleted_message)
                message.kind == MsgKind.STICKER -> message.text
                message.kind == MsgKind.PHOTO -> {
                    val caption = if (message.text ==
                        ctx.getString(R.string.photo_label)
                    ) "" else message.text
                    val progress = if (extra.has("receiving")) {
                        ctx.getString(
                            R.string.media_receiving,
                            extra.optInt("receiving", 0),
                            extra.optInt("total", 0)
                        )
                    } else ""
                    listOf(caption, progress)
                        .filter { it.isNotEmpty() }.joinToString("\n")
                        .ifEmpty { ctx.getString(R.string.photo_label) }
                }
                message.kind == MsgKind.VOICE -> {
                    val progress = if (extra.has("receiving")) {
                        " · " + ctx.getString(
                            R.string.media_receiving,
                            extra.optInt("receiving", 0),
                            extra.optInt("total", 0)
                        )
                    } else ""
                    "▶ " + ctx.getString(R.string.voice_label) + " " +
                        MediaTools.formatDuration(
                            extra.optLong("durationMs", 0L)
                        ) + progress
                }
                message.kind == MsgKind.LOCATION ->
                    "📍 " + message.text + "\n" + ctx.getString(
                        R.string.location_coordinates,
                        extra.optString("lat", ""),
                        extra.optString("lng", "")
                    )
                message.kind == MsgKind.CONTACT ->
                    "👤 " + message.text + "\n" +
                        Identity.format(extra.optString("id", ""))
                message.kind == MsgKind.POLL -> {
                    val options = extra.optJSONArray("options")
                    val votesObj = extra.optJSONObject("votes")
                        ?: JSONObject()
                    val votes = mutableMapOf<String, Int>()
                    val voterKeys = votesObj.keys()
                    while (voterKeys.hasNext()) {
                        val voter = voterKeys.next()
                        votes[voter] = votesObj.optInt(voter, -1)
                    }
                    val optionList = if (options == null) {
                        emptyList()
                    } else {
                        (0 until options.length())
                            .map { options.optString(it) }
                    }
                    val tally = Polls.tally(optionList.size, votes)
                    buildString {
                        append("📊 ").append(message.text)
                        optionList.forEachIndexed { index, option ->
                            append("\n• ").append(option)
                                .append(" — ").append(tally[index])
                        }
                        append("\n").append(
                            ctx.getString(
                                R.string.poll_votes_count, votes.size
                            )
                        ).append(" · ")
                            .append(ctx.getString(R.string.poll_tap_vote))
                    }
                }
                message.kind == MsgKind.SOS -> {
                    val locationLine = if (
                        extra.optString("lat", "").isNotBlank()
                    ) {
                        "\n📍 " + ctx.getString(
                            R.string.location_coordinates,
                            extra.optString("lat", ""),
                            extra.optString("lng", "")
                        )
                    } else ""
                    "🆘 " + message.text + locationLine
                }
                message.edited -> message.text +
                    ctx.getString(R.string.edited_suffix)
                else -> message.text
            }
            holder.text.text = richText +
                if (message.starred && !message.deleted) " ★" else ""
            holder.text.textSize =
                if (message.kind == MsgKind.STICKER && !message.deleted) {
                    64f
                } else {
                    17f
                }
            holder.text.setTypeface(
                null,
                if (message.deleted) Typeface.ITALIC else Typeface.NORMAL
            )
            if (message.kind == MsgKind.STICKER && !message.deleted) {
                holder.text.background = null
                holder.text.elevation = 0f
            } else {
                holder.text.elevation = 3f * density
                holder.text.background = bubbleBackground(
                    ctx, message.outgoing, lastInGroup
                )
            }
            holder.text.setTextColor(
                when {
                    message.kind == MsgKind.SOS && !message.deleted ->
                        ContextCompat.getColor(ctx, R.color.ios_red)
                    message.outgoing && !message.deleted -> Color.WHITE
                    else -> ContextCompat.getColor(
                        ctx, R.color.ios_bubble_in_text
                    )
                }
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
            val isScheduled = Scheduling.isPending(
                message.scheduledAt, System.currentTimeMillis()
            )
            val isLastOwn = message.outgoing &&
                messages.drop(position + 1).none { it.outgoing }
            if ((isLastOwn || isScheduled) && !message.deleted) {
                holder.status.visibility = View.VISIBLE
                holder.status.text = when {
                    isScheduled -> ctx.getString(
                        R.string.scheduled_for,
                        SimpleDateFormat(
                            "MMM d, h:mm a", Settings.locale(ctx)
                        ).format(Date(message.scheduledAt))
                    )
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
                Haptics.perform(holder.text, Haptics.Kind.LONG_PRESS)
                onLongPress(message)
                true
            }
            holder.text.setOnClickListener { onTap(message) }
            holder.image.setOnClickListener { onTap(message) }
            holder.image.setOnLongClickListener {
                Haptics.perform(holder.image, Haptics.Kind.LONG_PRESS)
                onLongPress(message)
                true
            }
            // Newest bubble rises in; already-seen ones stay put so
            // scrolling and refreshes never replay the animation.
            val isNew = seenUids.add(message.uid)
            if (isNew && position == messages.lastIndex && messages.size > 1) {
                // Outgoing springs in from the right, incoming from
                // the left — the direction the message traveled.
                Glass.entrance(
                    holder.itemView,
                    fromX = if (message.outgoing) 42f * density
                    else -42f * density
                )
                if (!message.outgoing && initialSubmitDone) {
                    Haptics.perform(holder.itemView, Haptics.Kind.RECEIVE)
                }
            } else {
                holder.itemView.animate().cancel()
                holder.itemView.alpha = 1f
                holder.itemView.translationX = 0f
                holder.itemView.translationY = 0f
                holder.itemView.scaleX = 1f
                holder.itemView.scaleY = 1f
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
            val image: ImageView = view.findViewById(R.id.messageImage)
            val text: TextView = view.findViewById(R.id.messageText)
            val reaction: TextView = view.findViewById(R.id.reactionText)
            val status: TextView = view.findViewById(R.id.statusText)
        }
    }

    companion object {
        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_CONTACT_NAME = "contact_name"
        const val EXTRA_GROUP_ID = "group_id"
        const val EXTRA_CHANNEL_ID = "channel_id"
    }
}
