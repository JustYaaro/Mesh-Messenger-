package com.justyaaro.meshmessenger

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.floatingactionbutton.FloatingActionButton
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * WhatsApp-style chat list. First launch routes to the welcome page and
 * profile setup; existing installs (ID already created) skip straight here.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusText: TextView
    private lateinit var myAvatar: TextView
    private lateinit var permissionButton: Button
    private lateinit var emptyContactsText: TextView
    private lateinit var contactsAdapter: ContactsAdapter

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
        myAvatar = findViewById(R.id.myAvatar)
        permissionButton = findViewById(R.id.permissionButton)
        emptyContactsText = findViewById(R.id.emptyContactsText)

        myAvatar.setOnClickListener {
            startActivity(Intent(this, ProfileActivity::class.java))
        }
        permissionButton.setOnClickListener { requestNeededPermissions() }
        findViewById<FloatingActionButton>(R.id.addContactFab).setOnClickListener {
            showAddContactDialog()
        }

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

    private fun refresh() {
        statusText.text = MeshEngine.statusText
        Avatar.bind(
            myAvatar,
            Identity.myName(this).ifBlank { "?" },
            Identity.myId(this)
        )
        permissionButton.visibility =
            if (MeshEngine.hasBlePermissions(this)) View.GONE else View.VISIBLE

        val rows = Store.contacts(this).map { contact ->
            ChatRow(
                contact = contact,
                lastMessage = Store.lastMessage(this, contact.id),
                unread = Store.unreadCount(this, contact.id)
            )
        }.sortedWith(
            compareByDescending<ChatRow> { it.lastMessage?.timestamp ?: 0L }
                .thenBy { it.contact.name.lowercase() }
        )
        contactsAdapter.submit(rows)
        emptyContactsText.visibility = if (rows.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun showAddContactDialog() {
        val padding = (20 * resources.displayMetrics.density).toInt()
        val idInput = EditText(this).apply {
            hint = getString(R.string.contact_id_hint)
            inputType = android.text.InputType.TYPE_TEXT_FLAG_CAP_CHARACTERS
            maxLines = 1
        }
        val nameInput = EditText(this).apply {
            hint = getString(R.string.contact_name_hint)
            inputType = android.text.InputType.TYPE_TEXT_VARIATION_PERSON_NAME or
                android.text.InputType.TYPE_TEXT_FLAG_CAP_WORDS
            maxLines = 1
        }
        val container = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(padding, padding / 2, padding, 0)
            addView(idInput)
            addView(nameInput)
        }
        AlertDialog.Builder(this)
            .setTitle(R.string.add_contact_title)
            .setView(container)
            .setPositiveButton(R.string.add) { _, _ ->
                addContact(idInput.text.toString(), nameInput.text.toString())
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
    }

    private fun addContact(rawId: String, rawName: String) {
        val id = Identity.normalize(rawId)
        if (id == null) {
            Toast.makeText(
                this,
                "That ID does not look right — it should be like K7X2-9QPD",
                Toast.LENGTH_LONG
            ).show()
            return
        }
        if (id == Identity.myId(this)) {
            Toast.makeText(this, "That is your own ID", Toast.LENGTH_SHORT).show()
            return
        }
        Store.upsertContact(this, id, rawName.trim())
        refresh()
        Toast.makeText(this, "Contact added", Toast.LENGTH_SHORT).show()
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
        private val timeFormat = SimpleDateFormat("HH:mm", Locale.getDefault())
        private val dateFormat = SimpleDateFormat("dd/MM/yyyy", Locale.getDefault())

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

            if (row.unread > 0) {
                holder.unread.visibility = View.VISIBLE
                holder.unread.text = if (row.unread > 99) "99+" else row.unread.toString()
                holder.preview.setTypeface(null, android.graphics.Typeface.BOLD)
            } else {
                holder.unread.visibility = View.GONE
                holder.preview.setTypeface(null, android.graphics.Typeface.NORMAL)
            }

            holder.itemView.setOnClickListener { onClick(contact) }
        }

        private fun formatListTime(timestamp: Long): String {
            val then = Calendar.getInstance().apply { timeInMillis = timestamp }
            val now = Calendar.getInstance()
            val sameDay = then.get(Calendar.YEAR) == now.get(Calendar.YEAR) &&
                then.get(Calendar.DAY_OF_YEAR) == now.get(Calendar.DAY_OF_YEAR)
            if (sameDay) return timeFormat.format(Date(timestamp))
            val yesterday = Calendar.getInstance().apply { add(Calendar.DAY_OF_YEAR, -1) }
            val isYesterday = then.get(Calendar.YEAR) == yesterday.get(Calendar.YEAR) &&
                then.get(Calendar.DAY_OF_YEAR) == yesterday.get(Calendar.DAY_OF_YEAR)
            return if (isYesterday) "Yesterday" else dateFormat.format(Date(timestamp))
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val avatar: TextView = view.findViewById(R.id.contactAvatar)
            val name: TextView = view.findViewById(R.id.contactName)
            val preview: TextView = view.findViewById(R.id.contactPreview)
            val time: TextView = view.findViewById(R.id.contactTime)
            val unread: TextView = view.findViewById(R.id.contactUnread)
        }
    }
}
