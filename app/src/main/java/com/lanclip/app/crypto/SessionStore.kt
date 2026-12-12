package com.lanclip.app.crypto

import android.content.Context
import androidx.datastore.preferences.core.edit
import androidx.datastore.preferences.core.stringPreferencesKey
import androidx.datastore.preferences.preferencesDataStore
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject
import java.util.Arrays
import java.util.Base64

private val Context.lanClipDataStore by preferencesDataStore(name = "lanclip_session")

data class PairedSession(
    val host: String,
    val ip: String,
    val port: Int,
    val sid: ByteArray,
    val kC2s: ByteArray,
    val kS2c: ByteArray,
    val seqNum: Long,
) {
    fun wipeInMemory() {
        Arrays.fill(sid, 0.toByte())
        Arrays.fill(kC2s, 0.toByte())
        Arrays.fill(kS2c, 0.toByte())
    }
}

class SessionStore(context: Context) {
    private val appContext = context.applicationContext
    private val seqMutex = Mutex()

    companion object {
        private val KEY_SESSION_BLOB = stringPreferencesKey("encrypted_session_v1")
    }

    val sessionFlow: Flow<PairedSession?> = appContext.lanClipDataStore.data.map { prefs ->
        val sealed = prefs[KEY_SESSION_BLOB] ?: return@map null
        decodeSealedSession(sealed)
    }

    suspend fun getSession(): PairedSession? = sessionFlow.first()

    suspend fun saveSession(session: PairedSession) {
        seqMutex.withLock {
            writeSessionLocked(session)
        }
    }

    /**
     * Atomically reserves and persists the next monotonic SeqNum (>= 1) before frame encryption,
     * guaranteeing a nonce/SeqNum pair is never reused across process crashes or concurrent requests.
     */
    suspend fun allocateNextSeqNum(): Pair<PairedSession, Long>? {
        return seqMutex.withLock {
            val current = getSession() ?: return@withLock null
            val nextSeq = current.seqNum + 1L
            val updated = current.copy(seqNum = nextSeq)
            writeSessionLocked(updated)
            Pair(updated, nextSeq)
        }
    }

    suspend fun clearSession() {
        seqMutex.withLock {
            appContext.lanClipDataStore.edit { prefs ->
                prefs.remove(KEY_SESSION_BLOB)
            }
        }
    }

    private suspend fun writeSessionLocked(session: PairedSession) {
        val b64 = Base64.getUrlEncoder().withoutPadding()
        val json = JSONObject().apply {
            put("host", session.host)
            put("ip", session.ip)
            put("port", session.port)
            put("sid", b64.encodeToString(session.sid))
            put("k_c2s", b64.encodeToString(session.kC2s))
            put("k_s2c", b64.encodeToString(session.kS2c))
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
            val kC2s = b64.decode(json.getString("k_c2s"))
            val kS2c = b64.decode(json.getString("k_s2c"))
            if (sid.size != 16 || kC2s.size != 32 || kS2c.size != 32) {
                return null
            }
            PairedSession(
                host = json.getString("host"),
                ip = json.getString("ip"),
                port = json.getInt("port"),
                sid = sid,
                kC2s = kC2s,
                kS2c = kS2c,
                seqNum = json.getLong("seq_num"),
            )
        } catch (_: Exception) {
            null
        }
    }
}
