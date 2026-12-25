package com.lanclip.app.network

import android.net.Network
import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.HostHello
import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.PairedSession
import com.lanclip.app.crypto.PairingQrData
import com.lanclip.app.crypto.ResponseCipher
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.EventListener
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.security.SecureRandom
import java.util.Arrays
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

enum class RequestTimeoutKind {
    PING,
    IMAGE,
    AUDIO_OR_BUNDLE,
}

data class HandshakeOutcome(
    val session: PairedSession,
    val hello: HostHello,
)

/** An HTTP answer that carries no proof of who sent it. Only good for choosing a message. */
enum class HostErrorKind(val message: String) {
    BUSY("PC is busy — try again in a moment"),
    RATE_LIMITED("PC refused too many attempts — try again in a minute"),
    REPLAY_REJECTED("PC refused an outdated request — try again"),
    OTHER("PC answered with an error — try again"),
    ;

    companion object {
        fun of(httpCode: Int): HostErrorKind = when (httpCode) {
            409 -> REPLAY_REJECTED
            429 -> RATE_LIMITED
            503 -> BUSY
            else -> OTHER
        }
    }
}

sealed class PingResult {
    data class Connected(
        val hostMode: String,
        val maxImageKb: Int?,
        val hostAudioEnabled: Boolean = false,
        val hostAudioWriteEnabled: Boolean = false,
        /** Where the PC says it can be reached. */
        val endpoint: Endpoint? = null,
    ) : PingResult()

    /** Something answered, but could not prove it is the paired PC. */
    data object Unverified : PingResult()
    data class Forbidden(val reason: String) : PingResult()
    data class HostError(val kind: HostErrorKind) : PingResult()

    /** No HTTP answer at all. */
    data object Unreachable : PingResult()
}

sealed class ImageSendResult {
    data class Success(
        val status: String,
        val maxImageKb: Int?,
        val audioStatus: String? = null,
        /** Host settings after the delivery. Null from a 2.0.0 host, like everything below. */
        val mode: String? = null,
        val audioEnabled: Boolean? = null,
        val audioWriteEnabled: Boolean? = null,
        val imageStatus: String? = null,
        val textStatus: String? = null,
        val copyReason: String? = null,
    ) : ImageSendResult()

    /** Something answered, but could not prove it is the paired PC. */
    data object Unverified : ImageSendResult()

    /** The whole frame was sent, but no answer arrived. It may have been delivered. */
    data object Unconfirmed : ImageSendResult()
    data class Rejected(val message: String, val errorCode: String? = null) : ImageSendResult()
    data class HostError(val kind: HostErrorKind) : ImageSendResult()

    /** No HTTP answer, and the frame was not sent completely. */
    data object Unreachable : ImageSendResult()
}

/**
 * Turns raw answers into results. Only an answer sealed by the PC is believed. Anyone on the LAN can
 * fake a plain one, so its HTTP code is used as a hint and its text is never shown.
 */
internal object ResponseReader {
    const val ROUTE_HANDSHAKE = "/v2/handshake"
    const val ROUTE_PING = "/v2/ping"
    const val ROUTE_IMAGE = "/v2/image"
    const val ROUTE_UNPAIR = "/v2/unpair"

    fun ping(httpCode: Int, answer: ByteArray, session: PairedSession, seqNum: Long): PingResult {
        val verified = ResponseCipher.open(answer, session.keys.s2c, session.sid, seqNum, ROUTE_PING)
            ?: return if (httpCode == 401) {
                PingResult.Unverified
            } else {
                PingResult.HostError(HostErrorKind.of(httpCode))
            }
        val json = jsonOrNull(verified.body) ?: return PingResult.HostError(HostErrorKind.OTHER)
        if (verified.status != 200) {
            return PingResult.Forbidden(errorOf(json, "Rejected (${verified.status})").second)
        }
        return PingResult.Connected(
            hostMode = json.optString("mode", "copy_only"),
            maxImageKb = HybridKemHandshake.parseMaxImageKb(json),
            hostAudioEnabled = json.optBoolean("audio_enabled", false),
            hostAudioWriteEnabled = json.optBoolean("audio_write_enabled", false),
            endpoint = json.optString("ip").ifBlank { null }?.let { Endpoint(it, json.optInt("port")) },
        )
    }

