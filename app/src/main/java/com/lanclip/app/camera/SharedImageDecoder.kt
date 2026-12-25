package com.lanclip.app.camera

import android.content.ContentResolver
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Decodes a shared content:// image URI strictly in RAM with EXIF orientation normalization
 * and bounded edge scaling (no temporary files created on disk).
 */
object SharedImageDecoder {
    suspend fun decodeUriToUprightBitmap(
        context: Context,
        uri: Uri,
        maxEdgePx: Int = ImagePayloadEncoder.ORIGINAL_MAX_EDGE_PX,
    ): Bitmap = withContext(Dispatchers.IO) {
        require(uri.scheme == ContentResolver.SCHEME_CONTENT) {
            "Unsupported image URI scheme"
        }
        val resolver = context.contentResolver

        val orientation = resolver.openInputStream(uri)?.use { exifStream ->
            runCatching {
                ExifInterface(exifStream).getAttributeInt(
                    ExifInterface.TAG_ORIENTATION,
                    ExifInterface.ORIENTATION_NORMAL,
                )
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
        } ?: ExifInterface.ORIENTATION_NORMAL

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        val boundsStream = resolver.openInputStream(uri) ?: error("Could not read shared image")
        boundsStream.use { stream ->
            // Note: decodeStream intentionally returns null when inJustDecodeBounds = true.
            BitmapFactory.decodeStream(stream, null, bounds)
        }

        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) {
            error("Shared file is not a valid image")
        }

        val sampleSize = ImagePayloadEncoder.computeInSampleSize(
            bounds.outWidth,
            bounds.outHeight,
            maxEdgePx,
        )
        // Rotation briefly needs a second bitmap, so it is inside the retry too.
        ImagePayloadEncoder.retrySmallerOnOutOfMemory(sampleSize) { sample ->
            val decodeOpts = BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.ARGB_8888
            }
            val pixelStream = resolver.openInputStream(uri) ?: error("Failed to reopen shared image")
            val decoded = pixelStream.use { stream ->
                BitmapFactory.decodeStream(stream, null, decodeOpts)
            } ?: error("Failed to decode shared image")
            var current = decoded
            try {
                current = ImagePayloadEncoder.applyExifOrientation(decoded, orientation)
                val scaled = ImagePayloadEncoder.scaleBitmapToMaxEdge(current, maxEdgePx)
                if (scaled !== current && !current.isRecycled) {
                    current.recycle()
                }
                scaled
            } catch (oom: OutOfMemoryError) {
                if (!current.isRecycled) current.recycle()
                throw oom
            }
        }
    }
}
