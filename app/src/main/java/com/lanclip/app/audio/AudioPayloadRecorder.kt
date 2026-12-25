package com.lanclip.app.audio

import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioRecordingConfiguration
import android.media.MediaRecorder
import android.os.Build
import android.os.Process
import android.os.SystemClock
import androidx.core.content.ContextCompat
import com.lanclip.app.crypto.FrameCipher
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.Arrays
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.sqrt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext

const val AUDIO_SAMPLE_RATE_HZ = 16_000
const val AUDIO_MAX_DURATION_MS = 120_000L
const val AUDIO_BYTES_PER_SECOND = AUDIO_SAMPLE_RATE_HZ * 2 // 16-bit mono PCM = 32,000 B/s
const val AUDIO_MAX_PCM_BYTES = AUDIO_BYTES_PER_SECOND * 120 // 3,840,000 bytes
const val BUNDLE_ENVELOPE_VERSION: Byte = 0x01
private const val READ_CHUNK_BYTES = 640 // 20ms @ 16 kHz mono 16-bit PCM
private const val STORAGE_CHUNK_BYTES = 16_384 // fixed-size chunks prevent ByteArrayOutputStream resize leaks
private const val UI_EMIT_INTERVAL_MS = 50L

class AudioPayload(
    val wavBytes: ByteArray,
    val durationMs: Long,
) {
    fun wipe() {
        Arrays.fill(wavBytes, 0.toByte())
    }
}

sealed class AudioRecordOutcome {
    data class Recorded(val payload: AudioPayload, val silencedBySystem: Boolean = false) : AudioRecordOutcome()
    data class Failed(val message: String) : AudioRecordOutcome()
    data object Cancelled : AudioRecordOutcome()
}

/** Ends one recording. Made before the recording starts, so an early stop is never lost. */
class StopToken {
    @Volatile
    var isStopped = false
        private set

    fun stop() {
        isStopped = true
    }
}

interface VoiceRecorder {
    val amplitude: StateFlow<Float>
    val elapsedMs: StateFlow<Long>

    /** Returns [AudioRecordOutcome.Cancelled] if [stop] was used before the microphone opened. */
    suspend fun recordUntilStopped(context: Context, stop: StopToken): AudioRecordOutcome
}

/**
 * Fixed-chunk PCM accumulator that avoids dynamic array doubling copies (such as
 * `ByteArrayOutputStream`) so every single captured audio byte can be explicitly zeroed.
 */
internal class ChunkedPcmBuffer(
    private val maxBytes: Int = AUDIO_MAX_PCM_BYTES,
    private val chunkSize: Int = STORAGE_CHUNK_BYTES,
) {
    private val chunks = ArrayList<ByteArray>()
    private var currentOffset = 0
    var totalBytes: Int = 0
        private set

    fun append(src: ByteArray, count: Int): Int {
        if (count <= 0) return 0
        val remainingCap = maxBytes - totalBytes
        if (remainingCap <= 0) return 0
        var toCopy = count.coerceAtMost(remainingCap)
        var srcOffset = 0
        var copiedTotal = 0

        while (toCopy > 0) {
            if (chunks.isEmpty() || currentOffset == chunkSize) {
                chunks.add(ByteArray(chunkSize))
                currentOffset = 0
            }
            val dst = chunks[chunks.lastIndex]
            val space = chunkSize - currentOffset
            val step = toCopy.coerceAtMost(space)
            System.arraycopy(src, srcOffset, dst, currentOffset, step)
            currentOffset += step
            srcOffset += step
            toCopy -= step
            totalBytes += step
            copiedTotal += step
        }
        return copiedTotal
    }

    /** Copies all stored PCM bytes into a single contiguous array and immediately zeroes all chunks. */
    fun drainIntoContiguousAndWipe(): ByteArray {
        val out = ByteArray(totalBytes)
        var dstPos = 0
        for (i in chunks.indices) {
            val chunk = chunks[i]
            val len = if (i == chunks.lastIndex) currentOffset else chunkSize
            if (len > 0) {
                System.arraycopy(chunk, 0, out, dstPos, len)
                dstPos += len
            }
            Arrays.fill(chunk, 0.toByte())
        }
        chunks.clear()
        currentOffset = 0
        totalBytes = 0
        return out
    }

    fun wipeAll() {
        for (chunk in chunks) {
            Arrays.fill(chunk, 0.toByte())
        }
        chunks.clear()
        currentOffset = 0
        totalBytes = 0
    }
}

