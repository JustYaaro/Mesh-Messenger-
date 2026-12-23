package com.justyaaro.meshmessenger

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.Typeface
import android.os.Build
import android.os.Bundle
import android.text.Editable
import android.text.InputType
import android.text.TextWatcher
import android.view.Gravity
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Switch
import android.widget.Toast
import android.graphics.BitmapFactory
import android.net.Uri
import java.io.File
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * iOS-style home: Messages list (large title, search, blue unread dots)
 * and a Profile tab (Settings-style grouped cards) behind an iOS tab bar.
 * First launch routes to the welcome page and profile setup; existing
 * installs (ID already created) skip straight here.
 */
class MainActivity : SecureActivity() {

    private lateinit var statusText: TextView
    private lateinit var permissionButton: TextView
    private lateinit var emptyState: View
    private lateinit var emptyContactsText: TextView
    private lateinit var searchInput: EditText
    private lateinit var contactsAdapter: ContactsAdapter
    private lateinit var chatsPane: View
    private lateinit var profilePane: View
    private lateinit var nearbyPane: View
    private lateinit var settingsPane: View

    private var allRows: List<ChatRow> = emptyList()
    private var selectedTab = 0 // 0 chats, 1 profile, 2 nearby, 3 settings
    private var capsuleLayoutHooked = false
    private var capsulePositioned = false
    private var showArchived = false
    /** Chat filter chip: all|unread|groups|starred|folder:<name>. */
    private var selectedFilter = "all"
    private var pendingExportPassphrase: String? = null
    private var pendingImportText: String? = null