    fun send(httpCode: Int, answer: ByteArray, session: PairedSession, seqNum: Long): ImageSendResult {
        val verified = ResponseCipher.open(answer, session.keys.s2c, session.sid, seqNum, ROUTE_IMAGE)
            ?: return when (httpCode) {
                401 -> ImageSendResult.Unverified
                413 -> ImageSendResult.Rejected("File is too large", errorCode = "TOO_LARGE")
                else -> ImageSendResult.HostError(HostErrorKind.of(httpCode))
            }
        val json = jsonOrNull(verified.body) ?: return ImageSendResult.HostError(HostErrorKind.OTHER)
        // The PC was unpaired while it worked on this item.
        if (verified.status == 401) return ImageSendResult.Unverified
        if (verified.status != 200) {
            val (code, message) = errorOf(json, "Rejected (${verified.status})")
            return ImageSendResult.Rejected(message = message, errorCode = code)
        }
        return ImageSendResult.Success(
            status = json.optString("status", "copied"),
            maxImageKb = HybridKemHandshake.parseMaxImageKb(json),
            audioStatus = json.textOrNull("audio_status"),
            mode = json.textOrNull("mode"),
            audioEnabled = json.flagOrNull("audio_enabled"),
            audioWriteEnabled = json.flagOrNull("audio_write_enabled"),
            imageStatus = json.textOrNull("image_status"),
            textStatus = json.textOrNull("text_status"),
            copyReason = json.textOrNull("copy_reason"),
        )
    }

    /** True only if the PC proved that it removed the pairing. */
    fun unpaired(answer: ByteArray, session: PairedSession, seqNum: Long): Boolean =
        ResponseCipher.open(answer, session.keys.s2c, session.sid, seqNum, ROUTE_UNPAIR)?.status == 200

    private fun JSONObject.textOrNull(name: String): String? =
        if (isNull(name)) null else optString(name).ifBlank { null }

    private fun JSONObject.flagOrNull(name: String): Boolean? = if (isNull(name)) null else optBoolean(name)

    fun jsonOrNull(text: String): JSONObject? = runCatching { JSONObject(text) }.getOrNull()

    fun errorOf(json: JSONObject?, fallback: String): Pair<String?, String> {
        val code = json?.optString("error")?.ifBlank { null }
        return code to (json?.optString("message")?.ifBlank { null } ?: code ?: fallback)
    }
}

/** Notes whether the whole request left the phone, which decides if a lost answer matters. */
private class SentListener : EventListener() {
    @Volatile
    var bodySent = false

    override fun requestBodyEnd(call: Call, byteCount: Long) {
        bodySent = true
    }
}

object DeliveryId {
    private const val LEN = 16

    fun random(): ByteArray = ByteArray(LEN).also { SecureRandom().nextBytes(it) }
}

/**
 * Delivers [bytes] under one ID, trying once more if the first answer was lost. The PC answers a
 * repeated ID with the first result, so nothing is pasted twice. Wipes its own copy only.
 */
internal suspend fun deliverOnce(
    bytes: ByteArray,
    id: ByteArray = DeliveryId.random(),
    attempt: suspend (ByteArray) -> ImageSendResult?,
): ImageSendResult? {
    val tagged = id + bytes
    try {
        val first = attempt(tagged)
        if (first != ImageSendResult.Unconfirmed) return first
        // The first copy may have arrived, so a failed retry leaves the outcome unknown.
        return when (val second = attempt(tagged)) {
            ImageSendResult.Unreachable, is ImageSendResult.HostError -> ImageSendResult.Unconfirmed
            else -> second
        }
    } finally {
        Arrays.fill(tagged, 0.toByte())
    }
}

/**
 * Runs [block] again once if the network failed. The PC may have accepted a request whose answer
 * was lost, so callers must send identical bytes both times.
 */
internal suspend fun <T> retryOnceOnIoFailure(block: suspend () -> T): T =
    try {
        block()
    } catch (_: IOException) {
        block()
    }

/** Requests to the PC. */
interface HostLink {
    suspend fun performHandshake(wifiNetwork: Network, qrData: PairingQrData, clientName: String): Result<HandshakeOutcome>
    suspend fun ping(wifiNetwork: Network, session: PairedSession, seqNum: Long): PingResult

