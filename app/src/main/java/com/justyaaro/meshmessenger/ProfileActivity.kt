package com.justyaaro.meshmessenger

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.text.Editable
import android.text.TextWatcher
import android.view.View
import android.widget.EditText
import android.widget.TextView
import android.widget.Toast

/**
 * WhatsApp iOS profile page: grouped background, flat inset cards,
 * inline title with Done. Edits auto-save as you type (and on pause);
 * Done simply leaves — in setup mode it validates the name, marks
 * welcome seen and enters the chat list, exactly as before.
 *
 * The Mesh ID is shown once, small, under the name in the header card;
 * My QR Code / Copy ID / Share ID are chevron rows.
 */
class ProfileActivity : SecureActivity() {

    private lateinit var nameInput: EditText
    private lateinit var aboutInput: EditText
    private lateinit var avatarView: TextView
    private lateinit var nameDisplay: TextView
    private var setupMode = false

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_profile)

        setupMode = intent.getBooleanExtra(EXTRA_SETUP, false)

        val myId = Identity.myId(this)
        nameInput = findViewById(R.id.profileNameInput)
        aboutInput = findViewById(R.id.profileAboutInput)
        avatarView = findViewById(R.id.profileAvatar)
        nameDisplay = findViewById(R.id.profileNameDisplay)
        val title = findViewById<TextView>(R.id.profileTitle)
        val done = findViewById<TextView>(R.id.profileDone)
        val back = findViewById<View>(R.id.profileBack)

        title.text = getString(
            if (setupMode) R.string.setup_title else R.string.profile_title
        )
        back.visibility = if (setupMode) View.INVISIBLE else View.VISIBLE
        back.setOnClickListener { finish() }
        done.setOnClickListener { done() }

        nameInput.setText(Identity.myName(this))
        aboutInput.setText(Identity.myAbout(this))
        findViewById<TextView>(R.id.profileIdSmall).text = Identity.format(myId)
        refreshHeader()

        // Auto-save: every keystroke persists (blank name never
        // overwrites the saved one; Done/setup still validates).
        nameInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                val name = s?.toString()?.trim().orEmpty()
                if (name.isNotEmpty()) Identity.setMyName(this@ProfileActivity, name)
                refreshHeader()
            }
        })
        aboutInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) {}
            override fun afterTextChanged(s: Editable?) {
                Identity.setMyAbout(
                    this@ProfileActivity, s?.toString().orEmpty()
                )
            }
        })

        findViewById<View>(R.id.profileQrRow).setOnClickListener {
            startActivity(Intent(this, QrActivity::class.java))
        }
        findViewById<View>(R.id.profileCopyRow).setOnClickListener {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(
                ClipData.newPlainText("Mesh Messenger ID", Identity.format(myId))
            )
            Toast.makeText(this, R.string.id_copied, Toast.LENGTH_SHORT).show()
        }
        findViewById<View>(R.id.profileShareRow).setOnClickListener {
            InviteShare.shareMyId(this)
        }
        Glass.pressable(done, 0.94f)
        Glass.pressable(back, 0.94f)
        Glass.pressable(findViewById(R.id.profileQrRow), 0.98f)
        Glass.pressable(findViewById(R.id.profileCopyRow), 0.98f)
        Glass.pressable(findViewById(R.id.profileShareRow), 0.98f)
    }

    override fun onPause() {
        // Belt and braces for auto-save if the app is backgrounded
        // mid-edit; blank name still never overwrites.
        if (::nameInput.isInitialized) {
            val name = nameInput.text.toString().trim()
            if (name.isNotEmpty()) Identity.setMyName(this, name)
        }
        if (::aboutInput.isInitialized) {
            Identity.setMyAbout(this, aboutInput.text.toString())
        }
        super.onPause()
    }

    private fun refreshHeader() {
        val typed = if (::nameInput.isInitialized) nameInput.text.toString().trim() else ""
        val name = typed.ifBlank { Identity.myName(this) }
        nameDisplay.text = name.ifBlank { getString(R.string.your_name) }
        Avatar.bind(avatarView, name.ifBlank { "?" }, Identity.myId(this))
    }

    private fun done() {
        val name = nameInput.text.toString().trim()
        if (name.isEmpty()) {
            Toast.makeText(this, R.string.enter_display_name, Toast.LENGTH_SHORT).show()
            nameInput.requestFocus()
            return
        }
        Identity.setMyName(this, name)
        Identity.setMyAbout(this, aboutInput.text.toString())
        refreshHeader()
        if (setupMode) {
            Identity.markWelcomeSeen(this)
            val intent = Intent(this, MainActivity::class.java).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK
            }
            startActivity(intent)
        }
        finish()
    }

    companion object {
        const val EXTRA_SETUP = "setup"
    }
}
