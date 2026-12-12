package com.justyaaro.meshmessenger

import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.widget.Button
import androidx.appcompat.app.AppCompatActivity

/**
 * First-launch welcome page. Shown once; after profile setup the
 * welcome_seen flag keeps it from appearing again.
 */
class WelcomeActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Settings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_welcome)
        Glass.applyAurora(this)
        Glass.pressable(findViewById(R.id.getStartedButton), 0.97f)

        findViewById<Button>(R.id.getStartedButton).setOnClickListener {
            startActivity(
                Intent(this, ProfileActivity::class.java)
                    .putExtra(ProfileActivity.EXTRA_SETUP, true)
            )
        }
    }
}
