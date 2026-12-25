package com.lanclip.app.crypto

import android.content.Context
import androidx.datastore.core.DataMigration
import androidx.datastore.preferences.core.Preferences
import androidx.datastore.preferences.core.booleanPreferencesKey
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.intPreferencesKey
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import com.lanclip.app.camera.BrushGeometry
import com.lanclip.app.network.Endpoint
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import org.json.JSONObject
import java.util.Arrays
import java.util.Base64

private val Context.lanClipDataStore by preferencesDataStore(name = "lanclip_session")

/** Settings have their own file, so using a sequence number no longer re-reads and rewrites them. */
private val Context.lanClipPreferences by preferencesDataStore(
    name = "lanclip_preferences",
    produceMigrations = { context -> listOf(MoveOutOfSessionFile(context)) },
)

private class MoveOutOfSessionFile(private val context: Context) : DataMigration<Preferences> {
    override suspend fun shouldMigrate(currentData: Preferences): Boolean {
        val old = context.lanClipDataStore.data.first()
        return SessionStore.PREFERENCE_KEYS.any { it in old }
    }

    override suspend fun migrate(currentData: Preferences): Preferences =
        SessionStore.copyPreferences(context.lanClipDataStore.data.first(), currentData)

    override suspend fun cleanUp() {
        context.lanClipDataStore.edit { old -> SessionStore.PREFERENCE_KEYS.forEach { old.remove(it) } }
    }
}
data class CropPreferences(
    val cropAfterCameraCapture: Boolean = false,
    val cropAfterGalleryShare: Boolean = false,
    val cameraEnabled: Boolean = true,
    val audioEnabled: Boolean = false,
    val hideFromScreenshots: Boolean = false,
    val lastBrushColorArgb: Int = BrushGeometry.PRESET_COLORS_ARGB.first(),
    val lastBrushColorIsPaper: Boolean = false,
    val customBrushColorsArgb: List<Int> = emptyList(),
)

class PairedSession(
    val host: String,
    val ip: String,
    val port: Int,
    val sid: ByteArray,
    /** Recognises this PC's network announcements. */
    val discoveryKey: ByteArray,
    val keys: EpochState,
    val seqNum: Long,
) {
    fun wipeInMemory() {
        Arrays.fill(sid, 0.toByte())
        Arrays.fill(discoveryKey, 0.toByte())
        keys.wipe()
    }

    /** The same pairing at another address. Shares its key arrays with this one. */
    internal fun at(endpoint: Endpoint): PairedSession = PairedSession(
        host = host,
        ip = endpoint.ip,
        port = endpoint.port,
        sid = sid,
        discoveryKey = discoveryKey,
        keys = keys,
        seqNum = seqNum,
    )

    /** An independent copy that can be wiped on its own. */
    internal fun copy(): PairedSession = PairedSession(
        host = host,
        ip = ip,
        port = port,
        sid = sid.copyOf(),
        discoveryKey = discoveryKey.copyOf(),
        keys = keys.copy(),
        seqNum = seqNum,
    )

    /** Shares its key arrays with this one. */
    internal fun withSeqNum(value: Long): PairedSession = PairedSession(
        host = host,
        ip = ip,
        port = port,
        sid = sid,
        discoveryKey = discoveryKey,
        keys = keys,
        seqNum = value,
    )

    /** Moves to [next], replacing the keys when it starts a new epoch. */
    internal fun advancedTo(next: Long): PairedSession = PairedSession(
        host = host,
        ip = ip,
        port = port,
        sid = sid,
        discoveryKey = discoveryKey,
        keys = keys.advanceTo(SessionKeys.epochOf(next)),
        seqNum = next,
    )
}

/** Everything the app remembers. An interface so flows can be tested without Android storage. */
interface SessionRepository {
    val cropPreferencesFlow: Flow<CropPreferences>

    /** Returns a copy that the caller should wipe. */
    suspend fun getSession(): PairedSession?
    suspend fun saveSession(session: PairedSession)

    /** Uses the next sequence number. Returns null if nothing is paired. */
    suspend fun allocateNextSeqNum(): Pair<PairedSession, Long>?
    suspend fun moveTo(sid: ByteArray, endpoint: Endpoint)

