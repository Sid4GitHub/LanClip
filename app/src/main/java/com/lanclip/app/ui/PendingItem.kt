package com.lanclip.app.ui

import android.graphics.Bitmap
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.lanclip.app.audio.AudioPayload
import com.lanclip.app.camera.BrushStroke
import com.lanclip.app.camera.CropEditSnapshot
import com.lanclip.app.camera.NormalizedCropRect
import com.lanclip.app.network.DeliveryId
import com.lanclip.app.network.ImageSendResult

enum class CropSource {
    CAMERA,
    GALLERY_SHARE,
    AUDIO_ONLY,
}

/**
 * Edits to the open item. Held by the view model so they outlive the activity. Never put this in
 * saved state: it describes private content.
 */
@Stable
class CropEditorState {
    var cropRect by mutableStateOf(NormalizedCropRect.FULL)
    var rotationDegrees by mutableIntStateOf(0)
    var strokes by mutableStateOf<List<BrushStroke>>(emptyList())
    var undoStack by mutableStateOf<List<CropEditSnapshot>>(emptyList())

    fun snapshot(): CropEditSnapshot = CropEditSnapshot(cropRect, rotationDegrees, strokes)
}

/** How far an item got on its way to the PC. */
sealed class ItemDelivery {
    /** Waiting for an earlier photo to finish. */
    data object Queued : ItemDelivery()
    data object Sending : ItemDelivery()
    data object OnPc : ItemDelivery()

    /** Sent, but no answer arrived. It may be on the PC. */
    data object Unconfirmed : ItemDelivery()
    data class Failed(val message: String) : ItemDelivery()
}

/**
 * Remembers the delivery ID of the last attempt. The PC answers a known ID with its first result, so
 * the ID is only good for another try if that try could still be the first one to arrive.
 */
class DeliveryIds {
    private var id: ByteArray? = null
    private var content: Any? = null

    /** The previous ID if nobody knows how that attempt ended and [content] is the same. */
    fun idFor(content: Any?): ByteArray {
        val previous = id
        if (previous != null && this.content == content) return previous
        return DeliveryId.random().also {
            id = it
            this.content = content
        }
    }

    /**
     * A definite answer uses the ID up. An unsealed error is not one: the PC sends those before it
     * looks at the ID, so an earlier attempt may still have arrived.
     */
    fun settle(result: ImageSendResult?) {
        val isUndecided = result == ImageSendResult.Unreachable ||
            result == ImageSendResult.Unconfirmed ||
            result is ImageSendResult.HostError
        if (!isUndecided) {
            id = null
            content = null
        }
    }
}

/** What a delivery ID was issued for. Notes are compared by identity. */
internal data class ItemContent(val edits: CropEditSnapshot, val voiceNote: AudioPayload?)

/** The photo or voice note under review, with everything that belongs to it. RAM only. */
@Stable
class PendingCropState(
    val id: Long,
    val bitmap: Bitmap?,
    val source: CropSource,
) {
    val editor = CropEditorState()
    val deliveryIds = DeliveryIds()

    var voiceNote: AudioPayload? by mutableStateOf(null)
        private set

    /** Null until the first send. */
    var delivery: ItemDelivery? by mutableStateOf(null)

    /** The last send did not succeed, so the user has something to lose. */
    val needsRetry: Boolean
        get() = delivery is ItemDelivery.Failed || delivery == ItemDelivery.Unconfirmed

    fun attachVoiceNote(note: AudioPayload) {
        wipeVoiceNote()
        voiceNote = note
    }

    fun wipeVoiceNote() {
        voiceNote?.wipe()
        voiceNote = null
    }
}
