package com.justyaaro.meshmessenger

import android.app.Activity
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.widget.Toast
import androidx.core.content.FileProvider
import java.io.File

/**
 * Phase 4 invite + launcher-icon actions.
 *
 * Invite: the mesh only works when people nearby have the app, and
 * there may be no internet to download it — so the app can share its
 * own APK file (Bluetooth / Nearby Share / any file channel the
 * system chooser offers). The installed APK is copied into the cache
 * dir and handed out through FileProvider; no storage permission, no
 * network. The copy happens off the main thread.
 */
object InviteShare {

    private const val SHARED_DIR = "shared"
    private const val APK_NAME = "MeshMessenger.apk"

    /** Shares this app's own APK file via the system chooser. */
    fun shareApk(activity: Activity) {
        Toast.makeText(
            activity, R.string.invite_preparing, Toast.LENGTH_SHORT
        ).show()
        Thread {
            try {
                val source = File(activity.applicationInfo.sourceDir)
                val dir = File(activity.cacheDir, SHARED_DIR)
                if (!dir.exists()) dir.mkdirs()
                val copy = File(dir, APK_NAME)
                // Refresh the copy when the installed APK changed
                // (app updated since the last share).
                if (!copy.exists() || copy.length() != source.length() ||
                    copy.lastModified() < source.lastModified()
                ) {
                    source.inputStream().use { input ->
                        copy.outputStream().use { output ->
                            input.copyTo(output)
                        }
                    }
                }
                val uri = FileProvider.getUriForFile(
                    activity,
                    activity.packageName + ".fileprovider",
                    copy
                )
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "application/vnd.android.package-archive"
                    putExtra(Intent.EXTRA_STREAM, uri)
                    putExtra(
                        Intent.EXTRA_TEXT,
                        activity.getString(R.string.invite_share_text)
                    )
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                activity.runOnUiThread {
                    try {
                        activity.startActivity(
                            Intent.createChooser(
                                intent,
                                activity.getString(R.string.invite_title)
                            )
                        )
                    } catch (e: Exception) {
                        Toast.makeText(
                            activity, R.string.invite_failed,
                            Toast.LENGTH_LONG
                        ).show()
                    }
                }
            } catch (e: Exception) {
                activity.runOnUiThread {
                    Toast.makeText(
                        activity, R.string.invite_failed, Toast.LENGTH_LONG
                    ).show()
                }
            }
        }.start()
    }

    /** Shares the Mesh ID as plain text (existing behavior, one place). */
    fun shareMyId(activity: Activity) {
        val share = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(
                Intent.EXTRA_TEXT,
                activity.getString(
                    R.string.share_id_text,
                    Identity.format(Identity.myId(activity))
                )
            )
        }
        activity.startActivity(
            Intent.createChooser(share, activity.getString(R.string.share_my_id))
        )
    }
}

/**
 * Launcher icon variants via activity-aliases. Exactly one alias is
 * enabled at a time; the manifest enables the blue default, so a fresh
 * install always has a launcher entry. Switching uses
 * DONT_KILL_APP, though some launchers still refresh (the icon may
 * move or briefly disappear) — the settings UI warns about that.
 */
object AppIcons {

    fun apply(context: Context, variant: IconVariant) {
        val manager = context.packageManager
        for (candidate in IconVariant.values()) {
            val state = if (candidate == variant) {
                PackageManager.COMPONENT_ENABLED_STATE_ENABLED
            } else {
                PackageManager.COMPONENT_ENABLED_STATE_DISABLED
            }
            try {
                manager.setComponentEnabledSetting(
                    ComponentName(context.packageName, candidate.aliasName),
                    state,
                    PackageManager.DONT_KILL_APP
                )
            } catch (e: Exception) {
                // A launcher quirk must not crash settings; the saved
                // preference still records the user's choice.
            }
        }
        Settings.setIconVariant(context, variant)
    }
}