    /** Removes a pairing made with the previous protocol. Returns true if there was one. */
    suspend fun removeOutdatedSession(): Boolean
    suspend fun clearSession()
    suspend fun setCropAfterCameraCapture(enabled: Boolean)
    suspend fun setCropAfterGalleryShare(enabled: Boolean)
    suspend fun setCameraEnabled(enabled: Boolean)
    suspend fun setAudioEnabled(enabled: Boolean)
    suspend fun setHideFromScreenshots(enabled: Boolean)
    suspend fun setLastBrushColor(colorArgb: Int, isPaperColor: Boolean, customColorsArgb: List<Int>)
}

class SessionStore(context: Context) : SessionRepository {
    private val appContext = context.applicationContext
    private val vault = SessionVault(
        object : SessionStorage {
            override suspend fun read(): PairedSession? =
                appContext.lanClipDataStore.data.first()[KEY_SESSION_BLOB]?.let(::decodeSealedSession)

            override suspend fun write(session: PairedSession) = writeSession(session)

            override suspend fun clear() {
                appContext.lanClipDataStore.edit { prefs -> prefs.remove(KEY_SESSION_BLOB) }
            }
        },
    )

    companion object {
        private val KEY_SESSION_BLOB = stringPreferencesKey("encrypted_session_v2")
        private val KEY_OUTDATED_SESSION_BLOB = stringPreferencesKey("encrypted_session_v1")
        private val KEY_CROP_AFTER_CAMERA_CAPTURE = booleanPreferencesKey("crop_after_camera_capture")
        private val KEY_CROP_AFTER_GALLERY_SHARE = booleanPreferencesKey("crop_after_gallery_share")
        private val KEY_CAMERA_ENABLED = booleanPreferencesKey("camera_enabled")
        private val KEY_AUDIO_ENABLED = booleanPreferencesKey("audio_enabled")
        private val KEY_HIDE_FROM_SCREENSHOTS = booleanPreferencesKey("hide_from_screenshots")
        private val KEY_LAST_BRUSH_COLOR_ARGB = intPreferencesKey("last_brush_color_argb")
        private val KEY_LAST_BRUSH_COLOR_IS_PAPER = booleanPreferencesKey("last_brush_color_is_paper")
        private val KEY_CUSTOM_BRUSH_COLORS_ARGB = stringPreferencesKey("custom_brush_colors_argb")

        internal val PREFERENCE_KEYS: List<Preferences.Key<*>> = listOf(
            KEY_CROP_AFTER_CAMERA_CAPTURE,
            KEY_CROP_AFTER_GALLERY_SHARE,
            KEY_CAMERA_ENABLED,
            KEY_AUDIO_ENABLED,
            KEY_HIDE_FROM_SCREENSHOTS,
            KEY_LAST_BRUSH_COLOR_ARGB,
            KEY_LAST_BRUSH_COLOR_IS_PAPER,
            KEY_CUSTOM_BRUSH_COLORS_ARGB,
        )

        /** Adds the settings found in [from] to [to], leaving out the sealed pairing. */
        internal fun copyPreferences(from: Preferences, to: Preferences): Preferences {
            val result = to.toMutablePreferences()
            fun <T> copy(key: Preferences.Key<T>) {
                from[key]?.let { result[key] = it }
            }
            PREFERENCE_KEYS.forEach { copy(it) }
            return result
        }
    }

    override val cropPreferencesFlow: Flow<CropPreferences> = appContext.lanClipPreferences.data.map { prefs ->
        CropPreferences(
            cropAfterCameraCapture = prefs[KEY_CROP_AFTER_CAMERA_CAPTURE] ?: false,
            cropAfterGalleryShare = prefs[KEY_CROP_AFTER_GALLERY_SHARE] ?: false,
            cameraEnabled = prefs[KEY_CAMERA_ENABLED] ?: true,
            audioEnabled = prefs[KEY_AUDIO_ENABLED] ?: false,
            hideFromScreenshots = prefs[KEY_HIDE_FROM_SCREENSHOTS] ?: false,
            lastBrushColorArgb = (prefs[KEY_LAST_BRUSH_COLOR_ARGB]
                ?: BrushGeometry.PRESET_COLORS_ARGB.first()) or 0xFF000000.toInt(),
            lastBrushColorIsPaper = prefs[KEY_LAST_BRUSH_COLOR_IS_PAPER] ?: false,
            customBrushColorsArgb = BrushGeometry.decodeCustomColors(
                prefs[KEY_CUSTOM_BRUSH_COLORS_ARGB],
            ),
        )
    }.distinctUntilChanged()

