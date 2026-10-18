package com.dvaosem.highlights28

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.effect.Crop
import androidx.media3.effect.Presentation
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Presný orez a priblíženie klipu (prekóduje video do H.264, max 1080p). cx, cy = stred výrezu 0..1. */
object VideoEditor {

    fun edit(
        ctx: Context,
        src: Uri,
        startMs: Long,
        endMs: Long,
        zoom: Float,
        cx: Float,
        cy: Float,
        outFile: File,
        onProgress: (Int) -> Unit
    ) {
        var displayH = 0
        val mmr = MediaMetadataRetriever()
        try {
            mmr.setDataSource(ctx, src)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            displayH = if (rot == 90 || rot == 270) w else h
        } catch (_: Exception) {
        } finally {
            mmr.release()
        }

        val latch = CountDownLatch(1)
        var error: Exception? = null
        val main = Handler(Looper.getMainLooper())

        main.post {
            try {
                val clip = MediaItem.ClippingConfiguration.Builder()
                    .setStartPositionMs(startMs)
                    .setEndPositionMs(endMs)
                    .build()
                val mi = MediaItem.Builder().setUri(src).setClippingConfiguration(clip).build()
                val video = ArrayList<Effect>()
                val z = zoom.coerceIn(1f, 4f)
                if (z > 1.001f) {
                    val half = 0.5f / z
                    val x = cx.coerceIn(half, 1f - half)
                    val y = cy.coerceIn(half, 1f - half)
                    // NDC: x doprava, y nahor; cx/cy sú normalizované zhora nadol
                    val left = 2f * (x - half) - 1f
                    val right = 2f * (x + half) - 1f
                    val top = 1f - 2f * (y - half)
                    val bottom = 1f - 2f * (y + half)
                    video.add(Crop(left, right, bottom, top))
                    val h = if (displayH in 1..1080) displayH else 1080
                    video.add(Presentation.createForHeight(h))
                } else if (displayH > 1080) {
                    video.add(Presentation.createForHeight(1080))
                }
                val edited = EditedMediaItem.Builder(mi)
                    .setEffects(Effects(emptyList(), video))
                    .build()

                val transformer = Transformer.Builder(ctx)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            latch.countDown()
                        }

                        override fun onError(
                            composition: Composition,
                            exportResult: ExportResult,
                            exportException: ExportException
                        ) {
                            error = exportException
                            latch.countDown()
                        }
                    })
                    .build()
                transformer.start(edited, outFile.absolutePath)

                val holder = ProgressHolder()
                val poll = object : Runnable {
                    override fun run() {
                        if (latch.count == 0L) return
                        if (transformer.getProgress(holder) != Transformer.PROGRESS_STATE_NOT_STARTED) {
                            onProgress(holder.progress.coerceIn(0, 100))
                        }
                        main.postDelayed(this, 300)
                    }
                }
                main.postDelayed(poll, 300)
            } catch (e: Exception) {
                error = e
                latch.countDown()
            }
        }

        if (!latch.await(2, TimeUnit.HOURS)) throw IllegalStateException("timeout")
        error?.let { throw it }
    }
}