    /** [plaintext] starts with the delivery ID. The caller keeps and wipes it. */
    suspend fun sendMedia(
        wifiNetwork: Network,
        session: PairedSession,
        seqNum: Long,
        flag: Byte,
        plaintext: ByteArray,
    ): ImageSendResult

    /** Asks the PC to forget this phone. False if it did not confirm, for any reason. */
    suspend fun unpair(wifiNetwork: Network, session: PairedSession, seqNum: Long): Boolean

    fun resetConnectionPool()
    fun shutdown()
}

class LanClipClient(
    private val appVersion: String,
    private val socketFactoryFor: (Network) -> SocketFactory = { it.socketFactory },
) : HostLink {
    companion object {
        private const val CLIENT_HEADER = "X-LanClip-Client"
        private const val CLIENT_VALUE = "android-v1"
        private const val MAX_ANSWER_BYTES = 64L * 1024L
        private val JSON_MEDIA = "application/json; charset=utf-8".toMediaType()
        private val BINARY_MEDIA = "application/octet-stream".toMediaType()
    }

    private val clientLock = Any()
    private var lastNetworkHandle: Long = -1L
    private var lastSocketFactory: SocketFactory? = null

    private val rfc1918Dns = Dns { hostname ->
        val octets = Rfc1918Validator.parsePrivateIpv4Octets(hostname)
            ?: throw SecurityException("Refused DNS resolution for non-RFC 1918 host: $hostname")
        listOf(InetAddress.getByAddress(hostname, octets))
    }

    // Single shared OkHttp Dispatcher & ConnectionPool so repeated pings/captures never leak threads or pools.
    private val baseClient: OkHttpClient = OkHttpClient.Builder()
        .dns(rfc1918Dns)
        .protocols(listOf(Protocol.HTTP_1_1))
        .followRedirects(false)
        .followSslRedirects(false)
        .retryOnConnectionFailure(false)
        .build()

    private fun buildWifiClient(wifiNetwork: Network, timeoutKind: RequestTimeoutKind): OkHttpClient {
        val handle = wifiNetwork.networkHandle
        val socketFactory = synchronized(clientLock) {
            if (handle != lastNetworkHandle || lastSocketFactory == null) {
                baseClient.connectionPool.evictAll()
                lastNetworkHandle = handle
                lastSocketFactory = socketFactoryFor(wifiNetwork)
            }
            checkNotNull(lastSocketFactory)
        }

        val builder = baseClient.newBuilder()
            .socketFactory(socketFactory)

        when (timeoutKind) {
            RequestTimeoutKind.PING -> builder
                .callTimeout(1500, TimeUnit.MILLISECONDS)
                .connectTimeout(1000, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .writeTimeout(1000, TimeUnit.MILLISECONDS)
            RequestTimeoutKind.IMAGE -> builder
                .callTimeout(10, TimeUnit.SECONDS)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
            RequestTimeoutKind.AUDIO_OR_BUNDLE -> builder
                .callTimeout(55, TimeUnit.SECONDS)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(40, TimeUnit.SECONDS)
                .writeTimeout(12, TimeUnit.SECONDS)
        }
        return builder.build()
    }

    private suspend fun Call.awaitResponse(): Response = suspendCancellableCoroutine { cont ->
        cont.invokeOnCancellation { cancel() }
        enqueue(
            object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    if (cont.isActive) {
                        cont.resumeWithException(e)
                    }
                }

                override fun onResponse(call: Call, response: Response) {
                    if (cont.isActive) {
                        cont.resume(response)
                    } else {
                        response.close()
                    }
                }
            },
        )
    }

    override fun resetConnectionPool() {
        baseClient.connectionPool.evictAll()
    }

    override fun shutdown() {
        synchronized(clientLock) {
            lastNetworkHandle = -1L
            lastSocketFactory = null
        }
        baseClient.dispatcher.cancelAll()
        baseClient.connectionPool.evictAll()
        baseClient.dispatcher.executorService.shutdown()
    }

    override suspend fun performHandshake(
        wifiNetwork: Network,
        qrData: PairingQrData,
        clientName: String,
    ): Result<HandshakeOutcome> = withContext(Dispatchers.IO) {
        Rfc1918Validator.requireRfc1918(qrData.ip, qrData.port)
        val prepared = HybridKemHandshake.prepareClientHandshake(qrData, clientName, appVersion)
        try {
            val client = buildWifiClient(wifiNetwork, RequestTimeoutKind.IMAGE)
            val request = Request.Builder()
                .url("http://${qrData.ip}:${qrData.port}${ResponseReader.ROUTE_HANDSHAKE}")
                .header(CLIENT_HEADER, CLIENT_VALUE)
                .post(prepared.requestJson.toRequestBody(JSON_MEDIA))
                .build()

            val (code, body) = retryOnceOnIoFailure {
                client.newCall(request).awaitResponse().use {
                    it.code to String(it.peekBody(MAX_ANSWER_BYTES).bytes(), Charsets.UTF_8)
                }
            }
            if (code !in 200..299) {
                val message = ResponseReader.errorOf(ResponseReader.jsonOrNull(body), "HTTP $code").second
                return@withContext Result.failure(IllegalStateException(message))
            }
            val (session, hello) = HybridKemHandshake.verifyServerProof(prepared, body)
            Result.success(HandshakeOutcome(session, hello))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            prepared.wipeSecrets()
        }
    }

    override suspend fun ping(
        wifiNetwork: Network,
        session: PairedSession,
        seqNum: Long,
    ): PingResult = withContext(Dispatchers.IO) {
        try {
            val (code, answer) = post(
                client = buildWifiClient(wifiNetwork, RequestTimeoutKind.PING),
                route = ResponseReader.ROUTE_PING,
                session = session,
                seqNum = seqNum,
                flag = FrameCipher.FLAG_PING,
                plaintext = ByteArray(0),
            )
            ResponseReader.ping(code, answer, session, seqNum)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PingResult.Unreachable
        }
    }

    override suspend fun sendMedia(
        wifiNetwork: Network,
        session: PairedSession,
        seqNum: Long,
        flag: Byte,
        plaintext: ByteArray,
    ): ImageSendResult = withContext(Dispatchers.IO) {
        val sent = SentListener()
        try {
            val hasAudio = flag == FrameCipher.FLAG_AUDIO_WAV || flag == FrameCipher.FLAG_BUNDLE_MEDIA
            val timeoutKind = if (hasAudio) RequestTimeoutKind.AUDIO_OR_BUNDLE else RequestTimeoutKind.IMAGE
            val (code, answer) = post(
                client = buildWifiClient(wifiNetwork, timeoutKind).newBuilder().eventListener(sent).build(),
                route = ResponseReader.ROUTE_IMAGE,
                session = session,
                seqNum = seqNum,
                flag = flag,
                plaintext = plaintext,
            )
            ResponseReader.send(code, answer, session, seqNum)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            if (sent.bodySent) ImageSendResult.Unconfirmed else ImageSendResult.Unreachable
        }
    }

    override suspend fun unpair(
        wifiNetwork: Network,
        session: PairedSession,
        seqNum: Long,
    ): Boolean = withContext(Dispatchers.IO) {
        try {
            val (_, answer) = post(
                client = buildWifiClient(wifiNetwork, RequestTimeoutKind.PING),
                route = ResponseReader.ROUTE_UNPAIR,
                session = session,
                seqNum = seqNum,
                flag = FrameCipher.FLAG_UNPAIR,
                plaintext = ByteArray(0),
            )
            ResponseReader.unpaired(answer, session, seqNum)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
    }

    private suspend fun post(
        client: OkHttpClient,
        route: String,
        session: PairedSession,
        seqNum: Long,
        flag: Byte,
        plaintext: ByteArray,
    ): Pair<Int, ByteArray> {
        Rfc1918Validator.requireRfc1918(session.ip, session.port)
        val frame = FrameCipher.buildEncryptedFrame(
            flags = flag,
            sid = session.sid,
            seqNum = seqNum,
            kC2s = session.keys.c2s,
            plaintext = plaintext,
        )
        try {
            val request = Request.Builder()
                .url("http://${session.ip}:${session.port}$route")
                .header(CLIENT_HEADER, CLIENT_VALUE)
                .post(frame.toRequestBody(BINARY_MEDIA))
                .build()
            return client.newCall(request).awaitResponse().use { it.code to it.peekBody(MAX_ANSWER_BYTES).bytes() }
        } finally {
            Arrays.fill(frame, 0.toByte())
        }
    }
}