    override suspend fun getSession(): PairedSession? = vault.get()

    override suspend fun setCropAfterCameraCapture(enabled: Boolean) = set(KEY_CROP_AFTER_CAMERA_CAPTURE, enabled)

    override suspend fun setCropAfterGalleryShare(enabled: Boolean) = set(KEY_CROP_AFTER_GALLERY_SHARE, enabled)

    override suspend fun setCameraEnabled(enabled: Boolean) = set(KEY_CAMERA_ENABLED, enabled)

    override suspend fun setAudioEnabled(enabled: Boolean) = set(KEY_AUDIO_ENABLED, enabled)

    override suspend fun setHideFromScreenshots(enabled: Boolean) = set(KEY_HIDE_FROM_SCREENSHOTS, enabled)

    private suspend fun set(key: Preferences.Key<Boolean>, enabled: Boolean) {
        appContext.lanClipPreferences.edit { prefs -> prefs[key] = enabled }
    }

    override suspend fun setLastBrushColor(
        colorArgb: Int,
        isPaperColor: Boolean,
        customColorsArgb: List<Int>,
    ) {
        val opaque = colorArgb or 0xFF000000.toInt()
        appContext.lanClipPreferences.edit { prefs ->
            prefs[KEY_LAST_BRUSH_COLOR_ARGB] = opaque
            prefs[KEY_LAST_BRUSH_COLOR_IS_PAPER] = isPaperColor
            prefs[KEY_CUSTOM_BRUSH_COLORS_ARGB] = BrushGeometry.encodeCustomColors(customColorsArgb)
        }
    }
    override suspend fun saveSession(session: PairedSession) = vault.replace(session)

    override suspend fun allocateNextSeqNum(): Pair<PairedSession, Long>? = vault.allocate()

    override suspend fun moveTo(sid: ByteArray, endpoint: Endpoint) = vault.moveTo(sid, endpoint)

    override suspend fun removeOutdatedSession(): Boolean {
        if (KEY_OUTDATED_SESSION_BLOB !in appContext.lanClipDataStore.data.first()) return false
        appContext.lanClipDataStore.edit { prefs -> prefs.remove(KEY_OUTDATED_SESSION_BLOB) }
        return true
    }

    override suspend fun clearSession() = vault.clear()

    private suspend fun writeSession(session: PairedSession) {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val json = JSONObject().apply {
            put("host", session.host)
            put("ip", session.ip)
            put("port", session.port)
            put("sid", b64.encodeToString(session.sid))
            put("discovery", b64.encodeToString(session.discoveryKey))
            put("epoch", session.keys.epoch)
            put("k_c2s", b64.encodeToString(session.keys.c2s))
            put("k_s2c", b64.encodeToString(session.keys.s2c))
            put("next_chain", b64.encodeToString(session.keys.nextChain))
            put("seq_num", session.seqNum)
        }.toString()
        val sealed = KeystoreCipher.encrypt(json)
        appContext.lanClipDataStore.edit { prefs ->
            prefs[KEY_SESSION_BLOB] = sealed
        }
    }

    private fun decodeSealedSession(sealed: String): PairedSession? {
        return try {
            val json = JSONObject(KeystoreCipher.decrypt(sealed))
            val b64 = Base64.getUrlDecoder()
            val sid = b64.decode(json.getString("sid"))
            val discoveryKey = b64.decode(json.getString("discovery"))
            val keys = EpochState(
                epoch = json.getLong("epoch"),
                c2s = b64.decode(json.getString("k_c2s")),
                s2c = b64.decode(json.getString("k_s2c")),
                nextChain = b64.decode(json.getString("next_chain")),
            )
            val allKeys = listOf(discoveryKey, keys.c2s, keys.s2c, keys.nextChain)
            if (sid.size != 16 || allKeys.any { it.size != 32 }) {
                return null
            }
            PairedSession(
                host = json.getString("host"),
                ip = json.getString("ip"),
                port = json.getInt("port"),
                sid = sid,
                discoveryKey = discoveryKey,
                keys = keys,
                seqNum = json.getLong("seq_num"),
            )
        } catch (_: Exception) {
            null
        }
    }
}
