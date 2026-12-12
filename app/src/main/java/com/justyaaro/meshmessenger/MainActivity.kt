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
import androidx.appcompat.app.AppCompatActivity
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
class MainActivity : AppCompatActivity() {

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

    private val photoLauncher =
        registerForActivityResult(ActivityResultContracts.GetContent()) { uri: Uri? ->
            if (uri != null) saveProfilePhoto(uri)
        }

    private val refreshListener: () -> Unit = { refresh() }

    private val permissionLauncher =
        registerForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
            startMeshService()
            refresh()
        }

    override fun onCreate(savedInstanceState: Bundle?) {
        Settings.applyAppearance(this)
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
        Glass.applyAurora(this)

        statusText = findViewById(R.id.statusText)
        permissionButton = findViewById(R.id.permissionButton)
        emptyState = findViewById(R.id.emptyState)
        emptyContactsText = findViewById(R.id.emptyContactsText)
        searchInput = findViewById(R.id.searchInput)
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

        contactsAdapter = ContactsAdapter(
            onClick = { row ->
                val group = row.group
                if (group != null) {
                    startActivity(
                        Intent(this, ChatActivity::class.java)
                            .putExtra(ChatActivity.EXTRA_GROUP_ID, group.id)
                            .putExtra(ChatActivity.EXTRA_CONTACT_NAME, group.name)
                    )
                } else if (row.contact != null) {
                    startActivity(
                        Intent(this, ChatActivity::class.java)
                            .putExtra(ChatActivity.EXTRA_CONTACT_ID, row.contact.id)
                            .putExtra(
                                ChatActivity.EXTRA_CONTACT_NAME,
                                row.contact.displayName()
                            )
                    )
                }
            },
            onLongPress = { row ->
                if (row.group != null) showGroupMenu(row.group)
                else if (row.contact != null) showChatMenu(row.contact)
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
        startMeshService()
        refresh()
    }

    override fun onPause() {
        MeshEngine.listeners.remove(refreshListener)
        super.onPause()
    }

    private fun selectTab(tab: Int) {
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
            params.gravity = Gravity.TOP or Gravity.LEFT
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
                capsule.animate().translationX(target).setDuration(380)
                    .setInterpolator(
                        android.view.animation.OvershootInterpolator(1.4f)
                    ).start()
            }
            capsulePositioned = true
        }
    }

    private fun refresh() {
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
                unread = Store.unreadCount(this, group.chatKey())
            )
        }
        allRows = (contactRows + groupRows).sortedWith(
            compareByDescending<ChatRow> { it.pinned() }
                .thenByDescending { it.lastMessage?.timestamp ?: 0L }
                .thenBy { it.title().lowercase() }
        )
        val archivedCount = allRows.count { it.archived() }
        val toggle = findViewById<TextView>(R.id.archivedToggle)
        toggle.visibility = if (archivedCount > 0) View.VISIBLE else View.GONE
        toggle.text = if (showArchived) "Hide archived ($archivedCount)"
        else "Archived ($archivedCount)"
        applyFilter()
        when (selectedTab) {
            1 -> refreshProfileTab()
            2 -> refreshNearby()
        }
    }

    private fun applyFilter() {
        val query = searchInput.text.toString().trim().lowercase()
        val visible = allRows.filter { it.archived() == showArchived }
        val rows = if (query.isEmpty()) visible else visible.mapNotNull { row ->
            val nameMatch = row.title().lowercase().contains(query) ||
                Identity.format(row.chatId()).lowercase().contains(query) ||
                row.chatId().lowercase().contains(query)
            val matchingMessage = Store.messages(this, row.chatKey())
                .lastOrNull { !it.deleted && it.text.lowercase().contains(query) }
            when {
                nameMatch -> row
                matchingMessage != null -> row.copy(searchSnippet = matchingMessage.text)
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
        val actions = arrayOf("Add contact by ID", "New group", "Scan QR code", "My QR code")
        AlertDialog.Builder(this)
            .setItems(actions) { _, which ->
                when (which) {
                    0 -> showAddContactDialog()
                    1 -> showCreateGroup()
                    2 -> startActivity(
                        Intent(this, QrActivity::class.java)
                            .putExtra(QrActivity.EXTRA_SCAN, true)
                    )
                    3 -> startActivity(Intent(this, QrActivity::class.java))
                }
            }
            .show()
    }

    private fun showCreateGroup() {
        val contacts = Store.contacts(this).filter { !it.blocked }
        if (contacts.isEmpty()) {
            Toast.makeText(
                this, "Add a contact first, then create a group", Toast.LENGTH_LONG
            ).show()
            return
        }
        val nameInput = EditText(this).apply {
            hint = "Group name"
            setPadding(dp(20), dp(16), dp(20), dp(16))
        }
        AlertDialog.Builder(this)
            .setTitle("New group")
            .setView(nameInput)
            .setPositiveButton("Next") { _, _ ->
                val name = nameInput.text.toString().trim()
                if (name.isEmpty()) {
                    Toast.makeText(this, "Give the group a name", Toast.LENGTH_SHORT)
                        .show()
                    return@setPositiveButton
                }
                pickGroupMembers(name, contacts)
            }
            .setNegativeButton("Cancel", null)
            .show()
    }

    private fun pickGroupMembers(name: String, contacts: List<Contact>) {
        val checked = BooleanArray(contacts.size)
        AlertDialog.Builder(this)
            .setTitle("Add members")
            .setMultiChoiceItems(
                contacts.map { it.displayName() }.toTypedArray(), checked
            ) { _, which, isChecked -> checked[which] = isChecked }
            .setPositiveButton("Create") { _, _ ->
                val chosen = contacts.filterIndexed { i, _ -> checked[i] }
                if (chosen.isEmpty()) {
                    Toast.makeText(
                        this, "Pick at least one member", Toast.LENGTH_SHORT
                    ).show()
                    return@setPositiveButton
                }
                createGroup(name, chosen)
            }
            .setNegativeButton("Cancel", null)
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
            if (queued == 0) "Group created 🔒"
            else "Group created — $queued invite(s) waiting for their " +
                "encryption key (they'll get it when their profile arrives)",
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
        actions += if (group.pinned) "Unpin" else "Pin"
        actions += if (group.archived) "Unarchive" else "Archive"
        actions += if (group.muted) "Unmute" else "Mute"
        actions += "Clear history"
        actions += if (group.left) "Delete group" else "Leave group"
        AlertDialog.Builder(this)
            .setTitle(group.name)
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Pin", "Unpin" -> Store.updateGroup(this, group.id) {
                        it.copy(pinned = !it.pinned)
                    }
                    "Archive", "Unarchive" -> Store.updateGroup(this, group.id) {
                        it.copy(archived = !it.archived)
                    }
                    "Mute", "Unmute" -> Store.updateGroup(this, group.id) {
                        it.copy(muted = !it.muted)
                    }
                    "Clear history" -> confirmAction(
                        "Clear history in ${group.name}?"
                    ) {
                        Store.clearHistory(this, group.chatKey())
                        Store.clearUnread(this, group.chatKey())
                        refresh()
                    }
                    "Leave group" -> confirmAction("Leave ${group.name}?") {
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
                    "Delete group" -> confirmAction(
                        "Delete ${group.name} and its messages from this phone?"
                    ) {
                        Store.deleteGroup(this, group.id)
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
        actions += if (contact.pinned) "Unpin" else "Pin"
        actions += if (contact.archived) "Unarchive" else "Archive"
        actions += if (contact.muted) "Unmute" else "Mute"
        actions += if (contact.blocked) "Unblock" else "Block"
        actions += "Clear history"
        actions += "Delete chat"
        AlertDialog.Builder(this)
            .setTitle(contact.displayName())
            .setItems(actions.toTypedArray()) { _, which ->
                when (actions[which]) {
                    "Pin", "Unpin" -> Store.updateContact(this, contact.id) {
                        it.copy(pinned = !it.pinned)
                    }
                    "Archive", "Unarchive" -> Store.updateContact(this, contact.id) {
                        it.copy(archived = !it.archived)
                    }
                    "Mute", "Unmute" -> Store.updateContact(this, contact.id) {
                        it.copy(muted = !it.muted)
                    }
                    "Block", "Unblock" -> Store.updateContact(this, contact.id) {
                        it.copy(blocked = !it.blocked)
                    }
                    "Clear history" -> confirmAction(
                        "Clear history with ${contact.displayName()}?"
                    ) {
                        Store.clearHistory(this, contact.id)
                        Store.clearUnread(this, contact.id)
                        refresh()
                    }
                    "Delete chat" -> confirmAction(
                        "Delete chat with ${contact.displayName()}? " +
                            "The contact and all messages will be removed from this phone."
                    ) {
                        Store.deleteContact(this, contact.id)
                        refresh()
                    }
                }
                refresh()
            }
            .show()
    }

    private fun confirmAction(message: String, action: () -> Unit) {
        AlertDialog.Builder(this)
            .setMessage(message)
            .setPositiveButton("Yes") { _, _ -> action() }
            .setNegativeButton("Cancel", null)
            .show()
    }

    // ---- Nearby tab ----

    private fun refreshNearby() {
        val container = findViewById<android.widget.LinearLayout>(R.id.nearbyContainer)
        container.setPadding(dp(16), dp(12), dp(16), dp(28))
        container.removeAllViews()
        container.addView(largeTitle("Nearby"))
        container.addView(secondaryText(
            "Mesh phones heard over Bluetooth recently. " +
                "Tap one to add or message them — no internet involved."
        ))
        val heard = Store.heard(this)
            .filterKeys { it != Identity.myId(this) }
            .entries.sortedByDescending { it.value }
        if (heard.isEmpty()) {
            container.addView(secondaryText(
                "No Mesh phones heard yet. Keep Bluetooth on and stay near " +
                    "other Mesh Messenger phones."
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
                text = "${Identity.format(id)} · ${lastHeardText(lastSeen)}" +
                    if (contact != null) " · in contacts" else ""
                textSize = 14f
                setTextColor(
                    ContextCompat.getColor(this@MainActivity, R.color.ios_secondary_label)
                )
            })
            row.addView(texts)
            row.setOnClickListener {
                if (contact != null) {
                    startActivity(
                        Intent(this, ChatActivity::class.java)
                            .putExtra(ChatActivity.EXTRA_CONTACT_ID, id)
                            .putExtra(ChatActivity.EXTRA_CONTACT_NAME, name)
                    )
                } else {
                    val input = EditText(this).apply {
                        hint = "Name for ${Identity.format(id)}"
                        setPadding(dp(20), dp(12), dp(20), dp(12))
                    }
                    AlertDialog.Builder(this)
                        .setTitle("Add ${Identity.format(id)}")
                        .setView(input)
                        .setPositiveButton("Add") { _, _ ->
                            Store.upsertContact(this, id, input.text.toString().trim())
                            MeshEngine.sendProfile(id)
                            refresh()
                            Toast.makeText(this, "Contact added", Toast.LENGTH_SHORT).show()
                        }
                        .setNegativeButton("Cancel", null)
                        .show()
                }
            }
            container.addView(row)
        }
    }

    private fun lastHeardText(timestamp: Long): String {
        val diff = System.currentTimeMillis() - timestamp
        return when {
            diff < 60_000L -> "heard just now"
            diff < 60 * 60_000L -> "heard ${diff / 60_000L} min ago"
            diff < 24 * 60 * 60_000L -> "heard ${diff / 3_600_000L} hr ago"
            else -> "heard ${diff / 86_400_000L} days ago"
        }
    }

    // ---- Settings tab ----

    private fun refreshSettings() {
        val container = findViewById<android.widget.LinearLayout>(R.id.settingsContainer)
        container.removeAllViews()
        container.addView(largeTitle("Settings"))

        container.addView(sectionLabel("MESSAGES"))
        container.addView(switchRow(
            "Notifications", Settings.notifications(this)
        ) { Settings.setNotifications(this, it) })
        container.addView(switchRow(
            "Read receipts", Settings.readReceipts(this)
        ) { Settings.setReadReceipts(this, it) })
        container.addView(switchRow(
            "Typing indicator", Settings.typingIndicator(this)
        ) { Settings.setTypingIndicator(this, it) })

        container.addView(sectionLabel("SPEED"))
        container.addView(switchRow(
            "Fast mode", Settings.fastMode(this)
        ) {
            Settings.setFastMode(this, it)
            MeshEngine.applySpeedMode()
        })
        container.addView(secondaryText(
            "Fast mode keeps the Bluetooth radio at full speed so messages " +
                "arrive in about a second. It uses more battery. Turn it " +
                "off for Balanced mode if battery matters more than speed."
        ))

        container.addView(sectionLabel("APPEARANCE"))
        val appearanceNames = listOf("System", "Light", "Dark")
        container.addView(actionRow(
            "Appearance: ${appearanceNames[Settings.appearance(this)]}"
        ) {
            AlertDialog.Builder(this)
                .setTitle("Appearance")
                .setItems(appearanceNames.toTypedArray()) { _, which ->
                    Settings.setAppearance(this, which)
                    recreate()
                }
                .show()
        })

        container.addView(sectionLabel("ABOUT"))
        val version = try {
            packageManager.getPackageInfo(packageName, 0).versionName
        } catch (e: Exception) {
            "?"
        }
        container.addView(infoCard(
            "Mesh Messenger $version\n\n" +
                "Messages travel phone-to-phone over Bluetooth — no internet, " +
                "no server, no sign-up. Your Mesh ID is your address.\n\n" +
                "Honest limits: messages only reach as far as nearby Mesh " +
                "phones can relay them; undelivered messages keep retrying " +
                "for 24 hours. Profile photos stay on your phone.\n\n" +
                "🔒 Chats are end-to-end encrypted (ECDH + AES-256-GCM) " +
                "once keys are exchanged via profile or QR code; group " +
                "chats use a shared group key. Relay phones can see who " +
                "is messaging whom, but not the content."
        ))

        container.addView(sectionLabel("DANGER ZONE"))
        container.addView(actionRow("Clear all chats", danger = true) {
            confirmAction("Delete all messages on this phone? Contacts stay.") {
                Store.clearAllChats(this)
                refresh()
                Toast.makeText(this, "All chats cleared", Toast.LENGTH_SHORT).show()
            }
        })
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
            Toast.makeText(this, "ID copied", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.tabShareRow).setOnClickListener {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(
                    Intent.EXTRA_TEXT,
                    "My Mesh Messenger ID is ${Identity.format(myId)} — " +
                        "add me and we can message without internet."
                )
            }
            startActivity(Intent.createChooser(share, "Share my ID"))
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
                text = "My QR Code  ›"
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
                text = "Scan QR Code  ›"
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
                Toast.makeText(this, "Please enter a display name", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Identity.setMyName(this, name)
            Identity.setMyAbout(
                this,
                findViewById<EditText>(R.id.tabAboutInput).text.toString()
            )
            MeshEngine.broadcastProfileToContacts()
            refreshProfileTab()
            Toast.makeText(this, "Profile saved", Toast.LENGTH_SHORT).show()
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
        findViewById<TextView>(R.id.tabProfileName).text = name.ifBlank { "Your Name" }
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
                        0x59FFFFFF
                    )
                }
                avatarView.background =
                    android.graphics.drawable.LayerDrawable(
                        arrayOf(
                            android.graphics.drawable.BitmapDrawable(
                                resources, circle
                            ),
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
            Toast.makeText(this, "Profile photo saved on this phone", Toast.LENGTH_SHORT)
                .show()
        } catch (e: Exception) {
            Toast.makeText(this, "Could not load that photo", Toast.LENGTH_SHORT).show()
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
                "That ID does not look right — it should be like K7X2-9QPD",
                Toast.LENGTH_LONG
            ).show()
            return false
        }
        if (id == Identity.myId(this)) {
            Toast.makeText(this, "That is your own ID", Toast.LENGTH_SHORT).show()
            return false
        }
        Store.upsertContact(this, id, rawName.trim())
        refresh()
        Toast.makeText(this, "Contact added", Toast.LENGTH_SHORT).show()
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
        val lastMessage: ChatMessage?,
        val unread: Int,
        val searchSnippet: String? = null
    ) {
        fun title(): String = group?.name ?: contact?.displayName() ?: ""
        fun chatId(): String = group?.id ?: contact?.id ?: ""
        fun chatKey(): String = group?.chatKey() ?: contact?.id ?: ""
        fun pinned(): Boolean = group?.pinned ?: contact?.pinned ?: false
        fun archived(): Boolean = group?.archived ?: contact?.archived ?: false
        fun muted(): Boolean = group?.muted ?: contact?.muted ?: false
    }

    private class ContactsAdapter(
        private val onClick: (ChatRow) -> Unit,
        private val onLongPress: (ChatRow) -> Unit
    ) : RecyclerView.Adapter<ContactsAdapter.Holder>() {

        private var rows: List<ChatRow> = emptyList()
        private val timeFormat = SimpleDateFormat("h:mm a", Locale.getDefault())
        private val dayFormat = SimpleDateFormat("EEEE", Locale.getDefault())
        private val dateFormat = SimpleDateFormat("M/d/yy", Locale.getDefault())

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
            holder.name.text = (if (row.pinned()) "📌 " else "") +
                (if (group != null) "👥 " else "") +
                row.title() +
                if (row.muted()) " 🔕" else ""

            val last = row.lastMessage
            when {
                row.searchSnippet != null -> {
                    holder.preview.text = row.searchSnippet
                    holder.time.text = last?.let { formatListTime(it.timestamp) } ?: ""
                }
                contact?.blocked == true -> {
                    holder.preview.text = "Blocked"
                    holder.time.text = ""
                }
                group?.left == true -> {
                    holder.preview.text = "You left this group"
                    holder.time.text = last?.let { formatListTime(it.timestamp) } ?: ""
                }
                last == null -> {
                    holder.preview.text = when {
                        group != null -> "${group.members.size} members"
                        contact != null -> contact.about.ifBlank {
                            Identity.format(contact.id)
                        }
                        else -> ""
                    }
                    holder.time.text = ""
                }
                last.deleted -> {
                    holder.preview.text = "This message was deleted"
                    holder.time.text = formatListTime(last.timestamp)
                }
                else -> {
                    holder.preview.text = when {
                        last.outgoing -> "You: ${last.text}"
                        group != null && last.senderName.isNotBlank() ->
                            "${last.senderName}: ${last.text}"
                        else -> last.text
                    }
                    holder.time.text = formatListTime(last.timestamp)
                }
            }

            // iOS unread style: blue dot + darker preview text.
            holder.unread.visibility =
                if (row.unread > 0) View.VISIBLE else View.INVISIBLE
            val ctx = holder.itemView.context
            holder.preview.setTextColor(
                ContextCompat.getColor(
                    ctx,
                    if (row.unread > 0) R.color.ios_label else R.color.ios_secondary_label
                )
            )
            holder.name.setTypeface(null, Typeface.BOLD)

            Glass.pressable(holder.itemView, 0.98f)
            holder.itemView.setOnClickListener { onClick(row) }
            holder.itemView.setOnLongClickListener {
                onLongPress(row)
                true
            }
        }

        private fun formatListTime(timestamp: Long): String {
            val then = Calendar.getInstance().apply { timeInMillis = timestamp }
            val now = Calendar.getInstance()
            fun sameDay(a: Calendar, b: Calendar) =
                a.get(Calendar.YEAR) == b.get(Calendar.YEAR) &&
                    a.get(Calendar.DAY_OF_YEAR) == b.get(Calendar.DAY_OF_YEAR)
            if (sameDay(then, now)) return timeFormat.format(Date(timestamp))
            val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            if (sameDay(then, yesterday)) return "Yesterday"
            val weekAgo = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -7) }
            return if (then.after(weekAgo)) dayFormat.format(Date(timestamp))
            else dateFormat.format(Date(timestamp))
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val avatar: TextView = view.findViewById(R.id.contactAvatar)
            val name: TextView = view.findViewById(R.id.contactName)
            val preview: TextView = view.findViewById(R.id.contactPreview)
            val time: TextView = view.findViewById(R.id.contactTime)
            val unread: View = view.findViewById(R.id.contactUnread)
        }
    }
}
