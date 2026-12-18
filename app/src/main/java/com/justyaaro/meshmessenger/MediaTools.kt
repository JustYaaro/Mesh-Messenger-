package com.justyaaro.meshmessenger

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.util.Base64
import java.io.ByteArrayOutputStream
import java.io.File

/**
 * Photo compression, voice recording and voice playback (Phase 3).
 *
 * Photos are downscaled and JPEG-compressed hard before they ever
 * touch the radio: the mesh moves ~220 bytes per BLE advertisement,
 * so a phone photo must become tens of KB, not megabytes. A tiny
 * preview JPEG rides in the first chunk so the receiver sees
 * something while the rest is still arriving.
 *
 * Voice notes are AMR-NB (the narrowband speech codec, ~12 kbit/s):
 * a 20-second note is ~30 KB. Music-quality audio is not the goal;
 * being understood during a shutdown is.
 */
object MediaTools {

    data class CompressedPhoto(
        val jpegB64: String,
        val previewB64: String,
        val byteCount: Int
    )

    /**
     * Reads [uri] via the content resolver (SAF/photo picker — no
     * storage permission), downscales to at most 640px and compresses
     * until the JPEG fits [MediaChunks.MAX_PHOTO_BYTES]. Null when
     * the image cannot be read or cannot be made small enough.
     */
    fun compressPhoto(context: Context, uri: Uri): CompressedPhoto? {
        // Two-pass decode: bounds first, then a sampled decode, so a
        // 50-megapixel photo cannot OOM the app before compression.
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, bounds)
            }
        } catch (e: Exception) {
            return null
        }
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 640) {
            sample *= 2
        }
        val options = BitmapFactory.Options().apply { inSampleSize = sample }
        val original = try {
            context.contentResolver.openInputStream(uri)?.use { input ->
                BitmapFactory.decodeStream(input, null, options)
            }
        } catch (e: Exception) {
            null
        } ?: return null
        return compressBitmap(original)
    }

    fun compressBitmap(original: Bitmap): CompressedPhoto? {
        var maxDimension = 640
        while (maxDimension >= 240) {
            val scaled = scaleDown(original, maxDimension)
            for (quality in listOf(70, 55, 42, 32, 24)) {
                val bytes = jpegBytes(scaled, quality)
                if (bytes.size <= MediaChunks.MAX_PHOTO_BYTES) {
                    val preview = jpegBytes(scaleDown(original, 96), 40)
                    return CompressedPhoto(
                        jpegB64 = Base64.encodeToString(bytes, Base64.NO_WRAP),
                        previewB64 = if (preview.size <= 2_400) {
                            Base64.encodeToString(preview, Base64.NO_WRAP)
                        } else "",
                        byteCount = bytes.size
                    )
                }
            }
            maxDimension = (maxDimension * 3) / 4
        }
        return null
    }

    private fun scaleDown(bitmap: Bitmap, maxDimension: Int): Bitmap {
        val largest = maxOf(bitmap.width, bitmap.height)
        if (largest <= maxDimension) return bitmap
        val ratio = maxDimension.toFloat() / largest.toFloat()
        val width = maxOf(1, (bitmap.width * ratio).toInt())
        val height = maxOf(1, (bitmap.height * ratio).toInt())
        return Bitmap.createScaledBitmap(bitmap, width, height, true)
    }

    private fun jpegBytes(bitmap: Bitmap, quality: Int): ByteArray {
        val out = ByteArrayOutputStream()
        bitmap.compress(Bitmap.CompressFormat.JPEG, quality, out)
        return out.toByteArray()
    }

    fun decodeB64Image(b64: String): Bitmap? = try {
        val bytes = Base64.decode(b64, Base64.NO_WRAP)
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
    } catch (e: Exception) {
        null
    }

    // ------------------------------------------------------------ voice

    /**
     * One voice-note recording session. Lifecycle: [start] -> [stop]
     * returns (base64, durationMs) or null when too short/large;
     * [cancel] discards. Always call stop/cancel exactly once; the
     * recorder and temp file are released either way.
     */
    class VoiceRecorder(private val context: Context) {
        private var recorder: MediaRecorder? = null
        private var file: File? = null
        private var startedAt = 0L

        val isRecording: Boolean get() = recorder != null

        fun elapsedMs(): Long =
            if (startedAt == 0L) 0L
            else System.currentTimeMillis() - startedAt

        /** False when the microphone is unavailable/permission denied. */
        fun start(): Boolean {
            cancel()
            val target = File(
                context.cacheDir, "voice_${System.currentTimeMillis()}.amr"
            )
            val created = if (Build.VERSION.SDK_INT >= 31) {
                MediaRecorder(context)
            } else {
                @Suppress("DEPRECATION")
                MediaRecorder()
            }
            return try {
                created.setAudioSource(MediaRecorder.AudioSource.MIC)
                created.setOutputFormat(MediaRecorder.OutputFormat.AMR_NB)
                created.setAudioEncoder(MediaRecorder.AudioEncoder.AMR_NB)
                created.setAudioSamplingRate(8000)
                created.setAudioEncodingBitRate(12_200)
                // Buffer past the UI cap so the recorder never stops
                // itself before our stop() can collect the audio.
                created.setMaxDuration(MediaChunks.MAX_VOICE_MS.toInt() + 5_000)
                created.setOutputFile(target.absolutePath)
                created.prepare()
                created.start()
                recorder = created
                file = target
                startedAt = System.currentTimeMillis()
                true
            } catch (e: Exception) {
                try {
                    created.release()
                } catch (ignored: Exception) {
                }
                target.delete()
                recorder = null
                file = null
                startedAt = 0L
                false
            }
        }

        /** Stops and returns (base64, durationMs); null if unusable. */
        fun stop(): Pair<String, Long>? {
            val active = recorder ?: return null
            val target = file
            val duration = elapsedMs()
            recorder = null
            file = null
            startedAt = 0L
            try {
                active.stop()
            } catch (e: Exception) {
                // Stopped too quickly: no valid audio was captured.
                releaseQuietly(active)
                target?.delete()
                return null
            }
            releaseQuietly(active)
            val bytes = try {
                target?.readBytes()
            } catch (e: Exception) {
                null
            }
            target?.delete()
            if (bytes == null || bytes.isEmpty() ||
                bytes.size > MediaChunks.MAX_VOICE_BYTES ||
                duration < 500L
            ) return null
            return Base64.encodeToString(bytes, Base64.NO_WRAP) to
                minOf(duration, MediaChunks.MAX_VOICE_MS)
        }

        fun cancel() {
            val active = recorder
            recorder = null
            startedAt = 0L
            if (active != null) {
                try {
                    active.stop()
                } catch (ignored: Exception) {
                }
                releaseQuietly(active)
            }
            file?.delete()
            file = null
        }

        private fun releaseQuietly(active: MediaRecorder) {
            try {
                active.reset()
            } catch (ignored: Exception) {
            }
            try {
                active.release()
            } catch (ignored: Exception) {
            }
        }
    }

    /**
     * Plays one voice note from its base64 form via a cache file.
     * [onDone] runs on completion/error so the UI can reset its
     * play button. Call [stop] when leaving the chat.
     */
    class VoicePlayer(private val context: Context) {
        private var player: MediaPlayer? = null
        private var file: File? = null
        var playingUid: String = ""
            private set

        fun play(uid: String, b64: String, onDone: () -> Unit): Boolean {
            stop()
            val bytes = try {
                Base64.decode(b64, Base64.NO_WRAP)
            } catch (e: Exception) {
                return false
            }
            if (bytes.isEmpty()) return false
            val target = File(context.cacheDir, "voice_play.amr")
            return try {
                target.writeBytes(bytes)
                val created = MediaPlayer()
                created.setDataSource(target.absolutePath)
                created.setOnCompletionListener {
                    stop()
                    onDone()
                }
                created.setOnErrorListener { _, _, _ ->
                    stop()
                    onDone()
                    true
                }
                created.prepare()
                created.start()
                player = created
                file = target
                playingUid = uid
                true
            } catch (e: Exception) {
                stop()
                false
            }
        }

        fun stop() {
            val active = player
            player = null
            playingUid = ""
            if (active != null) {
                try {
                    if (active.isPlaying) active.stop()
                } catch (ignored: Exception) {
                }
                try {
                    active.release()
                } catch (ignored: Exception) {
                }
            }
            file?.delete()
            file = null
        }
    }

    fun formatDuration(durationMs: Long): String {
        val totalSeconds = maxOf(0L, durationMs / 1000L)
        return "%d:%02d".format(totalSeconds / 60, totalSeconds % 60)
    }
}
