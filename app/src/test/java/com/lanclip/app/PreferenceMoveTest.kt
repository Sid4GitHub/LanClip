package com.lanclip.app

import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.preferencesOf
import androidx.datastore.preferences.core.stringPreferencesKey
import com.lanclip.app.crypto.SessionStore
import org.junit.Assert.assertEquals
import org.junit.Test

class PreferenceMoveTest {
    @Test
    fun settingsMoveButTheSealedPairingDoesNot() {
        val camera = booleanPreferencesKey("camera_enabled")
        val brush = intPreferencesKey("last_brush_color_argb")
        val old = preferencesOf(
            camera to false,
            brush to 42,
            stringPreferencesKey("encrypted_session_v2") to "sealed",
        )
        val moved = SessionStore.copyPreferences(old, preferencesOf())
        assertEquals(preferencesOf(camera to false, brush to 42), moved)
    }
}
