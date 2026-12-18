package com.justyaaro.meshmessenger

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import androidx.appcompat.app.AppCompatActivity
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat

/**
 * Base activity applying the Phase 2 screen protections to every
 * screen: app-language wrapping, appearance, screenshot protection
 * (FLAG_SECURE, which also blanks the recents thumbnail) when the
 * user turned it on, and the app-lock gate on resume.
 */
abstract class SecureActivity : AppCompatActivity() {

    override fun attachBaseContext(newBase: Context) {
        super.attachBaseContext(Settings.wrap(newBase))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        Settings.applyAppearance(this)
        super.onCreate(savedInstanceState)
        applyScreenshotProtection()
    }

    override fun setContentView(layoutResID: Int) {
        super.setContentView(layoutResID)
        applyEdgeToEdgeInsets()
    }

    override fun setContentView(view: View?) {
        super.setContentView(view)
        applyEdgeToEdgeInsets()
    }

    /**
     * Android 15 (targetSdk 35) enforces edge-to-edge: content draws
     * behind the status/navigation bars. Pad the content root by the
     * system-bar + cutout insets (and the keyboard inset, whichever
     * is taller at the bottom) so nothing hides under the bars, while
     * the window background/aurora still fills the whole screen.
     * The root's own padding is preserved and added to. Below
     * Android 15 the window already fits inside the bars, so this is
     * a no-op there.
     */
    private fun applyEdgeToEdgeInsets() {
        if (Build.VERSION.SDK_INT < 35) return
        val content = findViewById<ViewGroup>(android.R.id.content)
            ?: return
        val root = content.getChildAt(0) ?: return
        val initialLeft = root.paddingLeft
        val initialTop = root.paddingTop
        val initialRight = root.paddingRight
        val initialBottom = root.paddingBottom
        ViewCompat.setOnApplyWindowInsetsListener(root) { view, insets ->
            val bars = insets.getInsets(
                WindowInsetsCompat.Type.systemBars() or
                    WindowInsetsCompat.Type.displayCutout()
            )
            val ime = insets.getInsets(WindowInsetsCompat.Type.ime())
            view.setPadding(
                initialLeft + bars.left,
                initialTop + bars.top,
                initialRight + bars.right,
                initialBottom + maxOf(bars.bottom, ime.bottom)
            )
            insets
        }
        ViewCompat.requestApplyInsets(root)
    }

    /** Re-apply after the setting changes without recreating. */
    fun applyScreenshotProtection() {
        if (Settings.screenshotProtection(this)) {
            window.setFlags(
                WindowManager.LayoutParams.FLAG_SECURE,
                WindowManager.LayoutParams.FLAG_SECURE
            )
        } else {
            window.clearFlags(WindowManager.LayoutParams.FLAG_SECURE)
        }
    }

    override fun onResume() {
        super.onResume()
        AppLock.onActivityResumed(this)
    }

    override fun onPause() {
        AppLock.onActivityPaused(this)
        super.onPause()
    }

    @Deprecated("Deprecated in Java")
    override fun onActivityResult(requestCode: Int, resultCode: Int, data: Intent?) {
        super.onActivityResult(requestCode, resultCode, data)
        if (requestCode == AppLock.REQUEST_DEVICE_CREDENTIAL) {
            AppLock.onDeviceCredentialResult(resultCode)
        }
    }
}