    private val photoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) saveProfilePhoto(uri)
        }

    private val refreshListener: () -> Unit = { refresh() }

    // Phase 4 design state.
    private var auroraAnimator: Glass.AuroraAnimator? = null
    private var radarView: MeshRadarView? = null
    private var lastRadarUpdateMs = 0L
    private val activityListener: (String, Boolean) -> Unit =
        { senderId, relayed ->
            auroraAnimator?.setActivity(
                MeshEngine.neighbourCount(), MeshEngine.packetsLastMinute()
            )
            if (selectedTab == 2) {
                radarView?.pulse(senderId, relayed)
                val now = System.currentTimeMillis()
                if (now - lastRadarUpdateMs > 2_000L) {
                    lastRadarUpdateMs = now
                    updateRadarNodes()
                }
            }
        }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            startMeshService()
            refresh()
        }


    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        if (!Identity.welcomeSeen(this)) {
            if (Identity.hasId(this)) {
                // Existing install from before the welcome page: don't force
                // onboarding, just mark it seen and continue as before.
                Identity.markWelcomeSeen(this)
            } else {
                startActivity(Intent(this, WelcomeActivity::class.java))
                finish()
                return
            }
        }

        setContentView(R.layout.activity_main)
        auroraAnimator = Glass.AuroraAnimator(this, Glass.applyAurora(this))

        statusText = findViewById(R.id.statusText)
        permissionButton = findViewById(R.id.permissionButton)
        emptyState = findViewById(R.id.emptyState)
        emptyContactsText = findViewById(R.id.emptyContactsText)
        searchInput = findViewById(R.id.searchInput)
        // WhatsApp-clean hint; from:/type:/after: filters still work.
        searchInput.hint = getString(R.string.search_hint)
        chatsPane = findViewById(R.id.chatsPane)
        profilePane = findViewById(R.id.profilePane)
        nearbyPane = findViewById(R.id.nearbyPane)
        settingsPane = findViewById(R.id.settingsPane)

        permissionButton.setOnClickListener { requestNeededPermissions() }
        Glass.pressable(permissionButton)
        Glass.pressable(findViewById(R.id.addContactButton), 0.9f)
        Glass.pressable(findViewById(R.id.archivedToggle), 0.98f)
        findViewById<ImageButton>(R.id.addContactButton).setOnClickListener {
            showComposeMenu()
        }
        findViewById<View>(R.id.tabChats).setOnClickListener { selectTab(0) }
        findViewById<View>(R.id.tabProfile).setOnClickListener { selectTab(1) }
        findViewById<View>(R.id.tabNearby).setOnClickListener { selectTab(2) }
        findViewById<View>(R.id.tabSettings).setOnClickListener { selectTab(3) }
        findViewById<View>(R.id.archivedToggle).setOnClickListener {
            showArchived = !showArchived
            refresh()
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })

        // Filter chips (All/Unread/Groups/Starred/custom folders),
        // inserted under the search field in Liquid Glass style.
        val chipsScroll = android.widget.HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply {
                topMargin = dp(10)
                marginStart = dp(12)
                marginEnd = dp(12)
            }
        }
        val chipsRow = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            tag = "filterChipsRow"
        }
        chipsScroll.addView(chipsRow)
        (chatsPane as android.widget.LinearLayout).addView(chipsScroll, 3)

        contactsAdapter = ContactsAdapter(
            onClick = { row, view -> openChat(row.chatKey(), view) },
            onLongPress = { row ->
                when {
                    row.channel != null -> showChannelMenu(row.channel)
                    row.group != null -> showGroupMenu(row.group)
                    row.contact != null -> showChatMenu(row.contact)
                }
            }
        )
        val list = findViewById<RecyclerView>(R.id.contactsList)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = contactsAdapter

        bindProfileTab()
        selectTab(0)
        requestNeededPermissions()
    }

    override fun onResume() {
        super.onResume()
        if (!::contactsAdapter.isInitialized) return
        MeshEngine.listeners.add(refreshListener)
        MeshEngine.activityListeners.add(activityListener)
        auroraAnimator?.setActivity(
            MeshEngine.neighbourCount(), MeshEngine.packetsLastMinute()
        )
        auroraAnimator?.start()
        startMeshService()
        refresh()
    }

    override fun onPause() {
        MeshEngine.listeners.remove(refreshListener)
        MeshEngine.activityListeners.remove(activityListener)
        auroraAnimator?.stop()
        super.onPause()
    }

    private fun selectTab(tab: Int) {
        if (tab != selectedTab) {
            Haptics.perform(
                findViewById(R.id.tabBar), Haptics.Kind.TAB
            )
        }
        selectedTab = tab
        // Exactly one pane visible; cancel any running animation and
        // reset transforms so rapid tab tapping can't leave a pane
        // half-faded or offset over the selected one.
        listOf(chatsPane, profilePane, nearbyPane, settingsPane)
            .forEachIndexed { i, pane ->
                pane.animate().cancel()
                pane.alpha = 1f
                pane.translationX = 0f
                pane.translationY = 0f
                pane.visibility = if (i == tab) View.VISIBLE else View.GONE
            }
        // Force a full repaint of the aurora backdrop on switch.
        window.decorView.invalidate()
        // No pane entrance on tab switch: tabs are peers used dozens
        // of times a session, so the pane swaps instantly and only
        // the capsule slide shows where you landed.
        val blue = ContextCompat.getColor(this, R.color.ios_blue)
        val gray = Color.parseColor("#8E8E93")
        val icons = listOf(
            R.id.tabChatsIcon, R.id.tabProfileIcon,
            R.id.tabNearbyIcon, R.id.tabSettingsIcon
        )
        val labels = listOf(
            R.id.tabChatsLabel, R.id.tabProfileLabel,
            R.id.tabNearbyLabel, R.id.tabSettingsLabel
        )
        slideTabCapsule(tab)
        icons.forEachIndexed { i, id ->
            findViewById<ImageView>(id).setColorFilter(if (i == tab) blue else gray)
        }
        labels.forEachIndexed { i, id ->
            findViewById<TextView>(id).setTextColor(if (i == tab) blue else gray)
        }
        when (tab) {
            1 -> refreshProfileTab()
            2 -> refreshNearby()
            3 -> refreshSettings()
        }
    }

    /**
     * Slides the glass capsule behind the selected tab (Liquid Glass).
     * Geometry comes from the actual laid-out tab bounds: the capsule is
     * inset 6dp top/bottom inside the bar and 2dp inside the tab segment,
     * so icon+label (centered in the full-height tab) sit centered in it.
     */
    private fun slideTabCapsule(tab: Int) {
        val bar = findViewById<View>(R.id.tabBar)
        if (!capsuleLayoutHooked) {
            capsuleLayoutHooked = true
            // Rotation / resize / font-scale change: snap, don't animate.
            bar.addOnLayoutChangeListener { _, l, t, r, b, ol, ot, orr, ob ->
                if (r - l != orr - ol || b - t != ob - ot) {
                    positionTabCapsule(selectedTab, animate = false)
                }
            }
        }
        positionTabCapsule(tab, animate = true)
    }

    private fun positionTabCapsule(tab: Int, animate: Boolean) {
        val bar = findViewById<View>(R.id.tabBar)
        val capsule = findViewById<View>(R.id.tabCapsule)
        val tabView = findViewById<View>(
            listOf(R.id.tabChats, R.id.tabProfile, R.id.tabNearby, R.id.tabSettings)[tab]
        )
        bar.post {
            if (bar.width == 0 || bar.height == 0 || tabView.width == 0) return@post
            val insetV = dp(6)
            val insetH = dp(2)
            val params = capsule.layoutParams as FrameLayout.LayoutParams
            params.width = tabView.width - insetH * 2
            params.height = bar.height - insetV * 2
            params.gravity = Gravity.TOP or Gravity.START
            params.topMargin = insetV
            params.leftMargin = 0
            params.marginStart = 0
            capsule.layoutParams = params
            // Tab bounds are relative to the inner row; add its offset.
            val row = tabView.parent as View
            val target = (row.left + tabView.left + insetH).toFloat()
            if (!animate || !capsulePositioned) {
                capsule.animate().cancel()
                capsule.translationX = target
            } else {
                capsule.animate().cancel()
                capsule.animate().translationX(target)
                    .setStartDelay(0).setDuration(240)
                    .setInterpolator(Glass.spring).start()
            }
            capsulePositioned = true
        }
    }

    private fun refresh() {
        auroraAnimator?.setActivity(
            MeshEngine.neighbourCount(), MeshEngine.packetsLastMinute()
        )
        Store.purgeExpired(this)
        statusText.text = MeshEngine.statusText
        permissionButton.visibility =
            if (MeshEngine.hasBlePermissions(this)) View.GONE else View.VISIBLE

        val contactRows = Store.contacts(this).map { contact ->
            ChatRow(
                contact = contact,
                lastMessage = Store.lastMessage(this, contact.id),
                unread = Store.unreadCount(this, contact.id)
            )
        }
        val groupRows = Store.groups(this).map { group ->
            ChatRow(
                contact = null,
                group = group,
                lastMessage = Store.lastMessage(this, group.chatKey()),
                unread = Store.unreadCount(this, group.chatKey()),
                draft = Store.draft(this, group.chatKey())
            )
        }
        val channelRows = Store.channels(this).map { channel ->
            ChatRow(
                contact = null,
                channel = channel,
                lastMessage = Store.lastMessage(this, channel.chatKey()),
                unread = Store.unreadCount(this, channel.chatKey()),
                draft = Store.draft(this, channel.chatKey())
            )
        }
        val contactRowsWithDrafts = contactRows.map {
            it.copy(draft = Store.draft(this, it.chatKey()))
        }
        allRows = (contactRowsWithDrafts + groupRows + channelRows).sortedWith(
            compareByDescending<ChatRow> { it.pinned() }
                .thenByDescending { it.lastMessage?.timestamp ?: 0L }
                .thenBy { it.title().lowercase() }
        )
        val archivedCount = allRows.count { it.archived() }
        val toggle = findViewById<TextView>(R.id.archivedToggle)
        toggle.visibility = if (archivedCount > 0) View.VISIBLE else View.GONE
        toggle.text = if (showArchived) getString(R.string.hide_archived_count, archivedCount)
        else getString(R.string.archived_count, archivedCount)
        refreshFilterChips()
        applyFilter()
        when (selectedTab) {
            1 -> refreshProfileTab()
            2 -> refreshNearby()
        }
    }

    private fun refreshFilterChips() {
        val row = (chatsPane as android.widget.LinearLayout)
            .findViewWithTag<android.widget.LinearLayout>("filterChipsRow")
            ?: return
        row.removeAllViews()
        val chips = mutableListOf(
            "all" to getString(R.string.filter_all),
            "unread" to getString(R.string.filter_unread),
            "groups" to getString(R.string.filter_groups),
            "starred" to getString(R.string.filter_starred)
        )
        for (folder in Store.folderNames(this)) {
            chips += "folder:$folder" to folder
        }
        if (chips.none { it.first == selectedFilter }) {
            selectedFilter = "all"
        }
        for ((key, label) in chips) {
            val selected = key == selectedFilter
            val chip = TextView(this).apply {
                text = label
                textSize = 14f
                setTextColor(
                    if (selected) Color.WHITE
                    else ContextCompat.getColor(
                        this@MainActivity, R.color.ios_label
                    )
                )
                setBackgroundResource(
                    if (selected) R.drawable.bg_send_circle
                    else R.drawable.bg_glass_chip
                )
                elevation = dp(3).toFloat()
                setPadding(dp(14), dp(7), dp(14), dp(7))
                isClickable = true
                isFocusable = true
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginEnd = dp(8) }
                setOnClickListener {
                    selectedFilter = key
                    refreshFilterChips()
                    applyFilter()
                }
            }
            Glass.pressable(chip, 0.95f)
            row.addView(chip)
        }
    }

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
        message.kind == MsgKind.STICKER -> message.text
        else -> message.text
    }

    private fun applyFilter() {
        val rawQuery = searchInput.text.toString().trim()
        val query = SearchQuery.parse(rawQuery)
        var visible = allRows.filter { it.archived() == showArchived }
        visible = when {
            selectedFilter == "unread" -> visible.filter { it.unread > 0 }
            selectedFilter == "groups" -> visible.filter { it.group != null }
            selectedFilter == "starred" -> {
                val starredKeys = Store.starredMessages(this)
                    .map { it.first }.toSet()
                visible.filter { it.chatKey() in starredKeys }
            }
            selectedFilter.startsWith("folder:") -> {
                val folder = selectedFilter.removePrefix("folder:")
                visible.filter { it.folder() == folder }
            }
            else -> visible
        }
        val rows = if (query.isEmpty()) visible else visible.mapNotNull { row ->
            val matchingMessage = Store.messages(this, row.chatKey())
                .lastOrNull { message ->
                    SearchQuery.matches(
                        query, row.title(), message.kind,
                        message.text + " " + message.extra,
                        message.timestamp, message.deleted
                    )
                }
            val plainNameMatch = query.from.isEmpty() &&
                query.type.isEmpty() && query.afterMs == 0L &&
                query.beforeMs == 0L && query.text.isNotEmpty() &&
                (row.title().lowercase().contains(query.text) ||
                    Identity.format(row.chatId()).lowercase()
                        .contains(query.text) ||
                    row.chatId().lowercase().contains(query.text))
            when {
                matchingMessage != null -> row.copy(
                    searchSnippet = previewText(matchingMessage)
                )
                plainNameMatch -> row
                else -> null
            }
        }
        contactsAdapter.submit(rows)
        when {
            allRows.isEmpty() -> {
                emptyState.visibility = View.VISIBLE
                emptyContactsText.text = getString(R.string.no_contacts)
            }
            rows.isEmpty() -> {
                emptyState.visibility = View.VISIBLE
                emptyContactsText.text = getString(R.string.no_results)
            }
            else -> emptyState.visibility = View.GONE
        }
    }

    // ---- Compose menu: new chat / new group / scan QR ----

    private fun showComposeMenu() {
        val actions = arrayOf(
            getString(R.string.compose_add_by_id),
            getString(R.string.compose_new_group),
            getString(R.string.compose_new_channel),
            getString(R.string.compose_scan_qr),
            getString(R.string.compose_my_qr),
            getString(R.string.compose_starred),
            getString(R.string.compose_sos)
        )
        AlertDialog.Builder(this)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showAddContactDialog()
                    1 -> showCreateGroup()
                    2 -> showCreateChannel()
                    3 -> startActivity(
                        Intent(this, QrActivity::class.java)
                            .putExtra(QrActivity.EXTRA_SCAN, true)
                    )
                    4 -> startActivity(Intent(this, QrActivity::class.java))
                    5 -> showStarred()
                    6 -> showSosDialog()
                }
            }
            .show()
    }

    private fun showCreateChannel() {
        val input = EditText(this).apply {
            hint = getString(R.string.channel_name_hint)
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.compose_new_channel)
            .setMessage(getString(R.string.channel_create_desc))
            .setView(input)
            .setPositiveButton(R.string.create) { _, _ ->
                val name = input.text.toString().trim()
                if (name.isEmpty()) return@setPositiveButton
                val random = java.security.SecureRandom()
                val channelId = buildString {
                    repeat(Identity.ID_LENGTH) {
                        append(
                            Identity.ALPHABET[
                                random.nextInt(Identity.ALPHABET.length)
                            ]
                        )
                    }
                }
                val channel = Channel(
                    id = channelId, name = name.take(60),
                    ownerId = Identity.myId(this),
                    ownerPub = Crypto.mySigningPublicB64(this),
                    mine = true, subscribed = true
                )
                Store.saveChannel(this, channel)
                refresh()
                Toast.makeText(
                    this, R.string.channel_created, Toast.LENGTH_LONG
                ).show()
                startActivity(
                    Intent(this, ChatActivity::class.java)
                        .putExtra(ChatActivity.EXTRA_CHANNEL_ID, channel.id)
                        .putExtra(ChatActivity.EXTRA_CONTACT_NAME, channel.name)
                )
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showStarred() {
        val starred = Store.starredMessages(this)
        if (starred.isEmpty()) {
            Toast.makeText(
                this, R.string.starred_empty, Toast.LENGTH_LONG
            ).show()
            return
        }
        val labels = starred.map { (chatKey, message) ->
            chatTitleFor(chatKey) + ": " + previewText(message)
        }.toTypedArray()
        AlertDialog.Builder(this)
            .setTitle(R.string.starred_title)
            .setItems(labels) { _, which ->
                openChat(starred[which].first)
            }
            .setNegativeButton(R.string.close, null)
            .show()
    }

    private fun chatTitleFor(chatKey: String): String = when {
        chatKey.startsWith("G:") ->
            Store.group(this, chatKey.removePrefix("G:"))?.name ?: chatKey
        chatKey.startsWith("C:") ->
            Store.channel(this, chatKey.removePrefix("C:"))?.name ?: chatKey
        else -> Store.contact(this, chatKey)?.displayName()
            ?: Identity.format(chatKey)
    }

    private fun openChat(chatKey: String, source: View? = null) {
        val intent = Intent(this, ChatActivity::class.java)
            .putExtra(ChatActivity.EXTRA_CONTACT_NAME, chatTitleFor(chatKey))
        when {
            chatKey.startsWith("G:") -> intent.putExtra(
                ChatActivity.EXTRA_GROUP_ID, chatKey.removePrefix("G:")
            )
            chatKey.startsWith("C:") -> intent.putExtra(
                ChatActivity.EXTRA_CHANNEL_ID, chatKey.removePrefix("C:")
            )
            else -> intent.putExtra(ChatActivity.EXTRA_CONTACT_ID, chatKey)
        }
        startActivity(intent, Glass.openChatOptions(this, source))
    }

    private fun showSosDialog() {
        val input = EditText(this).apply {
            hint = getString(R.string.sos_message_hint)
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.sos_title)
            .setMessage(getString(R.string.sos_desc))
            .setView(input)
            .setPositiveButton(R.string.sos_send) { _, _ ->
                val text = input.text.toString().trim()
                    .ifBlank { getString(R.string.sos_default_text) }
                // Location only when already permitted (in-context
                // permission lives in the chat SOS flow); a recent
                // last-known fix is attached when available.
                var lat = ""
                var lng = ""
                if (ContextCompat.checkSelfPermission(
                        this, Manifest.permission.ACCESS_FINE_LOCATION
                    ) == PackageManager.PERMISSION_GRANTED
                ) {
                    try {
                        val manager = getSystemService(
                            Context.LOCATION_SERVICE
                        ) as? android.location.LocationManager
                        val last = listOf(
                            android.location.LocationManager.GPS_PROVIDER,
                            android.location.LocationManager.NETWORK_PROVIDER
                        ).mapNotNull { provider ->
                            try {
                                manager?.getLastKnownLocation(provider)
                            } catch (e: Exception) {
                                null
                            }
                        }.maxByOrNull { it.time }
                        if (last != null &&
                            System.currentTimeMillis() - last.time <
                            10 * 60_000L
                        ) {
                            lat = last.latitude.toString()
                            lng = last.longitude.toString()
                        }
                    } catch (e: Exception) {
                        // SOS goes out without location.
                    }
                }
                Haptics.perform(
                    findViewById(R.id.tabBar), Haptics.Kind.SOS
                )
                val addressed = MeshEngine.sendSos(
                    text, lat, lng,
                    if (lat.isNotEmpty()) {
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

    private fun showChannelMenu(channel: Channel) {
        val actions = mutableListOf<String>()
        actions += if (channel.pinned) getString(R.string.unpin)
        else getString(R.string.pin)
        actions += if (channel.archived) getString(R.string.unarchive)
        else getString(R.string.archive)
        actions += if (channel.muted) getString(R.string.unmute)
        else getString(R.string.mute)
        if (!channel.mine) {
            actions += if (channel.subscribed) {
                getString(R.string.channel_unsubscribe)
            } else {
                getString(R.string.channel_subscribe)
            }
        }
        actions += getString(R.string.move_to_folder)
        actions += getString(R.string.channel_delete)
        AlertDialog.Builder(this)
            .setTitle(channel.name)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.pin), getString(R.string.unpin) ->
                        Store.updateChannel(this, channel.id) {
                            it.copy(pinned = !it.pinned)
                        }
                    getString(R.string.archive),
                    getString(R.string.unarchive) ->
                        Store.updateChannel(this, channel.id) {
                            it.copy(archived = !it.archived)
                        }
                    getString(R.string.mute), getString(R.string.unmute) ->
                        Store.updateChannel(this, channel.id) {
                            it.copy(muted = !it.muted)
                        }
                    getString(R.string.channel_subscribe) ->
                        Store.updateChannel(this, channel.id) {
                            it.copy(subscribed = true)
                        }
                    getString(R.string.channel_unsubscribe) ->
                        Store.updateChannel(this, channel.id) {
                            it.copy(subscribed = false)
                        }
                    getString(R.string.move_to_folder) ->
                        pickFolder(channel.folder) { folder ->
                            Store.updateChannel(this, channel.id) {
                                it.copy(folder = folder)
                            }
                            refresh()
                        }
                    getString(R.string.channel_delete) -> confirmAction(
                        getString(R.string.channel_delete_q, channel.name)
                    ) {
                        Store.deleteChannel(this, channel.id)
                        refresh()
                    }
                }
                refresh()
            }
            .show()
    }

    private fun pickFolder(current: String, onPick: (String) -> Unit) {
        val input = EditText(this).apply {
            hint = getString(R.string.folder_name_hint)
            setText(current)
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.move_to_folder)
            .setView(input)
            .setPositiveButton(R.string.save) { _, _ ->
                onPick(input.text.toString().trim().take(30))
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun showCreateGroup() {
        val contacts = Store.contacts(this).filter { !it.blocked }
        if (contacts.isEmpty()) {
            Toast.makeText(
                this, R.string.add_contact_first_group, Toast.LENGTH_LONG
            ).show()
            return
        }
        val nameInput = EditText(this).apply {
            hint = getString(R.string.group_name_hint)
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.new_group)
            .setView(nameInput)
            .setPositiveButton(R.string.next) { _, _ ->
                val name = nameInput.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, R.string.give_group_name, Toast.LENGTH_SHORT)
                        .show()
                    return@setPositiveButton
                }
                pickGroupMembers(name, contacts)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun pickGroupMembers(name: String, contacts: List<Contact>) {
        val checked = BooleanArray(contacts.size)
        AlertDialog.Builder(this)
            .setTitle(R.string.add_members)
            .setMultiChoiceItems(
                contacts.map { it.displayName() }.toTypedArray(), checked
            ) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton(R.string.create) { _, _ ->
                val chosen = contacts.filterIndexed { i, _ -> checked[i] }
                if (chosen.isEmpty()) {
                    Toast.makeText(
                        this, R.string.pick_member, Toast.LENGTH_SHORT
                    ).show()
                    return@setPositiveButton
                }
                createGroup(name, chosen)
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    private fun createGroup(name: String, chosen: List<Contact>) {
        val myId = Identity.myId(this)
        val random = java.security.SecureRandom()
        val groupId = buildString {
            repeat(Identity.ID_LENGTH) {
                append(Identity.ALPHABET[random.nextInt(Identity.ALPHABET.length)])
            }
        }
        val group = Group(
            id = groupId,
            name = name,
            creatorId = myId,
            members = listOf(myId) + chosen.map { it.id },
            keyB64 = Crypto.newGroupKeyB64()
        )
        Store.saveGroup(this, group)
        var queued = 0
        for (member in chosen) {
            if (!MeshEngine.inviteToGroup(group, member.id)) queued++
        }
        refresh()
        Toast.makeText(
            this,
            if (queued == 0) getString(R.string.group_created)
            else getString(R.string.group_created_queued, queued),
            Toast.LENGTH_LONG
        ).show()
        startActivity(
            Intent(this, ChatActivity::class.java)
                .putExtra(ChatActivity.EXTRA_GROUP_ID, group.id)
                .putExtra(ChatActivity.EXTRA_CONTACT_NAME, group.name)
        )
    }

    private fun showGroupMenu(group: Group) {
        val actions = mutableListOf<String>()
        actions += if (group.pinned) getString(R.string.unpin) else getString(R.string.pin)
        actions += if (group.archived) getString(R.string.unarchive) else getString(R.string.archive)
        actions += if (group.muted) getString(R.string.unmute) else getString(R.string.mute)
        actions += getString(R.string.disappearing_messages)
        actions += getString(R.string.move_to_folder)
        actions += getString(R.string.clear_history)
        actions += if (group.left) getString(R.string.delete_group) else getString(R.string.leave_group)
        AlertDialog.Builder(this)
            .setTitle(group.name)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.pin), getString(R.string.unpin) -> Store.updateGroup(this, group.id) {
                        it.copy(pinned = !it.pinned)
                    }
                    getString(R.string.archive), getString(R.string.unarchive) -> Store.updateGroup(this, group.id) {
                        it.copy(archived = !it.archived)
                    }
                    getString(R.string.mute), getString(R.string.unmute) -> Store.updateGroup(this, group.id) {
                        it.copy(muted = !it.muted)
                    }
                    getString(R.string.disappearing_messages) ->
                        pickDisappearingTimer(group.chatKey())
                    getString(R.string.move_to_folder) ->
                        pickFolder(group.folder) { folder ->
                            Store.updateGroup(this, group.id) {
                                it.copy(folder = folder)
                            }
                            refresh()
                        }
                    getString(R.string.clear_history) -> confirmAction(
                        getString(R.string.clear_history_in_group, group.name)
                    ) {
                        Store.clearHistory(this, group.chatKey())
                        Store.clearUnread(this, group.chatKey())
                        refresh()
                    }
                    getString(R.string.leave_group) -> confirmAction(getString(R.string.leave_group_q, group.name)) {
                        val myId = Identity.myId(this)
                        val updated = group.copy(
                            members = group.members - myId, left = true
                        )
                        Store.saveGroup(this, updated)
                        group.members.forEach {
                            if (it != myId) {
                                MeshEngine.sendGroupUpdate(updated, "leave", it)
                            }
                        }
                        refresh()
                    }
                    getString(R.string.delete_group) -> confirmAction(
                        getString(R.string.delete_group_q, group.name)
                    ) {
                        Store.deleteGroup(this, group.id)
                        Crypto.forgetGroup(this, group.id)
                        refresh()
                    }
                }
                refresh()
            }
            .show()
    }

    // ---- Chat list management ----

    private fun showChatMenu(contact: Contact) {
        val actions = mutableListOf<String>()
        actions += if (contact.pinned) getString(R.string.unpin) else getString(R.string.pin)
        actions += if (contact.archived) getString(R.string.unarchive) else getString(R.string.archive)
        actions += if (contact.muted) getString(R.string.unmute) else getString(R.string.mute)
        actions += if (contact.blocked) getString(R.string.unblock) else getString(R.string.block)
        actions += getString(R.string.disappearing_messages)
        actions += getString(R.string.move_to_folder)
        actions += getString(R.string.clear_history)
        actions += getString(R.string.delete_chat)
        AlertDialog.Builder(this)
            .setTitle(contact.displayName())
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    getString(R.string.pin), getString(R.string.unpin) -> Store.updateContact(this, contact.id) {
                        it.copy(pinned = !it.pinned)
                    }
                    getString(R.string.archive), getString(R.string.unarchive) -> Store.updateContact(this, contact.id) {
                        it.copy(archived = !it.archived)
                    }
                    getString(R.string.mute), getString(R.string.unmute) -> Store.updateContact(this, contact.id) {
                        it.copy(muted = !it.muted)
                    }
                    getString(R.string.block), getString(R.string.unblock) -> Store.updateContact(this, contact.id) {
                        it.copy(blocked = !it.blocked)
                    }
                    getString(R.string.disappearing_messages) ->
                        pickDisappearingTimer(contact.id)
                    getString(R.string.move_to_folder) ->
                        pickFolder(contact.folder) { folder ->
                            Store.updateContact(this, contact.id) {
                                it.copy(folder = folder)
                            }
                            refresh()
                        }
                    getString(R.string.clear_history) -> confirmAction(
                        getString(R.string.clear_history_with, contact.displayName())
                    ) {
                        Store.clearHistory(this, contact.id)
                        Store.clearUnread(this, contact.id)
                        refresh()
                    }
                    getString(R.string.delete_chat) -> confirmAction(
                        getString(R.string.delete_chat_q, contact.displayName())
                    ) {
                        Store.deleteContact(this, contact.id)
                        Crypto.forgetContact(this, contact.id)
                        refresh()
                    }
                }
                refresh()
            }
            .show()
    }

    /** Per-chat disappearing timer from the chat-list long-press menu. */
    private fun pickDisappearingTimer(chatKey: String) {
        SecurityUi.showDisappearPicker(
            this, Store.disappearTimer(this, chatKey)
        ) { seconds ->
            Store.setDisappearTimer(this, chatKey, seconds)
            if (chatKey.startsWith("G:")) {
                Store.group(this, chatKey.removePrefix("G:"))?.let { group ->
                    MeshEngine.sendToGroup(group, Wire.disappear(seconds), null)
                }
            } else {
                MeshEngine.sendPayload(chatKey, Wire.disappear(seconds), null)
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

    private fun confirmAction(message: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton(R.string.yes) { _, _ -> action() }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    // ---- Nearby tab ----

    private fun refreshNearby() {
        val container = findViewById<android.widget.LinearLayout>(R.id.nearbyContainer)
        container.setPadding(dp(16), dp(12), dp(16), dp(28))
        container.removeAllViews()
        container.addView(largeTitle(getString(R.string.nearby_title)))
        container.addView(secondaryText(
            getString(R.string.nearby_desc)
        ))
        container.addView(actionRow(getString(R.string.sos_title), danger = true) {
            showSosDialog()
        })
        container.addView(secondaryText(
            getString(
                R.string.mesh_stats,
                MeshEngine.neighbourCount(),
                MeshEngine.carriedCount(),
                getString(
                    if (MeshEngine.wifiAwareActive()) R.string.wifi_radio_on
                    else R.string.wifi_radio_off
                )
            )
        ))
        val directConnected = MeshEngine.wifiDirectConnectedId()
        container.addView(secondaryText(
            when {
                directConnected != null -> getString(
                    R.string.wifi_direct_connected,
                    Identity.format(directConnected)
                )
                MeshEngine.wifiDirectActive() -> getString(
                    R.string.wifi_direct_searching,
                    MeshEngine.wifiDirectPeerCount()
                )
                else -> getString(R.string.wifi_direct_off)
            }
        ))
        // Phase 5 version gossip: a contact on a newer app version
        // is the offline update channel — ask them to share the APK.
        val myVersion = MeshEngine.myAppVersion(this)
        var newerPeer: Contact? = null
        for (candidate in Store.contacts(this)) {
            if (!VersionGossip.isNewer(candidate.appVersion, myVersion)) continue
            val current = newerPeer
            if (current == null ||
                VersionGossip.compare(candidate.appVersion, current.appVersion) > 0
            ) {
                newerPeer = candidate
            }
        }
        if (newerPeer != null) {
            container.addView(infoCard(
                getString(
                    R.string.newer_version_nearby,
                    newerPeer.displayName(),
                    newerPeer.appVersion,
                    myVersion
                )
            ))
        }
        // Phase 4 mesh radar: signal-strength rings, packet pulses,
        // relay hop dots. The list below stays the accessible path.
        container.addView(sectionLabel(getString(R.string.radar_title)))
        val radar = radarView ?: MeshRadarView(this).also { radarView = it }
        (radar.parent as? android.view.ViewGroup)?.removeView(radar)
        radar.youLabel = getString(R.string.radar_you)
        radar.layoutParams = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT, dp(320)
        ).apply { bottomMargin = dp(6) }
        radar.setBackgroundResource(R.drawable.bg_group_card)
        radar.elevation = dp(4).toFloat()
        radar.onNodeTap = { id ->
            val contact = Store.contact(this, id)
            val name = contact?.displayName() ?: Identity.format(id)
            openNearby(id, name, contact, radar)
        }
        container.addView(radar)
        updateRadarNodes()
        container.addView(secondaryText(getString(R.string.radar_desc)))
        val heard = Store.heard(this)
            .filterKeys { it != Identity.myId(this) }
            .entries.sortedByDescending { it.value }
        if (heard.isEmpty()) {
            container.addView(secondaryText(
                getString(R.string.nearby_empty)
            ))
            return
        }
        for ((id, lastSeen) in heard) {
            val contact = Store.contact(this, id)
            val name = contact?.displayName() ?: Identity.format(id)
            val row = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(dp(14), dp(11), dp(16), dp(11))
                isClickable = true
                isFocusable = true
                setBackgroundResource(R.drawable.bg_glass_row)
                elevation = dp(4).toFloat()
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                    android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { bottomMargin = dp(10) }
            }
            Glass.pressable(row, 0.98f)
            val avatar = TextView(this).apply {
                layoutParams = android.widget.LinearLayout.LayoutParams(dp(52), dp(52))
                gravity = android.view.Gravity.CENTER
                textSize = 21f
                setTypeface(null, Typeface.BOLD)
            }
            Avatar.bind(avatar, name, id)
            row.addView(avatar)
            val texts = android.widget.LinearLayout(this).apply {
                orientation = android.widget.LinearLayout.VERTICAL
                layoutParams = android.widget.LinearLayout.LayoutParams(
                    0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
                ).apply { marginStart = dp(12) }
            }
            texts.addView(TextView(this).apply {
                text = name
                textSize = 17f
                setTypeface(null, Typeface.BOLD)
                setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ios_label))
            })
            texts.addView(TextView(this).apply {
                text = buildString {
                    append("${Identity.format(id)} · ${lastHeardText(lastSeen)}")
                    if (contact != null) append(getString(R.string.in_contacts))
                    if (!contact?.appVersion.isNullOrBlank()) {
                        append(
                            getString(
                                R.string.peer_version_suffix, contact!!.appVersion
                            )
                        )
                    }
                }
                textSize = 14f
                setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.ios_secondary_label)
                )
            })
            row.addView(texts)
            row.setOnClickListener {
                if (contact != null) {
                    openChat(id, row)
                } else {
                    val input = EditText(this).apply {
                        hint = getString(R.string.name_for_id, Identity.format(id))
                        setPadding(dp(20), dp(12), dp(20), dp(12))
                    }
                    AlertDialog.Builder(this)
                        .setTitle(getString(R.string.add_id_title, Identity.format(id)))
                        .setView(input)
                        .setPositiveButton(R.string.add) { _, _ ->
                            Store.upsertContact(this, id, input.text.toString().trim())
                            MeshEngine.sendProfile(id)
                            refresh()
                            Toast.makeText(this, R.string.contact_added, Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton(R.string.cancel, null)
                        .show()
                }
            }
            container.addView(row)
        }
    }

    /**
     * Feeds the radar: live neighbours carry real RSSI; older heard
     * IDs (from Store) sit by age. Capped so a dense crowd stays
     * readable; the list below always shows everyone.
     */
    private fun updateRadarNodes() {
        val radar = radarView ?: return
        val myId = Identity.myId(this)
        val byId = LinkedHashMap<String, RadarNode>()
        for ((id, rssi, lastSeen) in MeshEngine.neighbourSnapshot()) {
            if (id == myId) continue
            val contact = Store.contact(this, id)
            byId[id] = RadarNode(
                id = id,
                label = contact?.displayName() ?: Identity.format(id),
                rssi = rssi,
                lastSeenMs = lastSeen,
                isContact = contact != null
            )
        }
        for ((id, lastSeen) in Store.heard(this)) {
            if (id == myId || byId.containsKey(id)) continue
            val contact = Store.contact(this, id)
            byId[id] = RadarNode(
                id = id,
                label = contact?.displayName() ?: Identity.format(id),
                rssi = RadarNode.UNKNOWN_RSSI,
                lastSeenMs = lastSeen,
                isContact = contact != null
            )
        }
        val nodes = byId.values
            .sortedByDescending { it.lastSeenMs }
            .take(24)
        radar.setNodes(nodes)
        radar.contentDescription = if (nodes.isEmpty()) {
            getString(R.string.radar_empty)
        } else {
            getString(
                R.string.radar_summary, nodes.size,
                MeshEngine.neighbourCount()
            )
        }
    }

    /** Radar node / nearby row tap: chat if contact, else add-contact. */
    private fun openNearby(
        id: String, name: String, contact: Contact?, source: View?
    ) {
        if (contact != null) {
            openChat(id, source)
            return
        }
        val input = EditText(this).apply {
            hint = getString(R.string.name_for_id, Identity.format(id))
            setPadding(dp(20), dp(12), dp(20), dp(12))
        }
        val dialog = AlertDialog.Builder(this)
            .setTitle(getString(R.string.add_id_title, Identity.format(id)))
            .setView(input)
            .setPositiveButton(R.string.add) { _, _ ->
                Store.upsertContact(this, id, input.text.toString().trim())
                MeshEngine.sendProfile(id)
                refresh()
                Toast.makeText(this, R.string.contact_added, Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
        Glass.blurBehind(dialog)
    }

    private fun lastHeardText(timestamp: Long): String {
        val diff = System.currentTimeMillis() - timestamp
        return when {
            diff < 60_000L -> getString(R.string.heard_just_now)
            diff < 60 * 60_000L -> getString(R.string.heard_min_ago, diff / 60_000L)
            diff < 24 * 60 * 60_000L -> getString(R.string.heard_hr_ago, diff / 3_600_000L)
            else -> getString(R.string.heard_days_ago, diff / 86_400_000L)
        }
    }

    // ---- Settings tab ----

    private fun refreshSettings() {
        val container = findViewById<android.widget.LinearLayout>(R.id.settingsContainer)
        container.removeAllViews()
        container.addView(largeTitle(getString(R.string.settings_title)))

        container.addView(sectionLabel(getString(R.string.section_messages)))
        container.addView(switchRow(
            getString(R.string.notifications), Settings.notifications(this)
        ) { Settings.setNotifications(this, it) })
        container.addView(switchRow(
            getString(R.string.read_receipts), Settings.readReceipts(this)
        ) { Settings.setReadReceipts(this, it) })
        container.addView(switchRow(
            getString(R.string.typing_indicator), Settings.typingIndicator(this)
        ) { Settings.setTypingIndicator(this, it) })

        container.addView(sectionLabel(getString(R.string.section_speed)))
        container.addView(switchRow(
            getString(R.string.fast_mode), Settings.fastMode(this)
        ) {
            Settings.setFastMode(this, it)
            MeshEngine.applySpeedMode()
        })
        container.addView(secondaryText(
            getString(R.string.fast_mode_desc)
        ))
        container.addView(switchRow(
            getString(R.string.wifi_aware), Settings.wifiAware(this)
        ) {
            Settings.setWifiAware(this, it)
            MeshEngine.applyWifiAwareSetting()
            if (it) requestNeededPermissions()
        })
        container.addView(secondaryText(
            getString(R.string.wifi_aware_desc)
        ))
        container.addView(switchRow(
            getString(R.string.wifi_direct), Settings.wifiDirect(this)
        ) {
            Settings.setWifiDirect(this, it)
            MeshEngine.applyWifiDirectSetting()
            if (it) requestNeededPermissions()
        })
        container.addView(secondaryText(
            getString(R.string.wifi_direct_desc)
        ))

        // ---- Phase 5 battery + radio diagnostics ----
        container.addView(sectionLabel(getString(R.string.section_battery)))
        container.addView(switchRow(
            getString(R.string.adaptive_battery),
            Settings.adaptiveBattery(this)
        ) {
            Settings.setAdaptiveBattery(this, it)
            MeshEngine.applySpeedMode()
            window.decorView.post { refreshSettings() }
        })
        container.addView(secondaryText(
            getString(R.string.adaptive_battery_desc)
        ))
        container.addView(switchRow(
            getString(R.string.battery_saver),
            Settings.batterySaver(this)
        ) {
            Settings.setBatterySaver(this, it)
            MeshEngine.applySpeedMode()
            window.decorView.post { refreshSettings() }
        })
        container.addView(secondaryText(
            getString(R.string.battery_saver_desc)
        ))
        val radio = MeshEngine.radioInfo()
        val modeLabel = getString(
            when (radio.dutyMode) {
                DutyMode.FAST -> R.string.power_mode_fast
                DutyMode.BALANCED -> R.string.power_mode_balanced
                DutyMode.SAVER -> R.string.power_mode_saver
                DutyMode.DEEP_SAVER -> R.string.power_mode_deep
            }
        )
        container.addView(secondaryText(
            if (radio.batteryLevel >= 0) {
                getString(
                    R.string.power_status, modeLabel, radio.batteryLevel,
                    if (radio.charging) {
                        getString(R.string.power_charging_suffix)
                    } else ""
                )
            } else modeLabel
        ))
        container.addView(sectionLabel(getString(R.string.section_radio)))
        val yes = getString(R.string.radio_yes)
        val no = getString(R.string.radio_no)
        val cap = when {
            radio.learnedCap > 0 -> radio.learnedCap
            radio.quirkCap > 0 -> radio.quirkCap
            else -> 0
        }
        container.addView(infoCard(
            getString(
                R.string.radio_diagnostics,
                android.os.Build.MANUFACTURER ?: "?",
                android.os.Build.MODEL ?: "?",
                android.os.Build.VERSION.SDK_INT,
                if (radio.extendedSupported) yes else no,
                radio.maxAdvDataLength,
                radio.fragmentPayload,
                if (cap > 0) getString(R.string.radio_cap_suffix, cap)
                else "",
                if (radio.multipleAdvertisement) yes else no,
                if (radio.offloadedFiltering) yes else no,
                if (radio.offloadedBatching) yes else no,
                if (radio.le2mPhy) yes else no,
                if (radio.leCodedPhy) yes else no
            )
        ))
        container.addView(actionRow(getString(R.string.radio_reset_tuning)) {
            MeshEngine.resetRadioTuning()
            Toast.makeText(
                this, R.string.radio_tuning_reset, Toast.LENGTH_LONG
            ).show()
            refreshSettings()
        })

        container.addView(sectionLabel(getString(R.string.section_security)))
        container.addView(switchRow(
            getString(R.string.app_lock), AppLock.isEnabled(this)
        ) { enabled ->
            if (enabled) {
                promptSetPin { refreshSettings() }
            } else {
                promptVerifyPin(getString(R.string.app_lock_enter_pin)) { ok ->
                    if (ok) {
                        AppLock.disable(this)
                        Toast.makeText(
                            this, R.string.app_lock_disabled, Toast.LENGTH_SHORT
                        ).show()
                    }
                    refreshSettings()
                }
            }
        })
        container.addView(secondaryText(getString(R.string.app_lock_desc)))
        if (AppLock.isEnabled(this)) {
            container.addView(actionRow(getString(R.string.app_lock_change_pin)) {
                promptVerifyPin(getString(R.string.app_lock_enter_pin)) { ok ->
                    if (ok) promptSetPin { refreshSettings() }
                    else refreshSettings()
                }
            })
            container.addView(actionRow(
                getString(
                    R.string.lock_timeout_row,
                    SecurityUi.lockTimeoutLabel(this, AppLock.timeoutSeconds(this))
                )
            ) {
                val options = AppLock.TIMEOUT_OPTIONS
                val labels = options.map {
                    SecurityUi.lockTimeoutLabel(this, it)
                }.toTypedArray()
                AlertDialog.Builder(this)
                    .setTitle(R.string.lock_timeout)
                    .setItems(labels) { _, which ->
                        AppLock.setTimeoutSeconds(this, options[which])
                        refreshSettings()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            })
        }
        container.addView(switchRow(
            getString(R.string.screenshot_protection),
            Settings.screenshotProtection(this)
        ) {
            Settings.setScreenshotProtection(this, it)
            applyScreenshotProtection()
        })
        container.addView(secondaryText(
            getString(R.string.screenshot_protection_desc)
        ))
        container.addView(actionRow(getString(R.string.rotate_keys)) {
            Crypto.rotateEphemeralIfNeeded(this, force = true)
            MeshEngine.broadcastProfileToContacts()
            Toast.makeText(this, R.string.keys_rotated, Toast.LENGTH_LONG).show()
        })
        container.addView(secondaryText(getString(R.string.security_info_desc)))

        container.addView(sectionLabel(getString(R.string.language)))
        val languageCodes = Settings.LANGUAGES
        val languageNames = listOf(
            getString(R.string.language_english),
            getString(R.string.language_myanmar),
            getString(R.string.language_urdu),
            getString(R.string.language_hindi),
            getString(R.string.language_bengali),
            getString(R.string.language_arabic)
        )
        val currentLanguage = languageCodes
            .indexOf(Settings.language(this)).coerceAtLeast(0)
        container.addView(actionRow(
            getString(R.string.language_row, languageNames[currentLanguage])
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.language)
                .setItems(languageNames.toTypedArray()) { _, which ->
                    Settings.setLanguage(this, languageCodes[which])
                    recreate()
                }
                .show()
        })

        container.addView(sectionLabel(getString(R.string.section_appearance)))
        val appearanceNames = listOf(getString(R.string.appearance_system), getString(R.string.appearance_light), getString(R.string.appearance_dark))
        container.addView(actionRow(
            getString(R.string.appearance_row, appearanceNames[Settings.appearance(this)])
        ) {
            AlertDialog.Builder(this)
                .setTitle(R.string.appearance)
                .setItems(appearanceNames.toTypedArray()) { _, which ->
                    Settings.setAppearance(this, which)
                    recreate()
                }
                .show()
        })

        // ---- Phase 4 design ----
        container.addView(sectionLabel(getString(R.string.section_design)))
        container.addView(switchRow(
            getString(R.string.haptics), Settings.haptics(this)
        ) { enabled ->
            Settings.setHaptics(this, enabled)
            if (enabled) {
                Haptics.perform(
                    findViewById(R.id.tabBar), Haptics.Kind.REACTION
                )
            }
        })
        container.addView(secondaryText(getString(R.string.haptics_desc)))
        container.addView(switchRow(
            getString(R.string.animated_aurora),
            Settings.animatedAurora(this)
        ) { enabled ->
            Settings.setAnimatedAurora(this, enabled)
            auroraAnimator?.stop()
            if (enabled) auroraAnimator?.start()
        })
        container.addView(secondaryText(
            getString(R.string.animated_aurora_desc)
        ))
        val bubbleStyleNames = listOf(
            getString(R.string.bubble_style_glass),
            getString(R.string.bubble_style_gradient),
            getString(R.string.bubble_style_solid)
        )
        container.addView(actionRow(
            getString(
                R.string.bubble_style_row,
                bubbleStyleNames[Settings.bubbleStyle(this).ordinal]
            )
        ) {
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.bubble_style)
                .setItems(bubbleStyleNames.toTypedArray()) { _, which ->
                    Settings.setBubbleStyle(
                        this, BubbleStyle.values()[which]
                    )
                    refreshSettings()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            Glass.blurBehind(dialog)
        })
        val iconNames = listOf(
            getString(R.string.app_icon_blue),
            getString(R.string.app_icon_green),
            getString(R.string.app_icon_purple),
            getString(R.string.app_icon_dark)
        )
        container.addView(actionRow(
            getString(
                R.string.app_icon_row,
                iconNames[Settings.iconVariant(this).ordinal]
            )
        ) {
            val dialog = AlertDialog.Builder(this)
                .setTitle(R.string.app_icon)
                .setItems(iconNames.toTypedArray()) { _, which ->
                    AppIcons.apply(this, IconVariant.values()[which])
                    Toast.makeText(
                        this, R.string.app_icon_changed, Toast.LENGTH_LONG
                    ).show()
                    refreshSettings()
                }
                .setNegativeButton(R.string.cancel, null)
                .show()
            Glass.blurBehind(dialog)
        })
        container.addView(actionRow(getString(R.string.how_it_works)) {
            startActivity(
                Intent(this, WelcomeActivity::class.java)
                    .putExtra(WelcomeActivity.EXTRA_REOPEN, true)
            )
        })
        container.addView(actionRow(getString(R.string.invite_share_apk)) {
            InviteShare.shareApk(this)
        })
        container.addView(secondaryText(getString(R.string.invite_desc)))

        container.addView(sectionLabel(getString(R.string.section_about)))
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            "?"
        }
        container.addView(infoCard(getString(R.string.about_app, version)))

        container.addView(sectionLabel(getString(R.string.section_backup)))
        container.addView(actionRow(getString(R.string.backup_export)) {
            promptBackupPassphrase(confirm = true) { passphrase ->
                pendingExportPassphrase = passphrase
                val intent = Intent(Intent.ACTION_CREATE_DOCUMENT).apply {
                    addCategory(Intent.CATEGORY_OPENABLE)
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TITLE, "mesh-messenger-backup.txt")
                }
                try {
                    @Suppress("DEPRECATION")
                    startActivityForResult(intent, REQUEST_BACKUP_EXPORT)
                } catch (e: Exception) {
                    Toast.makeText(
                        this, R.string.backup_export_failed,
                        Toast.LENGTH_LONG
                    ).show()
                }
            }
        })
        container.addView(actionRow(getString(R.string.backup_import)) {
            val intent = Intent(Intent.ACTION_OPEN_DOCUMENT).apply {
                addCategory(Intent.CATEGORY_OPENABLE)
                type = "*/*"
            }
            try {
                @Suppress("DEPRECATION")
                startActivityForResult(intent, REQUEST_BACKUP_IMPORT)
            } catch (e: Exception) {
                Toast.makeText(
                    this, R.string.backup_import_failed, Toast.LENGTH_LONG
                ).show()
            }
        })
        container.addView(secondaryText(getString(R.string.backup_desc)))

        container.addView(sectionLabel(getString(R.string.section_danger)))
        container.addView(actionRow(getString(R.string.clear_all_chats), danger = true) {
            confirmAction(getString(R.string.clear_all_q)) {
                Store.clearAllChats(this)
                refresh()
                Toast.makeText(this, R.string.all_chats_cleared, Toast.LENGTH_SHORT).show()
            }
        })
        container.addView(actionRow(getString(R.string.panic_wipe), danger = true) {
            // Double confirmation: this destroys the Mesh ID itself.
            confirmAction(getString(R.string.panic_wipe_q)) {
                AlertDialog.Builder(this)
                    .setTitle(R.string.panic_wipe)
                    .setMessage(R.string.panic_wipe_q2)
                    .setPositiveButton(R.string.panic_wipe_confirm) { _, _ ->
                        PanicWipe.wipe(this)
                        val intent = Intent(this, WelcomeActivity::class.java).apply {
                            flags = Intent.FLAG_ACTIVITY_NEW_TASK or
                                Intent.FLAG_ACTIVITY_CLEAR_TASK
                        }
                        startActivity(intent)
                        finish()
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
        })
        container.addView(secondaryText(getString(R.string.panic_wipe_desc)))

        // Developer credit, pinned as the very last line of Settings.
        container.addView(TextView(this).apply {
            text = "Made with ❤️ by Hussain"
            gravity = Gravity.CENTER
            textSize = 14f
            letterSpacing = 0.04f
            typeface = Typeface.create(
                Typeface.MONOSPACE, Typeface.BOLD_ITALIC
            )
            setTextColor(
                ContextCompat.getColor(
                    this@MainActivity, R.color.ios_secondary_label
                )
            )
            setPadding(dp(16), dp(28), dp(16), dp(8))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            )
        })
    }

    private fun promptBackupPassphrase(
        confirm: Boolean, onPassphrase: (String) -> Unit
    ) {
        val input = EditText(this).apply {
            hint = getString(R.string.backup_passphrase_hint)
            inputType = InputType.TYPE_CLASS_TEXT or
                InputType.TYPE_TEXT_VARIATION_PASSWORD
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(
                if (confirm) R.string.backup_export
                else R.string.backup_import
            )
            .setMessage(getString(R.string.backup_warning))
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                val passphrase = input.text.toString()
                if (passphrase.length < BackupCrypto.MIN_PASSPHRASE) {
                    Toast.makeText(
                        this, R.string.backup_passphrase_short,
                        Toast.LENGTH_LONG
                    ).show()
                    return@setPositiveButton
                }
                if (!confirm) {
                    onPassphrase(passphrase)
                    return@setPositiveButton
                }
                val confirmInput = EditText(this).apply {
                    hint = getString(
                        R.string.backup_passphrase_confirm_hint
                    )
                    inputType = InputType.TYPE_CLASS_TEXT or
                        InputType.TYPE_TEXT_VARIATION_PASSWORD
                    setPadding(dp(20), dp(16), dp(20), dp(16))
                }
                AlertDialog.Builder(this)
                    .setTitle(R.string.backup_export)
                    .setView(confirmInput)
                    .setPositiveButton(R.string.ok) { _, _ ->
                        if (confirmInput.text.toString() != passphrase) {
                            Toast.makeText(
                                this,
                                R.string.backup_passphrase_mismatch,
                                Toast.LENGTH_LONG
                            ).show()
                        } else {
                            onPassphrase(passphrase)
                        }
                    }
                    .setNegativeButton(R.string.cancel, null)
                    .show()
            }
            .setNegativeButton(R.string.cancel, null)
            .show()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(
        requestCode: Int, resultCode: Int, data: Intent?
    ) {
        super.onActivityResult(requestCode, resultCode, data)
        val uri = data?.data
        if (resultCode != RESULT_OK || uri == null) {
            pendingExportPassphrase = null
            return
        }
        when (requestCode) {
            REQUEST_BACKUP_EXPORT -> {
                val passphrase = pendingExportPassphrase
                pendingExportPassphrase = null
                if (passphrase == null) return
                Thread {
                    val envelope = Backup.export(this, passphrase)
                    var ok = false
                    if (envelope != null) {
                        try {
                            contentResolver.openOutputStream(uri)?.use {
                                it.write(envelope.toByteArray(Charsets.UTF_8))
                                ok = true
                            }
                        } catch (e: Exception) {
                            ok = false
                        }
                    }
                    runOnUiThread {
                        Toast.makeText(
                            this,
                            if (ok) R.string.backup_exported
                            else R.string.backup_export_failed,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }.start()
            }
            REQUEST_BACKUP_IMPORT -> {
                Thread {
                    val text = try {
                        contentResolver.openInputStream(uri)?.use { input ->
                            val bytes = input.readBytes()
                            if (bytes.size > 64 * 1024 * 1024) null
                            else String(bytes, Charsets.UTF_8)
                        }
                    } catch (e: Exception) {
                        null
                    }
                    runOnUiThread {
                        if (text == null || !BackupCrypto.isBackup(text)) {
                            Toast.makeText(
                                this, R.string.backup_import_failed,
                                Toast.LENGTH_LONG
                            ).show()
                            return@runOnUiThread
                        }
                        pendingImportText = text
                        promptBackupPassphrase(confirm = false) { passphrase ->
                            confirmAction(
                                getString(R.string.backup_import_q)
                            ) {
                                importBackup(passphrase)
                            }
                        }
                    }
                }.start()
            }
        }
    }

    private fun importBackup(passphrase: String) {
        val text = pendingImportText ?: return
        pendingImportText = null
        // Pause the mesh so incoming packets cannot write into the
        // store halfway through the restore.
        MeshEngine.stop()
        Thread {
            val result = Backup.import(this, text, passphrase)
            runOnUiThread {
                if (result == null) {
                    Toast.makeText(
                        this, R.string.backup_import_failed,
                        Toast.LENGTH_LONG
                    ).show()
                    startMeshService()
                    return@runOnUiThread
                }
                Toast.makeText(
                    this,
                    if (result.keyWillChange) {
                        getString(
                            R.string.backup_imported_key_change,
                            Identity.format(result.meshId)
                        )
                    } else {
                        getString(
                            R.string.backup_imported,
                            Identity.format(result.meshId)
                        )
                    },
                    Toast.LENGTH_LONG
                ).show()
                // Restart the mesh under the restored identity.
                MeshEngine.resetForWipe()
                startMeshService()
                recreate()
            }
        }.start()
    }

    /** PIN entry dialog; [onPin] gets the typed PIN, or null on cancel. */
    private fun promptPin(title: String, onPin: (String?) -> Unit) {
        val input = EditText(this).apply {
            hint = getString(R.string.app_lock_pin_hint)
            inputType = InputType.TYPE_CLASS_NUMBER or
                InputType.TYPE_NUMBER_VARIATION_PASSWORD
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle(title)
            .setView(input)
            .setPositiveButton(R.string.ok) { _, _ ->
                onPin(input.text.toString())
            }
            .setNegativeButton(R.string.cancel) { _, _ -> onPin(null) }
            .setOnCancelListener { onPin(null) }
            .show()
    }

    /** Set/change PIN: new PIN + confirmation, then enable the lock. */
    private fun promptSetPin(done: () -> Unit) {
        promptPin(getString(R.string.app_lock_set_pin)) { pin ->
            if (pin == null) {
                done()
                return@promptPin
            }
            if (!PinHash.isValidPin(pin)) {
                Toast.makeText(
                    this, R.string.app_lock_pin_invalid, Toast.LENGTH_LONG
                ).show()
                done()
                return@promptPin
            }
            promptPin(getString(R.string.app_lock_confirm_pin)) { confirm ->
                when {
                    confirm == null -> done()
                    confirm != pin -> {
                        Toast.makeText(
                            this, R.string.app_lock_pin_mismatch,
                            Toast.LENGTH_LONG
                        ).show()
                        done()
                    }
                    else -> {
                        AppLock.setPin(this, pin)
                        Toast.makeText(
                            this, R.string.app_lock_enabled, Toast.LENGTH_SHORT
                        ).show()
                        done()
                    }
                }
            }
        }
    }

    /** Verifies the current PIN for disabling/changing the lock. */
    private fun promptVerifyPin(title: String, done: (Boolean) -> Unit) {
        promptPin(title) { pin ->
            val ok = pin != null && AppLock.verifyPin(this, pin)
            if (pin != null && !ok) {
                Toast.makeText(
                    this, R.string.app_lock_wrong_pin, Toast.LENGTH_SHORT
                ).show()
            }
            done(ok)
        }
    }

    private fun dp(value: Int): Int =
        (value * resources.displayMetrics.density).toInt()

    private fun largeTitle(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 34f
        setTypeface(null, Typeface.BOLD)
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ios_label))
        setPadding(dp(4), 0, 0, dp(8))
    }

    private fun secondaryText(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 14f
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ios_secondary_label))
        setPadding(dp(4), dp(4), dp(4), dp(12))
    }

    private fun sectionLabel(text: String): TextView = TextView(this).apply {
        this.text = text
        textSize = 13f
        letterSpacing = 0.06f
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ios_secondary_label))
        setPadding(dp(16), dp(24), 0, dp(7))
    }

    private fun switchRow(
        label: String,
        initial: Boolean,
        onChange: (Boolean) -> Unit
    ): View {
        val row = android.widget.LinearLayout(this).apply {
            orientation = android.widget.LinearLayout.HORIZONTAL
            gravity = android.view.Gravity.CENTER_VERTICAL
            setBackgroundResource(R.drawable.bg_group_card)
            elevation = dp(4).toFloat()
            setPadding(dp(16), dp(10), dp(16), dp(10))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
                android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { bottomMargin = dp(8) }
        }
        row.addView(TextView(this).apply {
            text = label
            textSize = 17f
            setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ios_label))
            layoutParams = android.widget.LinearLayout.LayoutParams(
                0, android.widget.LinearLayout.LayoutParams.WRAP_CONTENT, 1f
            )
        })
        row.addView(Switch(this).apply {
            isChecked = initial
            // iOS green switch.
            val states = arrayOf(
                intArrayOf(android.R.attr.state_checked),
                intArrayOf()
            )
            thumbTintList = android.content.res.ColorStateList(
                states, intArrayOf(Color.WHITE, Color.WHITE)
            )
            trackTintList = android.content.res.ColorStateList(
                states,
                intArrayOf(
                    ContextCompat.getColor(this@MainActivity, R.color.ios_green),
                    Color.parseColor("#8E8E93")
                )
            )
            setOnCheckedChangeListener { _, checked -> onChange(checked) }
        })
        return row
    }

    private fun actionRow(
        label: String,
        danger: Boolean = false,
        onClick: () -> Unit
    ): View = TextView(this).apply {
        text = label
        textSize = 17f
        setTextColor(
            ContextCompat.getColor(
                this@MainActivity,
                if (danger) R.color.ios_red else R.color.ios_blue
            )
        )
        setBackgroundResource(R.drawable.bg_group_card)
        elevation = dp(4).toFloat()
        setPadding(dp(16), dp(14), dp(16), dp(14))
        isClickable = true
        isFocusable = true
        layoutParams = android.widget.LinearLayout.LayoutParams(
            android.widget.LinearLayout.LayoutParams.MATCH_PARENT,
            android.widget.LinearLayout.LayoutParams.WRAP_CONTENT
        ).apply { bottomMargin = dp(8) }
        Glass.pressable(this, 0.98f)
        setOnClickListener { onClick() }
    }

    private fun infoCard(text: String): View = TextView(this).apply {
        this.text = text
        textSize = 15f
        setTextColor(ContextCompat.getColor(this@MainActivity, R.color.ios_label))
        setBackgroundResource(R.drawable.bg_group_card)
        elevation = dp(4).toFloat()
        setPadding(dp(16), dp(14), dp(16), dp(14))
    }

    // ---- Profile tab ----

    private fun bindProfileTab() {
        val myId = Identity.myId(this)
        findViewById<View>(R.id.tabCopyRow).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("Mesh Messenger ID", Identity.format(myId))
            )
            Toast.makeText(this, R.string.id_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.tabShareRow).setOnClickListener {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(
                    Intent.EXTRA_TEXT,
                    getString(R.string.share_id_text, Identity.format(myId))
                )
            }
            startActivity(Intent.createChooser(share, getString(R.string.share_my_id)))
        }
        findViewById<View>(R.id.tabPhotoRow).setOnClickListener {
            photoLauncher.launch("image/*")
        }
        // QR rows added programmatically under the ID card.
        val shareRow = findViewById<View>(R.id.tabShareRow)
        val card = shareRow.parent as? android.view.ViewGroup
        if (card != null && card.findViewWithTag<View>("qrRows") == null) {
            val qrRow = TextView(this).apply {
                tag = "qrRows"
                text = getString(R.string.my_qr_row)
                textSize = 17f
                setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.ios_blue)
                )
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    startActivity(Intent(this@MainActivity, QrActivity::class.java))
                }
            }
            val scanRow = TextView(this).apply {
                text = getString(R.string.scan_qr_row)
                textSize = 17f
                setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.ios_blue)
                )
                setPadding(dp(16), dp(14), dp(16), dp(14))
                isClickable = true
                isFocusable = true
                setOnClickListener {
                    startActivity(
                        Intent(this@MainActivity, QrActivity::class.java)
                            .putExtra(QrActivity.EXTRA_SCAN, true)
                    )
                }
            }
            Glass.pressable(qrRow, 0.98f)
            Glass.pressable(scanRow, 0.98f)
            card.addView(qrRow)
            card.addView(scanRow)
        }
        Glass.pressable(findViewById(R.id.tabSaveButton), 0.97f)
        findViewById<Button>(R.id.tabSaveButton).setOnClickListener {
            val name = findViewById<EditText>(R.id.tabNameInput).text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, R.string.enter_display_name, Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Identity.setMyName(this, name)
            Identity.setMyAbout(
                this,
                findViewById<EditText>(R.id.tabAboutInput).text.toString()
            )
            MeshEngine.broadcastProfileToContacts()
            refreshProfileTab()
            Toast.makeText(this, R.string.profile_saved, Toast.LENGTH_SHORT).show()
        }
    }

    private fun refreshProfileTab() {
        val myId = Identity.myId(this)
        val name = Identity.myName(this)
        Avatar.bind(
            findViewById(R.id.tabProfileAvatar),
            name.ifBlank { "?" },
            myId
        )
        findViewById<TextView>(R.id.tabProfileName).text = name.ifBlank { getString(R.string.your_name) }
        findViewById<TextView>(R.id.tabProfileId).text = Identity.format(myId)
        findViewById<TextView>(R.id.tabIdText).text = Identity.format(myId)
        findViewById<TextView>(R.id.tabStatusText).text = MeshEngine.statusText
        val nameInput = findViewById<EditText>(R.id.tabNameInput)
        if (!nameInput.hasFocus()) nameInput.setText(name)
        val aboutInput = findViewById<EditText>(R.id.tabAboutInput)
        if (!aboutInput.hasFocus()) aboutInput.setText(Identity.myAbout(this))
        // Profile photo (local only) replaces the initial when present.
        val photoFile = File(filesDir, "profile_photo.jpg")
        val avatarView = findViewById<TextView>(R.id.tabProfileAvatar)
        if (photoFile.exists()) {
            val bitmap = BitmapFactory.decodeFile(photoFile.absolutePath)
            if (bitmap != null) {
                avatarView.text = ""
                val size = minOf(bitmap.width, bitmap.height)
                val circle = android.graphics.Bitmap.createBitmap(
                    size, size, android.graphics.Bitmap.Config.ARGB_8888
                )
                val canvas = android.graphics.Canvas(circle)
                val paint = android.graphics.Paint(
                    android.graphics.Paint.ANTI_ALIAS_FLAG
                )
                val path = android.graphics.Path().apply {
                    addCircle(
                        size / 2f, size / 2f, size / 2f,
                        android.graphics.Path.Direction.CW
                    )
                }
                canvas.clipPath(path)
                canvas.drawBitmap(
                    bitmap,
                    (size - bitmap.width) / 2f,
                    (size - bitmap.height) / 2f,
                    paint
                )
                val ring = android.graphics.drawable.GradientDrawable().apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                    setColor(android.graphics.Color.TRANSPARENT)
                    setStroke(
                        (1.2f * resources.displayMetrics.density).toInt()
                            .coerceAtLeast(1),
                        0x8CFFFFFF.toInt()
                    )
                }
                // Faint glass sheen across the top of the photo orb.
                val sheen = android.graphics.drawable.GradientDrawable(
                    android.graphics.drawable.GradientDrawable.Orientation
                        .TOP_BOTTOM,
                    intArrayOf(0x33FFFFFF, 0x00FFFFFF)
                ).apply {
                    shape = android.graphics.drawable.GradientDrawable.OVAL
                }
                avatarView.background =
                    android.graphics.drawable.LayerDrawable(
                        arrayOf(
                            android.graphics.drawable.BitmapDrawable(
                                resources, circle
                            ),
                            sheen,
                            ring
                        )
                    )
                avatarView.elevation = 3f * resources.displayMetrics.density
            }
        }
    }

    private fun saveProfilePhoto(uri: Uri) {
        try {
            val input = contentResolver.openInputStream(uri) ?: return
            val original = BitmapFactory.decodeStream(input)
            input.close()
            if (original == null) return
            val size = minOf(original.width, original.height)
            val cropped = android.graphics.Bitmap.createBitmap(
                original,
                (original.width - size) / 2,
                (original.height - size) / 2,
                size, size
            )
            val scaled = android.graphics.Bitmap.createScaledBitmap(cropped, 256, 256, true)
            File(filesDir, "profile_photo.jpg").outputStream().use { out ->
                scaled.compress(android.graphics.Bitmap.CompressFormat.JPEG, 85, out)
            }
            refreshProfileTab()
            Toast.makeText(this, R.string.photo_saved, Toast.LENGTH_SHORT)
                .show()
        } catch (e: Exception) {
            Toast.makeText(this, R.string.photo_load_failed, Toast.LENGTH_SHORT).show()
        }
    }

    // ---- Add contact (iOS sheet-style dialog) ----

    private fun showAddContactDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_contact, null)
        val idInput = view.findViewById<EditText>(R.id.dialogIdInput)
        val nameInput = view.findViewById<EditText>(R.id.dialogNameInput)
        val dialog = AlertDialog.Builder(this).setView(view).create()
        Glass.pressable(view.findViewById(R.id.dialogCancel), 0.96f)
        Glass.pressable(view.findViewById(R.id.dialogAdd), 0.96f)
        view.findViewById<View>(R.id.dialogCancel).setOnClickListener { dialog.dismiss() }
        view.findViewById<View>(R.id.dialogAdd).setOnClickListener {
            if (addContact(idInput.text.toString(), nameInput.text.toString())) {
                dialog.dismiss()
            }
        }
        dialog.show()
    }

    /** Returns true when the contact was added (dialog may close). */
    private fun addContact(rawId: String, rawName: String): Boolean {
        val id = Identity.normalize(rawId)
        if (id == null) {
            Toast.makeText(
                this,
                R.string.id_invalid,
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        if (id == Identity.myId(this)) {
            Toast.makeText(this, R.string.id_own, Toast.LENGTH_SHORT).show()
            return false
        }
        Store.upsertContact(this, id, rawName.trim())
        refresh()
        Toast.makeText(this, R.string.contact_added, Toast.LENGTH_SHORT).show()
        return true
    }

    private fun startMeshService() {
        val intent = Intent(this, MeshService::class.java)
        if (Build.VERSION.SDK_INT >= 26) startForegroundService(intent) else startService(intent)
    }

    private fun requestNeededPermissions() {
        val needed = mutableListOf<String>()
        if (Build.VERSION.SDK_INT >= 31) {
            needed += Manifest.permission.BLUETOOTH_SCAN
            needed += Manifest.permission.BLUETOOTH_ADVERTISE
            needed += Manifest.permission.BLUETOOTH_CONNECT
        } else {
            // Android 11 and below gate BLE scanning behind location permission.
            needed += Manifest.permission.ACCESS_FINE_LOCATION
        }
        if (Build.VERSION.SDK_INT >= 33) {
            needed += Manifest.permission.POST_NOTIFICATIONS
        }
        // Wi-Fi radios (Aware second radio + Direct fast lane), only
        // where hardware + setting allow. Android 13+ uses nearby
        // Wi-Fi devices; below that Wi-Fi discovery is gated behind
        // fine location.
        val wifiAwareWanted = Settings.wifiAware(this) &&
            packageManager.hasSystemFeature(
                android.content.pm.PackageManager.FEATURE_WIFI_AWARE
            )
        if (wifiAwareWanted || Settings.wifiDirect(this)) {
            if (Build.VERSION.SDK_INT >= 33) {
                needed += Manifest.permission.NEARBY_WIFI_DEVICES
            } else {
                needed += Manifest.permission.ACCESS_FINE_LOCATION
            }
        }
        val missing = needed.filter {
            ContextCompat.checkSelfPermission(this, it) != PackageManager.PERMISSION_GRANTED
        }
        if (missing.isEmpty()) {
            startMeshService()
        } else {
            permissionLauncher.launch(missing.toTypedArray())
        }
    }

    private data class ChatRow(
        val contact: Contact?,
        val group: Group? = null,
        val channel: Channel? = null,
        val lastMessage: ChatMessage?,
        val unread: Int,
        val searchSnippet: String? = null,
        val draft: String = ""
    ) {
        fun title(): String =
            channel?.name ?: group?.name ?: contact?.displayName() ?: ""
        fun chatId(): String =
            channel?.id ?: group?.id ?: contact?.id ?: ""
        fun chatKey(): String =
            channel?.chatKey() ?: group?.chatKey() ?: contact?.id ?: ""
        fun pinned(): Boolean =
            channel?.pinned ?: group?.pinned ?: contact?.pinned ?: false
        fun archived(): Boolean =
            channel?.archived ?: group?.archived
                ?: contact?.archived ?: false
        fun muted(): Boolean =
            channel?.muted ?: group?.muted ?: contact?.muted ?: false
        fun folder(): String =
            channel?.folder ?: group?.folder ?: contact?.folder ?: ""
    }

    companion object {
        private const val REQUEST_BACKUP_EXPORT = 4101
        private const val REQUEST_BACKUP_IMPORT = 4102
    }

    private class ContactsAdapter(
        private val onClick: (ChatRow, View) -> Unit,
        private val onLongPress: (ChatRow) -> Unit
    ) : RecyclerView.Adapter<ContactsAdapter.Holder>() {

        private var rows: List<ChatRow> = emptyList()
        /** Rows already shown once; only first sight staggers in. */
        private val seenKeys = HashSet<String>()

        fun submit(list: List<ChatRow>) {
            rows = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_contact, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = rows.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val row = rows[position]
            val contact = row.contact
            val group = row.group
            Avatar.bind(holder.avatar, row.title(), row.chatId())
            holder.name.text = row.title()
            val indicators = (if (row.muted()) "🔕" else "") +
                (if (row.pinned()) "📌" else "")
            holder.indicators.text = indicators
            holder.indicators.visibility =
                if (indicators.isEmpty()) View.GONE else View.VISIBLE

            val last = row.lastMessage
            when {
                row.draft.isNotBlank() && row.searchSnippet == null -> {
                    holder.preview.text = holder.itemView.context.getString(
                        R.string.draft_prefix, row.draft
                    )
                    holder.time.text = last?.let {
                        formatListTime(holder.itemView.context, it.timestamp)
                    } ?: ""
                }
                row.searchSnippet != null -> {
                    holder.preview.text = row.searchSnippet
                    holder.time.text = last?.let { formatListTime(holder.itemView.context, it.timestamp) } ?: ""
                }
                contact?.blocked == true -> {
                    holder.preview.text = holder.itemView.context.getString(R.string.blocked)
                    holder.time.text = ""
                }
                group?.left == true -> {
                    holder.preview.text = holder.itemView.context.getString(R.string.you_left_group)
                    holder.time.text = last?.let { formatListTime(holder.itemView.context, it.timestamp) } ?: ""
                }
                last == null -> {
                    holder.preview.text = when {
                        row.channel != null ->
                            holder.itemView.context.getString(
                                R.string.channel_subtitle
                            )
                        group != null -> holder.itemView.context.getString(R.string.members_count, group.members.size)
                        contact != null -> contact.about.ifBlank {
                            Identity.format(contact.id)
                        }
                        else -> ""
                    }
                    holder.time.text = ""
                }
                last.deleted -> {
                    holder.preview.text = holder.itemView.context.getString(R.string.deleted_message)
                    holder.time.text = formatListTime(holder.itemView.context, last.timestamp)
                }
                else -> {
                    val preview = when (last.kind) {
                        MsgKind.PHOTO -> last.text.ifBlank {
                            holder.itemView.context.getString(
                                R.string.photo_label
                            )
                        }
                        MsgKind.VOICE -> holder.itemView.context.getString(
                            R.string.voice_label
                        )
                        MsgKind.LOCATION ->
                            holder.itemView.context.getString(
                                R.string.location_label
                            )
                        MsgKind.CONTACT -> holder.itemView.context.getString(
                            R.string.contact_card_label, last.text
                        )
                        MsgKind.POLL -> holder.itemView.context.getString(
                            R.string.poll_label, last.text
                        )
                        MsgKind.SOS -> holder.itemView.context.getString(
                            R.string.sos_notification, last.text
                        )
                        else -> last.text
                    }
                    holder.preview.text = when {
                        Scheduling.isPending(
                            last.scheduledAt, System.currentTimeMillis()
                        ) -> holder.itemView.context.getString(
                            R.string.scheduled_for,
                            SimpleDateFormat(
                                "MMM d, h:mm a",
                                Settings.locale(holder.itemView.context)
                            ).format(Date(last.scheduledAt))
                        )
                        group != null && last.senderName.isNotBlank() &&
                            !last.outgoing ->
                            "${last.senderName}: $preview"
                        else -> preview
                    }
                    holder.time.text = formatListTime(holder.itemView.context, last.timestamp)
                }
            }

            // WhatsApp-style unread: green count badge, green time,
            // bold preview. Glass row material unchanged.
            val ctx = holder.itemView.context
            if (row.unread > 0) {
                holder.unread.text =
                    if (row.unread > 99) "99+" else row.unread.toString()
                holder.unread.visibility = View.VISIBLE
            } else {
                holder.unread.visibility = View.GONE
            }
            holder.time.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (row.unread > 0) R.color.ios_green
                    else R.color.ios_secondary_label
                )
            )
            holder.time.setTypeface(
                null, if (row.unread > 0) Typeface.BOLD else Typeface.NORMAL
            )
            holder.preview.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    when {
                        row.draft.isNotBlank() &&
                            row.searchSnippet == null -> R.color.ios_green
                        row.unread > 0 -> R.color.ios_label
                        else -> R.color.ios_secondary_label
                    }
                )
            )
            holder.preview.setTypeface(
                null, if (row.unread > 0) Typeface.BOLD else Typeface.NORMAL
            )
            holder.name.setTypeface(null, Typeface.BOLD)
            // Delivery ticks before the preview, like WhatsApp:
            // clock = waiting, one tick = sent, two = delivered,
            // two blue = read.
            val showTicks = last != null && last.outgoing &&
                !last.deleted && row.draft.isBlank() &&
                row.searchSnippet == null
            if (showTicks) {
                holder.ticks.text = when (last!!.status) {
                    MsgStatus.WAITING -> "◷"
                    MsgStatus.SENT -> "✓"
                    else -> "✓✓"
                }
                holder.ticks.setTextColor(
                    ContextCompat.getColor(
                        ctx,
                        if (last.status >= MsgStatus.READ) R.color.ios_blue
                        else R.color.ios_secondary_label
                    )
                )
                holder.ticks.visibility = View.VISIBLE
            } else {
                holder.ticks.visibility = View.GONE
            }

            Glass.pressable(holder.itemView, 0.98f)
            holder.itemView.setOnClickListener { onClick(row, holder.itemView) }
            holder.itemView.setOnLongClickListener {
                Haptics.perform(holder.itemView, Haptics.Kind.LONG_PRESS)
                onLongPress(row)
                true
            }
            // Staggered spring entrance the first time a row appears;
            // refreshes and scrolling never replay it.
            if (seenKeys.add(row.chatKey())) {
                Glass.stagger(holder.itemView, position)
            } else {
                holder.itemView.animate().cancel()
                holder.itemView.alpha = 1f
                holder.itemView.translationY = 0f
            }
        }

        private fun formatListTime(context: Context, timestamp: Long): String {
            val locale = Settings.locale(context)
            val timeFormat = SimpleDateFormat("h:mm a", locale)
            val dayFormat = SimpleDateFormat("EEEE", locale)
            val dateFormat = SimpleDateFormat("M/d/yy", locale)
            val then = Calendar.getInstance().apply { timeInMillis = timestamp }
            val now = Calendar.getInstance()
            fun sameDay(a: Calendar, b: Calendar) =
                a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
                    a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
            if (sameDay(then, now)) return timeFormat.format(Date(timestamp))
            val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            if (sameDay(then, yesterday)) return context.getString(R.string.yesterday)
            val weekAgo = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -7) }
            return if (then.after(weekAgo)) dayFormat.format(Date(timestamp))
            else dateFormat.format(Date(timestamp))
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val avatar: TextView = view.findViewById(R.id.contactAvatar)
            val name: TextView = view.findViewById(R.id.contactName)
            val preview: TextView = view.findViewById(R.id.contactPreview)
            val time: TextView = view.findViewById(R.id.contactTime)
            val unread: TextView = view.findViewById(R.id.contactUnread)
            val ticks: TextView = view.findViewById(R.id.contactTicks)
            val indicators: TextView =
                view.findViewById(R.id.contactIndicators)
        }
    }
}
