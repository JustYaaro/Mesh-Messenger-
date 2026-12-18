package com.justyaaro.meshmessenger

import android.content.Context
import android.content.pm.PackageManager
import androidx.test.core.app.ApplicationProvider
import androidx.test.ext.junit.runners.AndroidJUnit4
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumented smoke tests (need a device/emulator to run; CI
 * compile-checks them via assembleReleaseAndroidTest). They use a
 * throwaway preferences file and restore any setting they touch, so
 * running them on a real phone does not disturb chats or identity.
 */
@RunWith(AndroidJUnit4::class)
class MeshInstrumentedTest {

    private val context: Context
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun packageNameIsMeshMessenger() {
        assertEquals("com.justyaaro.meshmessenger", context.packageName)
    }

    @Test
    fun noInternetPermissionDeclared() {
        val info = context.packageManager.getPackageInfo(
            context.packageName, PackageManager.GET_PERMISSIONS
        )
        val permissions = info.requestedPermissions?.toList() ?: emptyList()
        assertFalse(
            "Mesh Messenger must never declare INTERNET",
            permissions.contains("android.permission.INTERNET")
        )
    }

    @Test
    fun vaultRoundTripAndPreviousCopyRecovery() {
        val prefs = context.getSharedPreferences(
            "mesh_test_vault", Context.MODE_PRIVATE
        )
        try {
            LocalVault.putString(
                prefs, "mesh_test_vault", "k", "first", commit = true
            )
            LocalVault.putString(
                prefs, "mesh_test_vault", "k", "second", commit = true
            )
            assertEquals(
                "second",
                LocalVault.getString(prefs, "mesh_test_vault", "k", null)
            )
            // Previous committed copy is kept for corruption recovery.
            assertEquals(
                "first",
                LocalVault.getPreviousString(prefs, "mesh_test_vault", "k")
            )
        } finally {
            prefs.edit().clear().commit()
            context.deleteSharedPreferences("mesh_test_vault")
        }
    }

    @Test
    fun languageSettingRoundTripsAndRestores() {
        val before = Settings.language(context)
        try {
            for (code in Settings.LANGUAGES) {
                Settings.setLanguage(context, code)
                assertEquals(code, Settings.language(context))
            }
        } finally {
            Settings.setLanguage(context, before)
        }
    }

    @Test
    fun batterySettingsRoundTripAndRestore() {
        val adaptive = Settings.adaptiveBattery(context)
        val saver = Settings.batterySaver(context)
        try {
            Settings.setAdaptiveBattery(context, !adaptive)
            assertEquals(!adaptive, Settings.adaptiveBattery(context))
            Settings.setBatterySaver(context, !saver)
            assertEquals(!saver, Settings.batterySaver(context))
        } finally {
            Settings.setAdaptiveBattery(context, adaptive)
            Settings.setBatterySaver(context, saver)
        }
    }

    @Test
    fun fragmentPayloadIsSane() {
        // 8 = legacy advertising floor; extended phones go higher.
        assertTrue(MeshEngine.maxPayload() >= 8)
        assertTrue(MeshEngine.maxMessageChars() >= 8 * Packet.MAX_CHUNKS)
    }
}
