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
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.ImageButton
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast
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

    private var allRows: List<ChatRow> = emptyList()
    private var profileTabSelected = false

    private val refreshListener: () -> Unit = { refresh() }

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

        statusText = findViewById(R.id.statusText)
        permissionButton = findViewById(R.id.permissionButton)
        emptyState = findViewById(R.id.emptyState)
        emptyContactsText = findViewById(R.id.emptyContactsText)
        searchInput = findViewById(R.id.searchInput)
        chatsPane = findViewById(R.id.chatsPane)
        profilePane = findViewById(R.id.profilePane)

        permissionButton.setOnClickListener { requestNeededPermissions() }
        findViewById<ImageButton>(R.id.addContactButton).setOnClickListener {
            showAddContactDialog()
        }
        findViewById<View>(R.id.tabChats).setOnClickListener { selectTab(profile = false) }
        findViewById<View>(R.id.tabProfile).setOnClickListener { selectTab(profile = true) }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = applyFilter()
        })

        contactsAdapter = ContactsAdapter { contact ->
            startActivity(
                Intent(this, ChatActivity::class.java)
                    .putExtra(ChatActivity.EXTRA_CONTACT_ID, contact.id)
                    .putExtra(ChatActivity.EXTRA_CONTACT_NAME, contact.name)
            )
        }
        val list = findViewById<RecyclerView>(R.id.contactsList)
        list.layoutManager = LinearLayoutManager(this)
        list.adapter = contactsAdapter

        bindProfileTab()
        selectTab(profile = false)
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

    private fun selectTab(profile: Boolean) {
        profileTabSelected = profile
        chatsPane.visibility = if (profile) View.GONE else View.VISIBLE
        profilePane.visibility = if (profile) View.VISIBLE else View.GONE
        val blue = ContextCompat.getColor(this, R.color.ios_blue)
        val gray = Color.parseColor("#8E8E93")
        findViewById<ImageView>(R.id.tabChatsIcon)
            .setColorFilter(if (profile) gray else blue)
        findViewById<ImageView>(R.id.tabProfileIcon)
            .setColorFilter(if (profile) blue else gray)
        findViewById<TextView>(R.id.tabChatsLabel)
            .setTextColor(if (profile) gray else blue)
        findViewById<TextView>(R.id.tabProfileLabel)
            .setTextColor(if (profile) blue else gray)
        if (profile) refreshProfileTab()
    }

    private fun refresh() {
        statusText.text = MeshEngine.statusText
        permissionButton.visibility =
            if (MeshEngine.hasBlePermissions(this)) View.GONE else View.VISIBLE

        allRows = Store.contacts(this).map { contact ->
            ChatRow(
                contact = contact,
                lastMessage = Store.lastMessage(this, contact.id),
                unread = Store.unreadCount(this, contact.id)
            )
        }.sortedWith(
            compareByDescending<ChatRow> { it.lastMessage?.timestamp ?: 0L }
                .thenBy { it.contact.name.lowercase() }
        )
        applyFilter()
        if (profileTabSelected) refreshProfileTab()
    }

    private fun applyFilter() {
        val query = searchInput.text.toString().trim().lowercase()
        val rows = if (query.isEmpty()) allRows else allRows.filter {
            it.contact.name.lowercase().contains(query) ||
                Identity.format(it.contact.id).lowercase().contains(query) ||
                it.contact.id.lowercase().contains(query)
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
        findViewById<Button>(R.id.tabSaveButton).setOnClickListener {
            val name = findViewById<EditText>(R.id.tabNameInput).text.toString().trim()
            if (name.isEmpty()) {
                Toast.makeText(this, "Please enter a display name", Toast.LENGTH_SHORT).show()
                return@setOnClickListener
            }
            Identity.setMyName(this, name)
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
    }

    // ---- Add contact (iOS sheet-style dialog) ----

    private fun showAddContactDialog() {
        val view = LayoutInflater.from(this).inflate(R.layout.dialog_add_contact, null)
        val idInput = view.findViewById<EditText>(R.id.dialogIdInput)
        val nameInput = view.findViewById<EditText>(R.id.dialogNameInput)
        val dialog = AlertDialog.Builder(this).setView(view).create()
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
        val contact: Contact,
        val lastMessage: ChatMessage?,
        val unread: Int
    )

    private class ContactsAdapter(
        private val onClick: (Contact) -> Unit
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
            Avatar.bind(holder.avatar, contact.name, contact.id)
            holder.name.text = contact.name

            val last = row.lastMessage
            if (last == null) {
                holder.preview.text = Identity.format(contact.id)
                holder.time.text = ""
            } else {
                holder.preview.text =
                    if (last.outgoing) "You: ${last.text}" else last.text
                holder.time.text = formatListTime(last.timestamp)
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

            holder.itemView.setOnClickListener { onClick(contact) }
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
