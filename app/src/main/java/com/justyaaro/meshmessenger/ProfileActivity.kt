package com.justyaaro.meshmessenger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * iOS Settings-style profile page: display name + everything about your
 * Mesh ID in grouped inset cards.
 *
 * In setup mode (first launch, after the welcome page) a display name is
 * required and Continue leads into the chat list. Later the Profile tab
 * in MainActivity covers day-to-day edits; this screen remains for setup
 * and direct opens.
 */
class ProfileActivity : AppCompatActivity() {

    private lateinit var nameInput: EditText
    private lateinit var avatarView: TextView
    private lateinit var nameDisplay: TextView
    private var setupMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)
        Glass.applyAurora(this)

        setupMode = intent.getBooleanExtra(EXTRA_SETUP, false)

        val myId = Identity.myId(this)
        nameInput = findViewById(R.id.profileNameInput)
        avatarView = findViewById(R.id.profileAvatar)
        nameDisplay = findViewById(R.id.profileNameDisplay)
        val title = findViewById<TextView>(R.id.profileTitle)
        val subtitle = findViewById<TextView>(R.id.profileSubtitle)
        val saveButton = findViewById<Button>(R.id.profileSaveButton)
        val back = findViewById<View>(R.id.profileBack)

        title.text = getString(
            if (setupMode) R.string.setup_title else R.string.profile_title
        )
        subtitle.text = if (setupMode) {
            "Pick a display name. Your Mesh ID below is your address — " +
                "share it so people can message you."
        } else {
            "Your Mesh ID is your address — share it so people can message you."
        }
        saveButton.text = getString(
            if (setupMode) R.string.continue_label else R.string.save
        )
        back.visibility = if (setupMode) View.GONE else View.VISIBLE
        back.setOnClickListener { finish() }

        nameInput.setText(Identity.myName(this))
        findViewById<TextView>(R.id.profileIdText).text = Identity.format(myId)
        findViewById<TextView>(R.id.profileIdSmall).text = Identity.format(myId)
        refreshHeader()
        nameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) = refreshHeader()
        })

        findViewById<View>(R.id.profileCopyRow).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("Mesh Messenger ID", Identity.format(myId))
            )
            Toast.makeText(this, "ID copied", Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.profileShareRow).setOnClickListener {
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
        Glass.pressable(saveButton, 0.97f)
        Glass.pressable(back, 0.94f)
        Glass.pressable(findViewById(R.id.profileCopyRow), 0.98f)
        Glass.pressable(findViewById(R.id.profileShareRow), 0.98f)
        saveButton.setOnClickListener { save() }
    }

    private fun refreshHeader() {
        val typed = if (::nameInput.isInitialized) nameInput.text.toString().trim() else ""
        val name = typed.ifBlank { Identity.myName(this) }
        nameDisplay.text = name.ifBlank { "Your Name" }
        Avatar.bind(avatarView, name.ifBlank { "?" }, Identity.myId(this))
    }

    private fun save() {
        val name = nameInput.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, "Please enter a display name", Toast.LENGTH_SHORT).show()
            nameInput.requestFocus()
            return
        }
        Identity.setMyName(this, name)
        refreshHeader()
        if (setupMode) {
            Identity.markWelcomeSeen(this)
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            startActivity(intent)
            finish()
        } else {
            Toast.makeText(this, "Profile saved", Toast.LENGTH_SHORT).show()
            finish()
        }
    }

    companion object {
        const val EXTRA_SETUP = "setup"
    }
}