object WavEncoder {
    /** Wraps 16-bit mono PCM bytes with a canonical 44-byte RIFF/WAVE header. */
    fun encodePcm16Mono(pcmBytes: ByteArray, sampleRateHz: Int = AUDIO_SAMPLE_RATE_HZ): ByteArray {
        require(pcmBytes.size % 2 == 0) { "PCM16 byte length must be even" }
        val dataLen = pcmBytes.size
        val byteRate = sampleRateHz * 2
        val header = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN).apply {
            put('R'.code.toByte())
            put('I'.code.toByte())
            put('F'.code.toByte())
            put('F'.code.toByte())
            putInt(36 + dataLen)
            put('W'.code.toByte())
            put('A'.code.toByte())
            put('V'.code.toByte())
            put('E'.code.toByte())
            put('f'.code.toByte())
            put('m'.code.toByte())
            put('t'.code.toByte())
            put(' '.code.toByte())
            putInt(16) // PCM fmt chunk size
            putShort(1) // AudioFormat = PCM
            putShort(1) // NumChannels = Mono
            putInt(sampleRateHz)
            putInt(byteRate)
            putShort(2) // BlockAlign
            putShort(16) // BitsPerSample
            put('d'.code.toByte())
            put('a'.code.toByte())
            put('t'.code.toByte())
            put('a'.code.toByte())
            putInt(dataLen)
        }.array()

        val out = ByteArray(44 + dataLen)
        System.arraycopy(header, 0, out, 0, 44)
        System.arraycopy(pcmBytes, 0, out, 44, dataLen)
        return out
    }
}

object MediaBundleEncoder {
    /**
     * Packs image + WAV into the exact big-endian binary envelope expected by Windows `parse_media_envelope`:
     * `[1B version=0x01][1B img_flag][4B img_len BE][img_bytes][4B wav_len BE][wav_bytes]`.
     */
    fun encode(imageFlag: Byte, imageBytes: ByteArray, wavBytes: ByteArray): ByteArray {
        require(imageFlag == FrameCipher.FLAG_JPEG || imageFlag == FrameCipher.FLAG_WEBP) {
            "Unsupported bundle image flag: $imageFlag"
        }
        require(imageBytes.isNotEmpty()) { "Image bytes must not be empty" }
        require(wavBytes.isNotEmpty()) { "Audio bytes must not be empty" }

        val total = 10 + imageBytes.size + wavBytes.size
        val out = ByteArray(total)
        val buf = ByteBuffer.wrap(out).order(ByteOrder.BIG_ENDIAN)
        buf.put(BUNDLE_ENVELOPE_VERSION)
        buf.put(imageFlag)
        buf.putInt(imageBytes.size)
        buf.put(imageBytes)
        buf.putInt(wavBytes.size)
        buf.put(wavBytes)
        return out
    }
}

/**
 * RAM-only 16 kHz mono 16-bit PCM recorder built on Android [AudioRecord].
 * Writes zero files to disk, explicitly wipes all PCM scratch chunks in `finally`,
 * and stops gracefully on cancellation, permission loss, read errors, or OS mic preemption.
 */
class AudioPayloadRecorder : VoiceRecorder {
    private val _amplitude = MutableStateFlow(0f)
    override val amplitude: StateFlow<Float> = _amplitude.asStateFlow()

    private val _elapsedMs = MutableStateFlow(0L)
    override val elapsedMs: StateFlow<Long> = _elapsedMs.asStateFlow()

    @SuppressLint("MissingPermission")
    override suspend fun recordUntilStopped(
        context: Context,
        stop: StopToken,
    ): AudioRecordOutcome = withContext(Dispatchers.IO) {
        if (stop.isStopped) return@withContext AudioRecordOutcome.Cancelled
        if (
            ContextCompat.checkSelfPermission(context, android.Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            return@withContext AudioRecordOutcome.Failed("Microphone permission is required")
        }

        val minBuffer = AudioRecord.getMinBufferSize(
            AUDIO_SAMPLE_RATE_HZ,
            AudioFormat.CHANNEL_IN_MONO,
            AudioFormat.ENCODING_PCM_16BIT,
        )
        if (minBuffer == AudioRecord.ERROR || minBuffer == AudioRecord.ERROR_BAD_VALUE || minBuffer <= 0) {
            return@withContext AudioRecordOutcome.Failed("Audio recorder unavailable on this device")
        }

        _amplitude.value = 0f
        _elapsedMs.value = 0L

        val internalBufSize = maxOf(minBuffer * 2, READ_CHUNK_BYTES * 10)
        val pcmBuffer = ChunkedPcmBuffer(maxBytes = AUDIO_MAX_PCM_BYTES)
        val readScratch = ByteArray(READ_CHUNK_BYTES)
        var recorder: AudioRecord? = null
        val callbackExecutor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            Executors.newSingleThreadExecutor { r ->
                Thread(r, "lanclip-audio-cb").apply { isDaemon = true }
            }
        } else {
            null
        }
        var recordingCallback: AudioManager.AudioRecordingCallback? = null
        val silencedBySystem = AtomicBoolean(false)
        var keepResult = false

        try {
            Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
            recorder = AudioRecord(
                MediaRecorder.AudioSource.MIC,
                AUDIO_SAMPLE_RATE_HZ,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                internalBufSize,
            )
            if (recorder.state != AudioRecord.STATE_INITIALIZED) {
                return@withContext AudioRecordOutcome.Failed("Could not initialize microphone")
            }

            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && callbackExecutor != null) {
                val cb = object : AudioManager.AudioRecordingCallback() {
                    override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
                        val mine = configs.firstOrNull { it.clientAudioSessionId == recorder.audioSessionId }
                        if (mine != null && mine.isClientSilenced) {
                            silencedBySystem.set(true)
                            stop.stop()
                        }
                    }
                }
                recordingCallback = cb
                recorder.registerAudioRecordingCallback(callbackExecutor, cb)
            }

