package com.justyaaro.meshmessenger

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.RectF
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
import android.content.res.ColorStateList
import android.text.Editable
import android.text.SpannableString
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.ViewOutlineProvider
import android.view.View
import android.view.ViewGroup
import android.widget.EditText
import android.widget.FrameLayout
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
import androidx.recyclerview.widget.ItemTouchHelper
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import org.json.JSONArray
import org.json.JSONObject
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * WhatsApp iOS chat, as exact as the mesh allows: flat beige/dark
 * wallpaper (no aurora), plain header with online/last-seen status,
 * green/white bubbles with in-bubble time + ticks on every message
 * (blue double tick only on a real read receipt), date chips once a
 * day, the encryption notice as the first scrolling item, swipe
 * right to reply, and the iOS composer (+, field with sticker icon,
 * camera, mic that becomes a paper-plane send while typing).
 * Delivery states stay honest, driven only by real acks.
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

    private var resumed = false
    /** Packet activity can flip online/last-seen; refresh the header. */
    private var lastHeaderRefreshAt = 0L
    private val activityListener: (String, Boolean) -> Unit =
        { _, _ ->
            val now = System.currentTimeMillis()
            if (resumed && now - lastHeaderRefreshAt > 5_000L) {
                lastHeaderRefreshAt = now
                refreshHeader()
            }
        }
    /** Keeps typing/online/last-seen honest while the chat is open. */
    private val headerTicker = object : Runnable {
        override fun run() {
            if (!resumed) return
            refreshHeader()
            mainHandler.postDelayed(this, 20_000L)
        }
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
        // Flat WhatsApp wallpaper: beige in light mode, near-black
        // in dark mode. A user-picked chat theme only tints the
        // flat colour; there is no aurora behind the chat.
        applyWallpaper()
        onBackPressedDispatcher.addCallback(
            this, object : OnBackPressedCallback(true) {
                override fun handleOnBackPressed() {
                    finish()
                    Glass.closeTransition(this@ChatActivity)
                }
            }
        )
        findViewById<View>(R.id.chatHeaderCenter).setOnClickListener { showInfo() }
        // The plain WhatsApp header has no theme button; the per-chat
        // theme/bubble-style picker lives on a long-press of the
        // header so the feature is not lost.
        findViewById<View>(R.id.chatHeaderCenter).setOnLongClickListener {
            showThemePicker()
            true
        }
        // Video/voice icons like WhatsApp, but honest: the mesh has
        // no live calls, so tapping explains and points at voice
        // notes instead of pretending to ring.
        val videoButton = findViewById<ImageButton>(R.id.videoCallButton)
        videoButton.setImageDrawable(HeaderIconDrawable(HeaderIconDrawable.Kind.VIDEO))
        videoButton.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.ios_label)
        )
        videoButton.setOnClickListener { showNoCallsToast() }
        val voiceButton = findViewById<ImageButton>(R.id.voiceCallButton)
        voiceButton.setImageDrawable(HeaderIconDrawable(HeaderIconDrawable.Kind.PHONE))
        voiceButton.imageTintList = ColorStateList.valueOf(
            ContextCompat.getColor(this, R.color.ios_label)
        )
        voiceButton.setOnClickListener { showNoCallsToast() }
        // Composer field: flat white/dark pill, hairline edge.
        findViewById<View>(R.id.composerField).background =
            GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = 20f * resources.displayMetrics.density
                setColor(
                    if (Glass.isDark(this@ChatActivity)) {
                        0xFF2A3942.toInt()
                    } else {
                        0xFFFFFFFF.toInt()
                    }
                )
                setStroke(
                    (0.75f * resources.displayMetrics.density).toInt()
                        .coerceAtLeast(1),
                    ContextCompat.getColor(
                        this@ChatActivity, R.color.ios_separator
                    )
                )
            }
        subtitle = findViewById(R.id.chatSubtitle)
        findViewById<View>(R.id.backButton).setOnClickListener {
            finish()
            Glass.closeTransition(this)
        }

        adapter = MessagesAdapter(
            onLongPress = { message -> showMessageMenu(message) },
            onTap = { message -> onMessageTap(message) },
            onSecurityTap = { showInfo() }
        )
        messagesList = findViewById(R.id.messagesList)
        messagesList.layoutManager = LinearLayoutManager(this).apply { stackFromEnd = true }
        messagesList.adapter = adapter
        attachSwipeToReply()

        messageInput = findViewById(R.id.messageInput)
        // Restore this chat's draft (Phase 3) before wiring watchers.
        val draft = Store.draft(this, chatKey)
        if (draft.isNotEmpty()) {
            messageInput.setText(draft)
            messageInput.setSelection(draft.length)
        }
        val attachButton = findViewById<View>(R.id.attachButton)
        attachButton.setOnClickListener { showAttachmentSheet() }
        val emojiButton = findViewById<View>(R.id.emojiButton)
        emojiButton.setOnClickListener { showEmojiPicker() }
        cameraButton = findViewById(R.id.cameraButton)
        cameraButton.setOnClickListener {
            if (canPost()) cameraLauncher.launch(null)
        }
        sendButton = findViewById(R.id.sendButton)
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
        mainHandler.removeCallbacks(headerTicker)
        mainHandler.postDelayed(headerTicker, 20_000L)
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
        mainHandler.removeCallbacks(headerTicker)
        if (editing == null && ::messageInput.isInitialized) {
            Store.setDraft(this, chatKey, messageInput.text.toString())
        }
        voicePlayer.stop()
        if (voiceRecorder.isRecording) voiceRecorder.cancel()
        stopLocationUpdates()
        super.onPause()
    }


    /**
     * Flat WhatsApp wallpaper. The default theme is the exact
     * WhatsApp beige (#ECE5DD) / dark (#0B141A); a theme the user
     * picked for this chat only tints that flat colour.
     */
    private fun applyWallpaper() {
        val dark = Glass.isDark(this)
        val theme = Store.chatTheme(this, chatKey)
        val base = if (dark) 0xFF0B141A.toInt() else 0xFFECE5DD.toInt()
        val color = if (theme == ChatTheme.AURORA) {
            base
        } else {
            blend(base, theme.accentEnd, if (dark) 0.14f else 0.10f)
        }
        window.setBackgroundDrawable(
            android.graphics.drawable.ColorDrawable(color)
        )
        findViewById<View>(R.id.chatRoot).setBackgroundColor(color)
        findViewById<View>(R.id.messagesList).setBackgroundColor(color)
    }

    private fun blend(base: Int, tint: Int, fraction: Float): Int =
        Color.rgb(
            (Color.red(base) + (Color.red(tint) - Color.red(base)) * fraction)
                .toInt(),
            (Color.green(base) +
                (Color.green(tint) - Color.green(base)) * fraction).toInt(),
            (Color.blue(base) +
                (Color.blue(tint) - Color.blue(base)) * fraction).toInt()
        )

    /** Honest call icons: no live calls exist on the mesh. */
    private fun showNoCallsToast() {
        Toast.makeText(
            this,
            "Calls aren't available on the mesh yet — " +
                "send a voice note instead.",
            Toast.LENGTH_LONG
        ).show()
    }

    /**
     * WhatsApp-style presence from real mesh sightings only: heard
     * in the last minute = "online", otherwise "last seen …" from
     * the newest sighting we actually have, else their about line
     * or Mesh ID. Never invents a time.
     */
    private fun presenceText(contact: Contact?): String {
        val heardAt = maxOf(
            MeshEngine.neighbourSnapshot()
                .firstOrNull { it.first == contactId }?.third ?: 0L,
            Store.heard(this)[contactId] ?: 0L
        )
        val now = System.currentTimeMillis()
        return when {
            heardAt > 0L && now - heardAt < 60_000L -> "online"
            heardAt > 0L -> "last seen " + lastSeenWhen(heardAt)
            !contact?.about.isNullOrBlank() -> contact!!.about
            else -> Identity.format(contactId)
        }
    }

    private fun lastSeenWhen(timestamp: Long): String {
        val locale = Settings.locale(this)
        val time = SimpleDateFormat("h:mm a", locale)
            .format(Date(timestamp))
        val today = Calendar.getInstance()
        val then = Calendar.getInstance().apply { timeInMillis = timestamp }
        val yesterday = Calendar.getInstance().apply {
            add(Calendar.DAY_OF_YEAR, -1)
        }
        fun sameDay(a: Calendar, b: Calendar) =
            a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
                a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
        return when {
            sameDay(then, today) -> "today at $time"
            sameDay(then, yesterday) -> "yesterday at $time"
            else -> SimpleDateFormat("MMM d", locale)
                .format(Date(timestamp)) + " at $time"
        }
    }

    /**
     * Swipe a bubble right to reply, WhatsApp-style. The row
     * follows the finger, a reply arrow fades in behind it, and
     * crossing the threshold starts the reply (with a haptic).
     * The security notice and read-only chats never swipe.
     */
    private fun attachSwipeToReply() {
        val density = resources.displayMetrics.density
        val threshold = 64f * density
        var hapticFired = false
        val callback = object : ItemTouchHelper.SimpleCallback(
            0, ItemTouchHelper.RIGHT
        ) {
            override fun onMove(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                target: RecyclerView.ViewHolder
            ): Boolean = false

            override fun getSwipeDirs(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ): Int {
                val message = adapter.messageAt(
                    viewHolder.bindingAdapterPosition
                ) ?: return 0
                val channel = channel()
                val group = group()
                val canReply = !message.deleted &&
                    (channel == null || channel.mine) &&
                    (group == null || !group.left)
                return if (canReply) ItemTouchHelper.RIGHT else 0
            }

            override fun getSwipeThreshold(
                viewHolder: RecyclerView.ViewHolder
            ): Float = 0.18f

            override fun onChildDraw(
                c: Canvas, recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder,
                dX: Float, dY: Float, actionState: Int,
                isCurrentlyActive: Boolean
            ) {
                val itemView = viewHolder.itemView
                // Cap the travel like WhatsApp; the bubble springs
                // back once the reply starts.
                val capped = dX.coerceIn(0f, threshold * 1.35f)
                if (capped > 0f) {
                    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                        color = ContextCompat.getColor(
                            this@ChatActivity, R.color.ios_secondary_label
                        )
                        alpha = (255 * (capped / threshold).coerceIn(0f, 1f))
                            .toInt()
                        textSize = 22f * density
                        textAlign = Paint.Align.CENTER
                    }
                    val cy = itemView.top + itemView.height / 2f +
                        paint.textSize / 3f
                    c.drawText("↩", 26f * density, cy, paint)
                }
                if (isCurrentlyActive && capped >= threshold &&
                    !hapticFired
                ) {
                    hapticFired = true
                    Haptics.perform(itemView, Haptics.Kind.TAB)
                }
                if (!isCurrentlyActive) hapticFired = false
                // Move only the bubble row; the date chip stays put.
                (viewHolder as? MessagesAdapter.Holder)?.row
                    ?.translationX = capped
                super.onChildDraw(
                    c, recyclerView, viewHolder, 0f, 0f,
                    actionState, isCurrentlyActive
                )
            }

            override fun clearView(
                recyclerView: RecyclerView,
                viewHolder: RecyclerView.ViewHolder
            ) {
                (viewHolder as? MessagesAdapter.Holder)?.row
                    ?.translationX = 0f
                super.clearView(recyclerView, viewHolder)
            }

            override fun onSwiped(
                viewHolder: RecyclerView.ViewHolder, direction: Int
            ) {
                val position = viewHolder.bindingAdapterPosition
                val message = adapter.messageAt(position)
                // Reset the row, then open the reply bar.
                adapter.notifyItemChanged(position)
                if (message != null && !message.deleted) {
                    startReply(message)
                }
            }
        }
        ItemTouchHelper(callback).attachToRecyclerView(messagesList)
    }

    private fun refreshHeader() {
        val channel = channel()
        // Channels have no call icons in WhatsApp either.
        val callVisibility = if (channel != null) View.GONE else View.VISIBLE
        findViewById<View>(R.id.videoCallButton).visibility = callVisibility
        findViewById<View>(R.id.voiceCallButton).visibility = callVisibility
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
                else -> {
                    // WhatsApp shows the member names under a group.
                    val myId = Identity.myId(this)
                    val names = group.members.map { memberId ->
                        if (memberId == myId) {
                            getString(R.string.you)
                        } else {
                            Store.contact(this, memberId)?.displayName()
                                ?: Identity.format(memberId)
                        }
                    }
                    names.joinToString(", ").ifBlank {
                        getString(R.string.members_tap_info, group.members.size)
                    }
                }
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
            else -> presenceText(contact)
        }
        updateBanner()
    }

    /**
     * Honest encryption notice — never claim what isn't true. It
     * renders as the first item inside the scrolling list, like
     * WhatsApp's yellow notice at the top of the chat.
     */
    private fun updateBanner() {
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
        val full = text +
            if (timer > 0L) {
                " · " + getString(
                    R.string.disappearing_banner,
                    SecurityUi.disappearLabel(this, timer)
                )
            } else ""
        if (::adapter.isInitialized) adapter.setSecurityText(full)
    }

    /** Stored notice is a marker (or legacy English); show localized. */
    private fun localizedNotice(contact: Contact): String =
        if (contact.securityNotice.isBlank()) ""
        else getString(R.string.security_notice)

    /**
     * Per-chat theme + bubble style picker. Applies live: the flat
     * wallpaper tint and bubble style change, choice is stored per
     * chat in Store (bubble style is global in Settings). Local
     * only — the other phone keeps its own look. The default theme
     * is the exact WhatsApp beige/dark wallpaper.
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
                setBackgroundResource(R.drawable.bg_group_card)
                elevation = dp(0).toFloat()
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
            val swatch = swatchBase
            val row = pickerRow(getString(themeNames.getValue(theme)), swatch) {
                Store.setChatTheme(this, chatKey, theme)
                applyWallpaper()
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
        // WhatsApp iOS: plain mic icon when empty; while typing the
        // camera hides and a paper-plane send button appears in a
        // green circle. This runs on every keystroke, so only a
        // real state change swaps the icon and plays the morph;
        // re-typing inside the same state must not restart anything.
        val changed = sendButtonHasText != null &&
            sendButtonHasText != hasText
        sendButtonHasText = hasText
        val density = resources.displayMetrics.density
        if (hasText) {
            sendButton.setImageDrawable(
                HeaderIconDrawable(HeaderIconDrawable.Kind.SEND_PLANE)
            )
            sendButton.imageTintList =
                ColorStateList.valueOf(Color.WHITE)
            sendButton.background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(
                    ContextCompat.getColor(
                        this@ChatActivity, R.color.ios_blue
                    )
                )
            }
            val pad = (9f * density).toInt()
            sendButton.setPadding(pad, pad, pad, pad)
            // Shrink to the circle, centred in the bar like WhatsApp.
            sendButton.layoutParams =
                (sendButton.layoutParams as LinearLayout.LayoutParams)
                    .apply {
                        width = (36f * density).toInt()
                        height = (36f * density).toInt()
                        gravity = Gravity.CENTER_VERTICAL
                        marginStart = (4f * density).toInt()
                        marginEnd = (2f * density).toInt()
                    }
        } else {
            sendButton.setImageResource(R.drawable.ic_mic)
            sendButton.imageTintList = ColorStateList.valueOf(
                ContextCompat.getColor(this, R.color.ios_label)
            )
            sendButton.setBackgroundResource(
                android.R.drawable.list_selector_background
            )
            val pad = (8f * density).toInt()
            sendButton.setPadding(pad, pad, pad, pad)
            sendButton.layoutParams =
                (sendButton.layoutParams as LinearLayout.LayoutParams)
                    .apply {
                        width = (40f * density).toInt()
                        height = (44f * density).toInt()
                        gravity = Gravity.BOTTOM
                        marginStart = 0
                        marginEnd = 0
                    }
        }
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
        adapter.playingUid = voicePlayer.playingUid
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
                    elevation = dp(1).toFloat()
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
        val isScheduled = Scheduling.isPending(
            message.scheduledAt, System.currentTimeMillis()
        )
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(36, 36, 36, 12)
        }
        if (message.outgoing && !message.deleted) {
            val detail = when {
                isScheduled -> getString(
                    R.string.scheduled_for,
                    SimpleDateFormat(
                        "MMM d, h:mm a", Settings.locale(this)
                    ).format(Date(message.scheduledAt))
                )
                message.status == MsgStatus.READ ->
                    getString(R.string.read)
                message.ackedBy.isNotEmpty() ->
                    getString(R.string.delivered_to, message.ackedBy.size)
                message.status == MsgStatus.DELIVERED &&
                    message.relayHops > 0 -> getString(
                    R.string.delivered_relays, message.relayHops
                )
                message.status == MsgStatus.DELIVERED ->
                    getString(R.string.delivered)
                message.status == MsgStatus.WAITING ->
                    getString(R.string.waiting_deliver)
                else -> getString(R.string.sent)
            }
            container.addView(TextView(this).apply {
                text = detail
                textSize = 13f
                gravity = Gravity.CENTER
                setTextColor(
                    ContextCompat.getColor(
                        this@ChatActivity, R.color.ios_secondary_label
                    )
                )
                setPadding(0, 0, 0, 18)
            })
        }
        val reactionRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        container.addView(reactionRow)

        val actions = mutableListOf<String>()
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
                background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        ContextCompat.getColor(
                            this@ChatActivity, R.color.surface_solid
                        )
                    )
                    setStroke(
                        (1f * density).toInt().coerceAtLeast(1),
                        ContextCompat.getColor(
                            this@ChatActivity, R.color.ios_separator
                        )
                    )
                }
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
        private val onTap: (ChatMessage) -> Unit,
        private val onSecurityTap: () -> Unit
    ) : RecyclerView.Adapter<RecyclerView.ViewHolder>() {

        private var messages: List<ChatMessage> = emptyList()
        private val seenUids = HashSet<String>()
        private var securityText: String = ""

        /** User-picked look; defaults render exact WhatsApp. */
        var theme: ChatTheme = ChatTheme.AURORA
        var bubbleStyle: BubbleStyle = BubbleStyle.GLASS
        var playingUid: String = ""
        private var initialSubmitDone = false
        private val bubbleCache = HashMap<String, Drawable>()
        private val bitmapCache =
            HashMap<String, android.graphics.Bitmap>()

        fun setSecurityText(text: String) {
            if (text == securityText) return
            securityText = text
            if (initialSubmitDone) notifyItemChanged(0)
        }

        /** Adapter position 0 is the security notice, then messages. */
        fun messageAt(position: Int): ChatMessage? =
            messages.getOrNull(position - 1)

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

        override fun getItemViewType(position: Int): Int =
            if (position == 0) VIEW_SECURITY else VIEW_MESSAGE

        override fun getItemCount(): Int = messages.size + 1

        /**
         * Flat WhatsApp bubble: green mine (#D9FDD3 / dark
         * #005C4B), white theirs (#FFFFFF / dark #1F2C34), 9dp
         * corners with the small tail corner at the top-outer edge
         * of the first bubble in a group. Only a bubble style the
         * user explicitly picked in Settings deviates from this.
         */
        private fun bubbleBackground(
            context: Context, outgoing: Boolean, firstInGroup: Boolean
        ): Drawable {
            val dark = Glass.isDark(context)
            val key = "${theme.id}|${bubbleStyle.id}|$outgoing|$firstInGroup|$dark"
            // Clone from the cached constant state: sharing one
            // Drawable instance between bubbles makes them fight
            // over bounds (wrong corners on differently sized rows).
            bubbleCache[key]?.let { cached ->
                return cached.constantState?.newDrawable() ?: cached
            }
            val density = context.resources.displayMetrics.density
            val big = 9f * density
            val tail = 2f * density
            val radii = floatArrayOf(big, big, big, big, big, big, big, big)
            if (firstInGroup) {
                // WhatsApp tail: top-right mine, top-left theirs.
                if (outgoing) {
                    radii[2] = tail; radii[3] = tail
                } else {
                    radii[0] = tail; radii[1] = tail
                }
            }
            val base: GradientDrawable = when {
                bubbleStyle == BubbleStyle.GRADIENT && outgoing ->
                    GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(theme.blobs(dark)[1], theme.accentEnd)
                    )
                bubbleStyle == BubbleStyle.GRADIENT -> {
                    val blobs = theme.blobs(dark)
                    GradientDrawable(
                        GradientDrawable.Orientation.TL_BR,
                        intArrayOf(
                            withAlpha(blobs[0], if (dark) 0.55f else 0.45f),
                            withAlpha(blobs[2], if (dark) 0.45f else 0.35f)
                        )
                    )
                }
                bubbleStyle == BubbleStyle.SOLID && outgoing ->
                    GradientDrawable().apply { setColor(theme.accentEnd) }
                outgoing -> GradientDrawable().apply {
                    setColor(if (dark) 0xFF005C4B.toInt() else 0xFFD9FDD3.toInt())
                }
                else -> GradientDrawable().apply {
                    setColor(if (dark) 0xFF1F2C34.toInt() else 0xFFFFFFFF.toInt())
                }
            }
            base.cornerRadii = radii
            if (bubbleCache.size > 24) bubbleCache.clear()
            bubbleCache[key] = base
            return base.constantState?.newDrawable() ?: base
        }

        private fun withAlpha(color: Int, fraction: Float): Int =
            Color.argb(
                (255 * fraction).toInt().coerceIn(0, 255),
                Color.red(color), Color.green(color), Color.blue(color)
            )

        /** Small flat rounded chip (date, reaction, notice, quote). */
        private fun flatChip(
            context: Context, fill: Int, radiusDp: Float
        ): GradientDrawable = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = radiusDp *
                context.resources.displayMetrics.density
            setColor(fill)
        }

        override fun onCreateViewHolder(
            parent: ViewGroup, viewType: Int
        ): RecyclerView.ViewHolder {
            if (viewType == VIEW_SECURITY) {
                val ctx = parent.context
                val density = ctx.resources.displayMetrics.density
                fun dp(v: Int) = (v * density).toInt()
                val chip = TextView(ctx).apply {
                    gravity = Gravity.CENTER
                    textSize = 12.5f
                    setLineSpacing(0f, 1.25f)
                    setPadding(dp(14), dp(8), dp(14), dp(8))
                    isClickable = true
                    isFocusable = true
                    setOnClickListener { onSecurityTap() }
                }
                val wrap = LinearLayout(ctx).apply {
                    orientation = LinearLayout.VERTICAL
                    gravity = Gravity.CENTER_HORIZONTAL
                    setPadding(dp(28), dp(10), dp(28), dp(4))
                    addView(
                        chip,
                        LinearLayout.LayoutParams(
                            LinearLayout.LayoutParams.WRAP_CONTENT,
                            LinearLayout.LayoutParams.WRAP_CONTENT
                        )
                    )
                }
                return SecurityHolder(wrap, chip)
            }
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_message, parent, false)
            return Holder(view)
        }

        override fun onBindViewHolder(
            rawHolder: RecyclerView.ViewHolder, rawPosition: Int
        ) {
            if (rawHolder is SecurityHolder) {
                val holder = rawHolder
                val ctx = holder.itemView.context
                val dark = Glass.isDark(ctx)
                // WhatsApp's yellow encryption notice.
                holder.chip.text = securityText
                holder.chip.background = flatChip(
                    ctx,
                    if (dark) 0xFF182229.toInt() else 0xFFFDF3C6.toInt(),
                    8f
                )
                holder.chip.setTextColor(
                    if (dark) 0xFFFFD279.toInt() else 0xFF54656F.toInt()
                )
                holder.chip.elevation =
                    1f * ctx.resources.displayMetrics.density
                return
            }
            val holder = rawHolder as Holder
            val position = rawPosition - 1
            val message = messages[position]
            val previous = messages.getOrNull(position - 1)
            val density = holder.itemView.resources.displayMetrics.density
            fun dp(v: Float) = (v * density).toInt()
            val ctx = holder.itemView.context
            val dark = Glass.isDark(ctx)

            // Date chip once per day, date only (no time on it).
            val newDay = previous == null ||
                !isSameDay(previous.timestamp, message.timestamp)
            if (newDay) {
                holder.dateChip.visibility = View.VISIBLE
                holder.dateChip.text = formatDateLabel(ctx, message.timestamp)
                holder.dateChip.background = flatChip(
                    ctx,
                    if (dark) 0xFF182229.toInt() else 0xFFFFFFFF.toInt(),
                    8f
                )
                holder.dateChip.setTextColor(
                    ContextCompat.getColor(ctx, R.color.ios_secondary_label)
                )
            } else {
                holder.dateChip.visibility = View.GONE
            }

            val groupedWithPrevious = previous != null &&
                previous.outgoing == message.outgoing &&
                previous.senderId == message.senderId &&
                message.timestamp - previous.timestamp <= 2 * 60 * 1000L &&
                !newDay
            val firstInGroup = !groupedWithPrevious

            val params = holder.itemView.layoutParams as ViewGroup.MarginLayoutParams
            params.topMargin = dp(if (groupedWithPrevious) 2f else 8f)
            holder.itemView.layoutParams = params

            holder.row.translationX = 0f
            val align = if (message.outgoing) Gravity.END else Gravity.START
            holder.row.gravity = align
            (holder.bubbleWrap.layoutParams as LinearLayout.LayoutParams)
                .gravity = align

            // Group chats label incoming bubbles with the sender's
            // name, inside the bubble, in a per-sender colour.
            val showSender = !message.outgoing &&
                message.senderName.isNotBlank() && !groupedWithPrevious
            if (showSender) {
                holder.senderName.visibility = View.VISIBLE
                holder.senderName.text = message.senderName
                holder.senderName.setTextColor(
                    senderColor(message.senderId.ifBlank { message.senderName })
                )
            } else {
                holder.senderName.visibility = View.GONE
            }

            // Quoted reply inside the bubble: accent edge + tint.
            val showQuote = message.replyToText.isNotBlank() &&
                !message.deleted
            if (showQuote) {
                holder.quoteBox.visibility = View.VISIBLE
                holder.quote.text = message.replyToText
                holder.quoteBox.background = flatChip(
                    ctx,
                    when {
                        message.outgoing && dark -> 0xFF025144.toInt()
                        message.outgoing -> 0xFFC7E8C0.toInt()
                        dark -> 0xFF182229.toInt()
                        else -> 0xFFF0F2F5.toInt()
                    },
                    6f
                )
                holder.quoteAccent.setBackgroundColor(
                    ContextCompat.getColor(ctx, R.color.ios_blue)
                )
            } else {
                holder.quoteBox.visibility = View.GONE
            }

            val extra = try {
                JSONObject(message.extra)
            } catch (e: Exception) {
                JSONObject()
            }
            // Photo inside the bubble, corners rounded like WhatsApp.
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
                    holder.image.outlineProvider =
                        object : ViewOutlineProvider() {
                            override fun getOutline(
                                view: View, outline: android.graphics.Outline
                            ) {
                                outline.setRoundRect(
                                    0, 0, view.width, view.height,
                                    6f * density
                                )
                            }
                        }
                    holder.image.clipToOutline = true
                } else {
                    holder.image.visibility = View.GONE
                }
            } else {
                holder.image.visibility = View.GONE
            }
            val photoShown = holder.image.visibility == View.VISIBLE

            // Voice note: play button, waveform bars, duration,
            // sender avatar — the WhatsApp voice bubble shape.
            val isVoice = message.kind == MsgKind.VOICE && !message.deleted
            if (isVoice) {
                holder.voiceRow.visibility = View.VISIBLE
                val playing = playingUid == message.uid
                holder.voicePlay.text = if (playing) "❚❚" else "▶"
                holder.voicePlay.setTextColor(
                    ContextCompat.getColor(ctx, R.color.ios_blue)
                )
                holder.voicePlay.background = GradientDrawable().apply {
                    shape = GradientDrawable.OVAL
                    setColor(
                        when {
                            message.outgoing && dark -> 0xFF025144.toInt()
                            message.outgoing -> 0xFFC7E8C0.toInt()
                            dark -> 0xFF2A3942.toInt()
                            else -> 0xFFF0F2F5.toInt()
                        }
                    )
                }
                holder.voiceWave.text = waveform(message.uid)
                holder.voiceWave.setTextColor(
                    if (playing) {
                        ContextCompat.getColor(ctx, R.color.ios_blue)
                    } else {
                        ContextCompat.getColor(
                            ctx, R.color.ios_tertiary_label
                        )
                    }
                )
                val progress = if (extra.has("receiving")) {
                    " · " + ctx.getString(
                        R.string.media_receiving,
                        extra.optInt("receiving", 0),
                        extra.optInt("total", 0)
                    )
                } else ""
                holder.voiceDuration.text =
                    MediaTools.formatDuration(
                        extra.optLong("durationMs", 0L)
                    ) + progress
                val avatarName = when {
                    message.outgoing -> ctx.getString(R.string.you)
                    message.senderName.isNotBlank() -> message.senderName
                    else -> "?"
                }
                Avatar.bind(
                    holder.voiceAvatar, avatarName,
                    message.senderId.ifBlank { message.uid }
                )
            } else {
                holder.voiceRow.visibility = View.GONE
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
                        .ifEmpty {
                            if (photoShown) ""
                            else ctx.getString(R.string.photo_label)
                        }
                }
                message.kind == MsgKind.VOICE -> ""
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
                else -> message.text
            }
            val isSticker = message.kind == MsgKind.STICKER &&
                !message.deleted
            holder.text.text = richText +
                if (message.starred && !message.deleted) " ★" else ""
            holder.text.visibility =
                if (richText.isEmpty()) View.GONE else View.VISIBLE
            holder.text.textSize = if (isSticker) 64f else 16.5f
            holder.text.setTypeface(
                null,
                if (message.deleted) Typeface.ITALIC else Typeface.NORMAL
            )
            holder.text.setTextColor(
                when {
                    message.kind == MsgKind.SOS && !message.deleted ->
                        ContextCompat.getColor(ctx, R.color.ios_red)
                    else -> ContextCompat.getColor(ctx, R.color.ios_label)
                }
            )
            val maxWidth = (holder.itemView.resources
                .displayMetrics.widthPixels * 0.78f).toInt()
            holder.text.maxWidth = maxWidth - dp(18f)
            holder.quote.maxWidth = maxWidth - dp(30f)

            // Bubble padding reserves room for the in-bubble meta:
            // beside short text, on its own line otherwise, and
            // overlaid on a caption-less photo.
            val photoOverlay = photoShown && richText.isEmpty() &&
                !showQuote && !showSender
            val metaBesideText = !photoOverlay && !photoShown &&
                !isVoice && !message.edited &&
                !showQuote && !showSender &&
                richText.isNotEmpty() && !richText.contains('\n') &&
                richText.length <= 30
            if (isSticker) {
                holder.text.setPadding(0, 0, 0, 0)
                holder.bubble.background = null
                holder.bubble.elevation = 0f
                holder.bubble.setPadding(0, 0, 0, dp(20f))
            } else {
                holder.bubble.elevation = 1f * density
                holder.bubble.background = bubbleBackground(
                    ctx, message.outgoing, firstInGroup
                )
                val pad = if (photoShown) dp(3f) else dp(9f)
                holder.bubble.setPadding(
                    pad, if (photoShown && !showSender && !showQuote) {
                        dp(3f)
                    } else {
                        dp(6f)
                    },
                    if (metaBesideText) dp(9f) else pad,
                    when {
                        photoOverlay -> dp(3f)
                        metaBesideText -> dp(6f)
                        else -> dp(20f)
                    }
                )
                if (metaBesideText) {
                    // Reserve the meta's width at the text's end so
                    // time + ticks sit on the same line, WhatsApp
                    // style, instead of overlapping the words.
                    holder.text.setPadding(
                        0, 0, dp(if (message.outgoing) 76f else 58f), 0
                    )
                } else {
                    holder.text.setPadding(0, 0, 0, 0)
                }
            }
            if (photoShown && richText.isNotEmpty()) {
                holder.text.setPadding(dp(6f), dp(5f), dp(6f), 0)
            }

            // Time + ticks inside the bubble, on every message.
            bindMeta(holder, message, photoOverlay, dark)

            // Reactions overlap the bubble's bottom edge.
            val reactions = listOf(message.reactionMine, message.reactionTheirs)
                .filter { it.isNotBlank() }
            if (reactions.isNotEmpty() && !message.deleted) {
                holder.reaction.visibility = View.VISIBLE
                holder.reaction.text = reactions.joinToString(" ")
                holder.reaction.background = flatChip(
                    ctx,
                    if (dark) 0xFF1F2C34.toInt() else 0xFFFFFFFF.toInt(),
                    999f
                )
                val lp = holder.reaction.layoutParams
                    as FrameLayout.LayoutParams
                lp.gravity = Gravity.BOTTOM or
                    if (message.outgoing) Gravity.END else Gravity.START
                lp.marginStart = dp(10f)
                lp.marginEnd = dp(10f)
                holder.reaction.layoutParams = lp
                holder.reaction.translationY = dp(11f).toFloat()
                // Room below so the pill never covers the next bubble.
                holder.row.setPadding(0, 0, 0, dp(13f))
            } else {
                holder.reaction.visibility = View.GONE
                holder.reaction.translationY = 0f
                holder.row.setPadding(0, 0, 0, 0)
            }

            val longPress = View.OnLongClickListener { view ->
                Haptics.perform(view, Haptics.Kind.LONG_PRESS)
                onLongPress(message)
                true
            }
            holder.bubble.setOnClickListener { onTap(message) }
            holder.text.setOnClickListener { onTap(message) }
            holder.voiceRow.setOnClickListener { onTap(message) }
            holder.image.setOnClickListener { onTap(message) }
            holder.bubble.setOnLongClickListener(longPress)
            holder.text.setOnLongClickListener(longPress)
            holder.voiceRow.setOnLongClickListener(longPress)
            holder.image.setOnLongClickListener(longPress)
            holder.quoteBox.setOnLongClickListener(longPress)
            holder.senderName.setOnLongClickListener(longPress)
            // Newest bubble rises in; already-seen ones stay put so
            // scrolling and refreshes never replay the animation.
            val isNew = seenUids.add(message.uid)
            if (isNew && position == messages.lastIndex && messages.size > 1) {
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

        /**
         * "9:41 PM" plus, for my messages, the WhatsApp ticks:
         * clock while waiting/scheduled, one grey tick sent, two
         * grey ticks delivered (or acked by group members), two
         * blue ticks read. Incoming messages show the time only.
         */
        private fun bindMeta(
            holder: Holder, message: ChatMessage,
            photoOverlay: Boolean, dark: Boolean
        ) {
            val ctx = holder.itemView.context
            val density = ctx.resources.displayMetrics.density
            val isScheduled = Scheduling.isPending(
                message.scheduledAt, System.currentTimeMillis()
            )
            val shownAt = if (isScheduled) {
                message.scheduledAt
            } else {
                message.timestamp
            }
            val time = SimpleDateFormat(
                "h:mm a", Settings.locale(ctx)
            ).format(Date(shownAt))
            val editedPrefix = if (message.edited && !message.deleted) {
                "edited "
            } else {
                ""
            }
            val ticks = when {
                !message.outgoing || message.deleted -> ""
                isScheduled ||
                    message.status == MsgStatus.WAITING -> " ◷"
                message.status == MsgStatus.READ -> " ✓✓"
                message.status == MsgStatus.DELIVERED ||
                    message.ackedBy.isNotEmpty() -> " ✓✓"
                else -> " ✓"
            }
            val full = editedPrefix + time + ticks
            val span = SpannableString(full)
            if (ticks.isNotEmpty()) {
                val tickColor = when {
                    message.status == MsgStatus.READ && !isScheduled ->
                        ContextCompat.getColor(ctx, R.color.wa_tick_read)
                    photoOverlay -> Color.WHITE
                    else -> ContextCompat.getColor(
                        ctx, R.color.ios_secondary_label
                    )
                }
                span.setSpan(
                    ForegroundColorSpan(tickColor),
                    full.length - ticks.trim().length, full.length,
                    Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
                )
            }
            holder.status.text = span
            holder.status.setTextColor(
                if (photoOverlay) {
                    Color.WHITE
                } else {
                    ContextCompat.getColor(
                        ctx, R.color.ios_secondary_label
                    )
                }
            )
            holder.status.background = if (photoOverlay) {
                flatChip(ctx, 0x66000000, 999f)
            } else {
                null
            }
            holder.status.setPadding(
                if (photoOverlay) (7f * density).toInt() else 0,
                if (photoOverlay) (2f * density).toInt() else 0,
                if (photoOverlay) (7f * density).toInt() else 0,
                if (photoOverlay) (2f * density).toInt() else 0
            )
            val lp = holder.status.layoutParams as FrameLayout.LayoutParams
            lp.gravity = Gravity.BOTTOM or Gravity.END
            lp.marginEnd = ((if (photoOverlay) 8f else 9f) * density).toInt()
            lp.bottomMargin = ((if (photoOverlay) 8f else 4f) * density).toInt()
            holder.status.layoutParams = lp
        }

        /** Deterministic waveform bars for a voice note. */
        private fun waveform(uid: String): String {
            val bars = charArrayOf('▁', '▂', '▃', '▄', '▅', '▆', '▇')
            var seed = uid.hashCode()
            return buildString {
                repeat(20) {
                    seed = seed * 31 + it * 7
                    append(bars[Math.abs(seed) % bars.size])
                }
            }
        }

        private fun senderColor(key: String): Int {
            val palette = intArrayOf(
                0xFFE91E63.toInt(), 0xFF9C27B0.toInt(),
                0xFF3F51B5.toInt(), 0xFF009688.toInt(),
                0xFFFF5722.toInt(), 0xFF795548.toInt(),
                0xFF607D8B.toInt(), 0xFFF44336.toInt(),
                0xFF008069.toInt(), 0xFF7B1FA2.toInt()
            )
            return palette[Math.abs(key.hashCode()) % palette.size]
        }

        private fun isSameDay(a: Long, b: Long): Boolean {
            val ca = Calendar.getInstance().apply { timeInMillis = a }
            val cb = Calendar.getInstance().apply { timeInMillis = b }
            return ca.get(Calendar.YEAR) == cb.get(Calendar.YEAR) &&
                ca.get(Calendar.DAY_OF_YEAR) == cb.get(Calendar.DAY_OF_YEAR)
        }

        /** Date only: Today / Yesterday / weekday / calendar date. */
        private fun formatDateLabel(context: Context, timestamp: Long): String {
            val locale = Settings.locale(context)
            val now = System.currentTimeMillis()
            if (isSameDay(timestamp, now)) {
                // "Today %1$s" with no time gives the localized word.
                return context.getString(R.string.today_time, "").trim()
                    .ifBlank { "Today" }
            }
            val yesterday = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, -1)
            }
            if (isSameDay(timestamp, yesterday.timeInMillis)) {
                return context.getString(R.string.yesterday)
            }
            val weekAgo = Calendar.getInstance().apply {
                add(Calendar.DAY_OF_YEAR, -7)
            }
            val thisYear = Calendar.getInstance().get(Calendar.YEAR) ==
                Calendar.getInstance().apply {
                    timeInMillis = timestamp
                }.get(Calendar.YEAR)
            return when {
                timestamp > weekAgo.timeInMillis ->
                    SimpleDateFormat("EEEE", locale)
                        .format(Date(timestamp))
                thisYear -> SimpleDateFormat("MMM d", locale)
                    .format(Date(timestamp))
                else -> SimpleDateFormat("MMM d, yyyy", locale)
                    .format(Date(timestamp))
            }
        }

        class SecurityHolder(view: View, val chip: TextView) :
            RecyclerView.ViewHolder(view)

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val dateChip: TextView = view.findViewById(R.id.dateChip)
            val row: LinearLayout = view.findViewById(R.id.messageRow)
            val bubbleWrap: FrameLayout = view.findViewById(R.id.bubbleWrap)
            val bubble: LinearLayout = view.findViewById(R.id.bubble)
            val senderName: TextView = view.findViewById(R.id.senderNameText)
            val quoteBox: LinearLayout = view.findViewById(R.id.quoteBox)
            val quoteAccent: View = view.findViewById(R.id.quoteAccent)
            val quote: TextView = view.findViewById(R.id.quoteText)
            val image: ImageView = view.findViewById(R.id.messageImage)
            val voiceRow: LinearLayout = view.findViewById(R.id.voiceRow)
            val voicePlay: TextView = view.findViewById(R.id.voicePlay)
            val voiceWave: TextView = view.findViewById(R.id.voiceWave)
            val voiceDuration: TextView =
                view.findViewById(R.id.voiceDuration)
            val voiceAvatar: TextView = view.findViewById(R.id.voiceAvatar)
            val text: TextView = view.findViewById(R.id.messageText)
            val reaction: TextView = view.findViewById(R.id.reactionText)
            val status: TextView = view.findViewById(R.id.statusText)
        }

        companion object {
            private const val VIEW_SECURITY = 0
            private const val VIEW_MESSAGE = 1
        }
    }

    /**
     * WhatsApp header/composer glyphs drawn in code (video camera,
     * phone handset, paper plane) since no drawables may be added.
     * Stroke icons inherit the ImageButton tint; the plane is
     * filled white on the green send circle.
     */
    private class HeaderIconDrawable(
        private val kind: Kind
    ) : Drawable() {

        enum class Kind { VIDEO, PHONE, SEND_PLANE }

        private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.STROKE
            strokeCap = Paint.Cap.ROUND
            strokeJoin = Paint.Join.ROUND
        }
        private var alphaValue = 255
        private var tintColor: Int? = null

        override fun draw(canvas: Canvas) {
            val b = bounds
            if (b.isEmpty) return
            val w = b.width().toFloat()
            val h = b.height().toFloat()
            paint.alpha = alphaValue
            tintColor?.let { paint.color = it }
            paint.strokeWidth = w * 0.085f
            when (kind) {
                Kind.VIDEO -> {
                    paint.style = Paint.Style.STROKE
                    val body = RectF(
                        b.left + w * 0.06f, b.top + h * 0.28f,
                        b.left + w * 0.62f, b.top + h * 0.72f
                    )
                    canvas.drawRoundRect(body, w * 0.10f, w * 0.10f, paint)
                    val wedge = Path().apply {
                        moveTo(b.left + w * 0.62f, b.top + h * 0.44f)
                        lineTo(b.left + w * 0.94f, b.top + h * 0.30f)
                        lineTo(b.left + w * 0.94f, b.top + h * 0.70f)
                        lineTo(b.left + w * 0.62f, b.top + h * 0.56f)
                    }
                    canvas.drawPath(wedge, paint)
                }
                Kind.PHONE -> {
                    paint.style = Paint.Style.STROKE
                    val handset = Path().apply {
                        moveTo(b.left + w * 0.30f, b.top + h * 0.14f)
                        cubicTo(
                            b.left + w * 0.14f, b.top + h * 0.30f,
                            b.left + w * 0.20f, b.top + h * 0.52f,
                            b.left + w * 0.36f, b.top + h * 0.68f
                        )
                        cubicTo(
                            b.left + w * 0.52f, b.top + h * 0.84f,
                            b.left + w * 0.74f, b.top + h * 0.90f,
                            b.left + w * 0.88f, b.top + h * 0.82f
                        )
                    }
                    canvas.drawPath(handset, paint)
                    // Earpiece / mouthpiece caps.
                    canvas.drawLine(
                        b.left + w * 0.20f, b.top + h * 0.22f,
                        b.left + w * 0.38f, b.top + h * 0.14f, paint
                    )
                    canvas.drawLine(
                        b.left + w * 0.74f, b.top + h * 0.74f,
                        b.left + w * 0.90f, b.top + h * 0.86f, paint
                    )
                }
                Kind.SEND_PLANE -> {
                    paint.style = Paint.Style.FILL
                    val plane = Path().apply {
                        moveTo(b.left + w * 0.08f, b.top + h * 0.52f)
                        lineTo(b.left + w * 0.94f, b.top + h * 0.10f)
                        lineTo(b.left + w * 0.62f, b.top + h * 0.94f)
                        lineTo(b.left + w * 0.46f, b.top + h * 0.64f)
                        close()
                    }
                    canvas.drawPath(plane, paint)
                }
            }
        }

        override fun setAlpha(alpha: Int) {
            alphaValue = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: android.graphics.ColorFilter?) {
            paint.colorFilter = colorFilter
            invalidateSelf()
        }

        override fun setTint(tintColor: Int) {
            this.tintColor = tintColor
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT
    }

    companion object {
        const val EXTRA_CONTACT_ID = "contact_id"
        const val EXTRA_CONTACT_NAME = "contact_name"
        const val EXTRA_GROUP_ID = "group_id"
        const val EXTRA_CHANNEL_ID = "channel_id"
    }
}
