package com.justyaaro.meshmessenger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity

/**
 * Profile page: display name + everything about your Mesh ID.
 *
 * In setup mode (first launch, after the welcome page) a display name is
 * required and Continue leads into the chat list. Later it opens from the
 * chat-list toolbar to edit the name and copy/share the ID.
 */
class ProfileActivity : AppCompatActivity() {

    private lateinit var nameInput: EditText
    private lateinit var avatarView: TextView
    private var setupMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)

        setupMode = intent.getBooleanExtra(EXTRA_SETUP, false)

        val myId = Identity.myId(this)
        nameInput = findViewById(R.id.profileNameInput)
        avatarView = findViewById(R.id.profileAvatar)
        val title = findViewById<TextView>(R.id.profileTitle)
        val subtitle = findViewById<TextView>(R.id.profileSubtitle)
        val saveButton = findViewById<Button>(R.id.profileSaveButton)

        title.text = if (setupMode) "Set up your profile" else "Profile"
        subtitle.text = if (setupMode) {
            "Pick a display name. Your Mesh ID below is your address — " +
                "share it so people can message you."
        } else {
            "Your Mesh ID is your address — share it so people can message you."
        }
        saveButton.text = if (setupMode) "Continue" else "Save"

        nameInput.setText(Identity.myName(this))
        findViewById<TextView>(R.id.profileIdText).text = Identity.format(myId)
        refreshAvatar()

        findViewById<Button>(R.id.profileCopyButton).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("Mesh Messenger ID", Identity.format(myId))
            )
            Toast.makeText(this, "ID copied", Toast.LENGTH_SHORT).show()
        }
        findViewById<Button>(R.id.profileShareButton).setOnClickListener {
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
        saveButton.setOnClickListener { save() }
    }

    private fun refreshAvatar() {
        val name = Identity.myName(this).ifBlank { "?" }
        Avatar.bind(avatarView, name, Identity.myId(this))
    }

    private fun save() {
        val name = nameInput.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, "Please enter a display name", Toast.LENGTH_SHORT).show()
            nameInput.requestFocus()
            return
        }
        Identity.setMyName(this, name)
        refreshAvatar()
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