            if (stop.isStopped) return@withContext AudioRecordOutcome.Cancelled
            recorder.startRecording()
            if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                return@withContext AudioRecordOutcome.Failed("Microphone is in use by another app")
            }

            val startElapsed = SystemClock.elapsedRealtime()
            var lastEmitElapsed = 0L

            while (isActive && !stop.isStopped && pcmBuffer.totalBytes < AUDIO_MAX_PCM_BYTES) {
                val read = recorder.read(readScratch, 0, readScratch.size)
                if (read > 0) {
                    val evenCount = read and 1.inv()
                    if (evenCount > 0) {
                        pcmBuffer.append(readScratch, evenCount)
                    }
                    val now = SystemClock.elapsedRealtime()
                    val elapsed = (now - startElapsed).coerceAtLeast(0L)
                    if (elapsed >= AUDIO_MAX_DURATION_MS) {
                        _elapsedMs.value = AUDIO_MAX_DURATION_MS
                        break
                    }
                    if (now - lastEmitElapsed >= UI_EMIT_INTERVAL_MS) {
                        lastEmitElapsed = now
                        _elapsedMs.value = elapsed
                        _amplitude.value = computeNormalizedRms(readScratch, evenCount)
                    }
                } else if (read == 0) {
                    continue
                } else {
                    return@withContext AudioRecordOutcome.Failed("Microphone read interrupted ($read)")
                }
            }

            if (!isActive) {
                return@withContext AudioRecordOutcome.Cancelled
            }

            val totalPcm = pcmBuffer.totalBytes
            if (totalPcm < 4_800) {
                return@withContext if (silencedBySystem.get()) {
                    AudioRecordOutcome.Failed("Microphone paused by another app")
                } else {
                    AudioRecordOutcome.Failed("Recording too short — hold or speak a little longer")
                }
            }

            val durationMs = ((totalPcm.toLong() * 1000L) / AUDIO_BYTES_PER_SECOND.toLong())
                .coerceIn(150L, AUDIO_MAX_DURATION_MS)
            val pcmContiguous = pcmBuffer.drainIntoContiguousAndWipe()
            val wav = try {
                WavEncoder.encodePcm16Mono(pcmContiguous)
            } finally {
                Arrays.fill(pcmContiguous, 0.toByte())
            }
            keepResult = true
            _elapsedMs.value = durationMs
            _amplitude.value = 0f
            AudioRecordOutcome.Recorded(
                payload = AudioPayload(wavBytes = wav, durationMs = durationMs),
                silencedBySystem = silencedBySystem.get(),
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AudioRecordOutcome.Failed("Audio error: ${e.message ?: "Failed"}")
        } finally {
            Arrays.fill(readScratch, 0.toByte())
            if (!keepResult) {
                pcmBuffer.wipeAll()
            }
            _amplitude.value = 0f
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q && recordingCallback != null) {
                runCatching { recorder?.unregisterAudioRecordingCallback(recordingCallback) }
            }
            callbackExecutor?.shutdownNow()
            runCatching {
                if (recorder?.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                    recorder.stop()
                }
            }
            runCatching { recorder?.release() }
        }
    }

    private fun computeNormalizedRms(pcm: ByteArray, evenByteCount: Int): Float {
        if (evenByteCount < 2) return 0f
        var sumSq = 0.0
        val samples = evenByteCount / 2
        var i = 0
        while (i < evenByteCount) {
            val lo = pcm[i].toInt() and 0xFF
            val hi = pcm[i + 1].toInt()
            val sample = ((hi shl 8) or lo).toShort().toDouble()
            sumSq += sample * sample
            i += 2
        }
        val rms = sqrt(sumSq / samples)
        // Map typical voice RMS (~0..8000) onto smooth 0..1 UI bar range.
        return (rms / 6000.0).toFloat().coerceIn(0f, 1f)
    }
}
