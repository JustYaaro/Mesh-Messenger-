package com.justyaaro.meshmessenger

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView

class MainActivity : AppCompatActivity() {

    private lateinit var myIdText: TextView
    private lateinit var myNameInput: EditText
    private lateinit var statusText: TextView
    private lateinit var permissionButton: Button
    private lateinit var contactIdInput: EditText
    private lateinit var contactNameInput: EditText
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
        setContentView(R.layout.activity_main)

        myIdText = findViewById(R.id.myIdText)
        myNameInput = findViewById(R.id.myNameInput)
        statusText = findViewById(R.id.statusText)
        permissionButton = findViewById(R.id.permissionButton)
        contactIdInput = findViewById(R.id.contactIdInput)
        contactNameInput = findViewById(R.id.contactNameInput)
        emptyContactsText = findViewById(R.id.emptyContactsText)

        myIdText.text = Identity.format(Identity.myId(this))
        myNameInput.setText(Identity.myName(this))

        findViewById<Button>(R.id.copyIdButton).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("Mesh Messenger ID", Identity.format(Identity.myId(this)))
            )
            Toast.makeText(this, "ID copied", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.shareIdButton).setOnClickListener {
            val share = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(
                    Intent.EXTRA_TEXT,
                    "My Mesh Messenger ID is ${Identity.format(Identity.myId(this@MainActivity))} — " +
                        "add me and we can message without internet."
                )
            }
            startActivity(Intent.createChooser(share, "Share my ID"))
        }
        findViewById<Button>(R.id.saveNameButton).setOnClickListener {
            Identity.setMyName(this, myNameInput.text.toString())
            Toast.makeText(this, "Name saved", Toast.LENGTH_SHORT).show()
        }
        permissionButton.setOnClickListener { requestNeededPermissions() }
        findViewById<Button>(R.id.addContactButton).setOnClickListener { addContact() }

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
        permissionButton.visibility =
            if (MeshEngine.hasBlePermissions(this)) View.GONE else View.VISIBLE
        val contacts = Store.contacts(this)
        contactsAdapter.submit(contacts)
        emptyContactsText.visibility = if (contacts.isEmpty()) View.VISIBLE else View.GONE
    }

    private fun addContact() {
        val id = Identity.normalize(contactIdInput.text.toString())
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
        Store.upsertContact(this, id, contactNameInput.text.toString().trim())
        contactIdInput.text.clear()
        contactNameInput.text.clear()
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

    private class ContactsAdapter(
        private val onClick: (Contact) -> Unit
    ) : RecyclerView.Adapter<ContactsAdapter.Holder>() {

        private var contacts: List<Contact> = emptyList()

        fun submit(list: List<Contact>) {
            contacts = list
            notifyDataSetChanged()
        }

        override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): Holder {
            val view = LayoutInflater.from(parent.context)
                .inflate(R.layout.item_contact, parent, false)
            return Holder(view)
        }

        override fun getItemCount(): Int = contacts.size

        override fun onBindViewHolder(holder: Holder, position: Int) {
            val contact = contacts[position]
            holder.name.text = contact.name
            holder.id.text = Identity.format(contact.id)
            holder.itemView.setOnClickListener { onClick(contact) }
        }

        class Holder(view: View) : RecyclerView.ViewHolder(view) {
            val name: TextView = view.findViewById(R.id.contactName)
            val id: TextView = view.findViewById(R.id.contactId)
        }
    }
}
