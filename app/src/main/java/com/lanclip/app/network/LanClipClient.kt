package com.lanclip.app.network

import android.net.Network
import com.lanclip.app.crypto.FrameCipher
import com.lanclip.app.crypto.HybridKemHandshake
import com.lanclip.app.crypto.PairedSession
import com.lanclip.app.crypto.PairingQrData
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import okhttp3.Call
import okhttp3.Callback
import okhttp3.Dns
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONObject
import java.io.IOException
import java.net.InetAddress
import java.util.Arrays
import java.util.concurrent.TimeUnit
import javax.net.SocketFactory
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException

data class HandshakeOutcome(
    val session: PairedSession,
    val maxImageKb: Int?,
)

sealed class PingResult {
    data class Connected(val hostMode: String, val maxImageKb: Int?) : PingResult()
    data object SessionExpired : PingResult()
    data class Forbidden(val reason: String) : PingResult()
    data object Unreachable : PingResult()
}

sealed class ImageSendResult {
    data class Success(val status: String, val maxImageKb: Int?) : ImageSendResult()
    data object SessionExpired : ImageSendResult()
    data class Rejected(val message: String) : ImageSendResult()
    data object Unreachable : ImageSendResult()
}

class LanClipClient {
    companion object {
        private const val CLIENT_HEADER = "X-LanClip-Client"
        private const val CLIENT_VALUE = "android-v1"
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

    private fun buildWifiClient(wifiNetwork: Network, isPing: Boolean): OkHttpClient {
        val handle = wifiNetwork.networkHandle
        val socketFactory = synchronized(clientLock) {
            if (handle != lastNetworkHandle || lastSocketFactory == null) {
                baseClient.connectionPool.evictAll()
                lastNetworkHandle = handle
                lastSocketFactory = wifiNetwork.socketFactory
            }
            checkNotNull(lastSocketFactory)
        }

        val builder = baseClient.newBuilder()
            .socketFactory(socketFactory)

        if (isPing) {
            builder
                .callTimeout(1500, TimeUnit.MILLISECONDS)
                .connectTimeout(1000, TimeUnit.MILLISECONDS)
                .readTimeout(1500, TimeUnit.MILLISECONDS)
                .writeTimeout(1000, TimeUnit.MILLISECONDS)
        } else {
            builder
                .callTimeout(10, TimeUnit.SECONDS)
                .connectTimeout(3, TimeUnit.SECONDS)
                .readTimeout(5, TimeUnit.SECONDS)
                .writeTimeout(5, TimeUnit.SECONDS)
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

    fun resetConnectionPool() {
        baseClient.connectionPool.evictAll()
    }

    fun shutdown() {
        synchronized(clientLock) {
            lastNetworkHandle = -1L
            lastSocketFactory = null
        }
        baseClient.dispatcher.cancelAll()
        baseClient.connectionPool.evictAll()
        baseClient.dispatcher.executorService.shutdown()
    }

    suspend fun performHandshake(
        wifiNetwork: Network,
        qrData: PairingQrData,
        clientName: String,
    ): Result<HandshakeOutcome> = withContext(Dispatchers.IO) {
        Rfc1918Validator.requireRfc1918(qrData.ip, qrData.port)
        val prepared = HybridKemHandshake.prepareClientHandshake(qrData, clientName)
        try {
            val client = buildWifiClient(wifiNetwork, isPing = false)
            val request = Request.Builder()
                .url("http://${qrData.ip}:${qrData.port}/v1/handshake")
                .header(CLIENT_HEADER, CLIENT_VALUE)
                .post(prepared.requestJson.toRequestBody(JSON_MEDIA))
                .build()

            client.newCall(request).awaitResponse().use { resp ->
                val body = resp.body.string()
                if (!resp.isSuccessful) {
                    val msg = parseErrorMessage(body, "HTTP ${resp.code}")
                    return@withContext Result.failure(IllegalStateException(msg))
                }
                val session = HybridKemHandshake.verifyServerProof(prepared, body)
                val maxImageKb = parseMaxImageKb(JSONObject(body))
                Result.success(HandshakeOutcome(session, maxImageKb))
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        } finally {
            prepared.wipeSecrets()
        }
    }

    suspend fun ping(
        wifiNetwork: Network,
        session: PairedSession,
        seqNum: Long,
    ): PingResult = withContext(Dispatchers.IO) {
        var frame: ByteArray? = null
        try {
            Rfc1918Validator.requireRfc1918(session.ip, session.port)
            val builtFrame = FrameCipher.buildEncryptedFrame(
                flags = FrameCipher.FLAG_PING,
                sid = session.sid,
                seqNum = seqNum,
                kC2s = session.kC2s,
                plaintext = ByteArray(0),
            )
            frame = builtFrame
            val client = buildWifiClient(wifiNetwork, isPing = true)
            val request = Request.Builder()
                .url("http://${session.ip}:${session.port}/v1/ping")
                .header(CLIENT_HEADER, CLIENT_VALUE)
                .post(builtFrame.toRequestBody(BINARY_MEDIA))
                .build()

            client.newCall(request).awaitResponse().use { resp ->
                val body = resp.body.string()
                when (resp.code) {
                    200 -> {
                        val json = JSONObject(body)
                        val mode = json.optString("mode", "copy_only")
                        val maxImageKb = parseMaxImageKb(json)
                        PingResult.Connected(mode, maxImageKb)
                    }
                    401 -> PingResult.SessionExpired
                    403 -> PingResult.Forbidden(parseErrorMessage(body, "Forbidden"))
                    else -> PingResult.Unreachable
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            PingResult.Unreachable
        } finally {
            frame?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    suspend fun sendImage(
        wifiNetwork: Network,
        session: PairedSession,
        seqNum: Long,
        imageFlag: Byte,
        compressedPlaintext: ByteArray,
    ): ImageSendResult = withContext(Dispatchers.IO) {
        var frame: ByteArray? = null
        try {
            Rfc1918Validator.requireRfc1918(session.ip, session.port)
            val builtFrame = FrameCipher.buildEncryptedFrame(
                flags = imageFlag,
                sid = session.sid,
                seqNum = seqNum,
                kC2s = session.kC2s,
                plaintext = compressedPlaintext,
            )
            frame = builtFrame
            val client = buildWifiClient(wifiNetwork, isPing = false)
            val request = Request.Builder()
                .url("http://${session.ip}:${session.port}/v1/image")
                .header(CLIENT_HEADER, CLIENT_VALUE)
                .post(builtFrame.toRequestBody(BINARY_MEDIA))
                .build()

            client.newCall(request).awaitResponse().use { resp ->
                val body = resp.body.string()
                when (resp.code) {
                    200 -> {
                        val json = JSONObject(body)
                        val status = json.optString("status", "copied")
                        val maxImageKb = parseMaxImageKb(json)
                        ImageSendResult.Success(status, maxImageKb)
                    }
                    401 -> ImageSendResult.SessionExpired
                    403, 409, 413, 429, 400 -> ImageSendResult.Rejected(
                        parseErrorMessage(body, "Rejected (${resp.code})")
                    )
                    else -> ImageSendResult.Unreachable
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            ImageSendResult.Unreachable
        } finally {
            frame?.let { Arrays.fill(it, 0.toByte()) }
        }
    }

    private fun parseMaxImageKb(json: JSONObject): Int? {
        if (!json.has("max_image_kb") || json.isNull("max_image_kb")) return null
        return json.optInt("max_image_kb", -1).takeIf { it > 0 }?.coerceIn(50, 2900)
    }

    private fun parseErrorMessage(body: String, fallback: String): String {
        return try {
            val json = JSONObject(body)
            json.optString("error").ifBlank { fallback }
        } catch (_: Exception) {
            fallback
        }
    }
}
