package com.lanclip.app.camera

import android.content.Context
import android.graphics.Bitmap
import androidx.core.net.toUri
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/** Bitmap work, behind an interface because unit tests have no real bitmaps. */
interface PhotoPipeline {
    /** Leaves [frame] intact, so it can be sent again if this attempt fails. */
    suspend fun encodeFrame(frame: CapturedRawFrame, maxImageKb: Int?): ImagePayload
    suspend fun encode(bitmap: Bitmap, maxImageKb: Int?, edits: CropEditSnapshot): ImagePayload
    suspend fun decodeShared(context: Context, uri: String, maxEdgePx: Int): Bitmap
}

object AndroidPhotoPipeline : PhotoPipeline {
    override suspend fun encodeFrame(frame: CapturedRawFrame, maxImageKb: Int?): ImagePayload =
        withContext(Dispatchers.Default) {
            // Encoding wipes its input early to save memory, so give it a copy.
            CameraXImagePayloadProvider.encodeRawFrame(frame.copy(), maxImageKb)
        }

    override suspend fun encode(bitmap: Bitmap, maxImageKb: Int?, edits: CropEditSnapshot): ImagePayload =
        withContext(Dispatchers.Default) {
            ImagePayloadEncoder.encodeBitmap(
                source = bitmap,
                maxImageKb = maxImageKb,
                cropRect = edits.cropRect,
                rotationDegrees = edits.rotationDegrees,
                strokes = edits.strokes,
            )
        }

    override suspend fun decodeShared(context: Context, uri: String, maxEdgePx: Int): Bitmap =
        SharedImageDecoder.decodeUriToUprightBitmap(context, uri.toUri(), maxEdgePx)
}
