package com.dvaosem.highlights28

import android.content.Context
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Handler
import android.os.Looper
import androidx.media3.common.C
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.effect.Presentation
import androidx.media3.effect.RgbMatrix
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

private const val FADE_US = 350_000L

/** 0..1: nábeh na začiatku a dobeh na konci klipu (cez čiernu). */
private fun fadeGain(t: Long, dur: Long): Float {
    val fin = (t.toFloat() / FADE_US).coerceIn(0f, 1f)
    val fout = ((dur - t).toFloat() / FADE_US).coerceIn(0f, 1f)
    return minOf(fin, fout)
}

/** Stmievanie obrazu. Čas berie relatívne k prvému snímku klipu, takže nezáleží na offsetoch v kompozícii. */
private class FadeRgb(private val durationUs: Long) : RgbMatrix {
    private var base = -1L
    override fun getMatrix(presentationTimeUs: Long, useHdr: Boolean): FloatArray {
        if (base < 0) base = presentationTimeUs
        val t = (presentationTimeUs - base).coerceIn(0L, durationUs)
        val f = fadeGain(t, durationUs)
        return floatArrayOf(
            f, 0f, 0f, 0f,
            0f, f, 0f, 0f,
            0f, 0f, f, 0f,
            0f, 0f, 0f, 1f
        )
    }
}

/** Stlmenie zvuku zhodné s obrazom. */
private class FadeAudio(private val durationUs: Long) : BaseAudioProcessor() {
    private var frames = 0L
    private var rate = 44100
    private var channels = 2

    override fun onConfigure(inputAudioFormat: AudioProcessor.AudioFormat): AudioProcessor.AudioFormat {
        if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT) {
            throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
        }
        rate = inputAudioFormat.sampleRate
        channels = inputAudioFormat.channelCount
        return inputAudioFormat
    }

    override fun onFlush() {
        frames = 0L
    }

    override fun queueInput(inputBuffer: ByteBuffer) {
        inputBuffer.order(ByteOrder.nativeOrder())
        val out = replaceOutputBuffer(inputBuffer.remaining())
        while (inputBuffer.remaining() >= 2 * channels) {
            val t = frames * 1_000_000L / rate
            val g = fadeGain(t, durationUs)
            repeat(channels) { out.putShort((inputBuffer.short * g).toInt().toShort()) }
            frames++
        }
        out.flip()
    }
}

/** Spojí úseky do jedného mp4 s krátkym prechodom (fade cez čiernu) medzi nimi. Prekóduje video (H.264, max 1080p). */
object FadeExporter {

    fun export(
        ctx: Context,
        src: Uri,
        ranges: List<Pair<Long, Long>>,
        outFile: File,
        onProgress: (Int) -> Unit
    ) {
        // zobrazená výška (po rotácii) — video nad 1080p zmenšíme, inak by H.264 enkodér často zlyhal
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
                val items = ranges.filter { it.second > it.first }.map { (s, e) ->
                    val durUs = (e - s) * 1000L
                    val clip = MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(s)
                        .setEndPositionMs(e)
                        .build()
                    val mi = MediaItem.Builder().setUri(src).setClippingConfiguration(clip).build()
                    val video = ArrayList<Effect>()
                    if (displayH > 1080) video.add(Presentation.createForHeight(1080))
                    video.add(FadeRgb(durUs))
                    EditedMediaItem.Builder(mi)
                        .setEffects(Effects(listOf<AudioProcessor>(FadeAudio(durUs)), video))
                        .build()
                }
                val composition = Composition.Builder(EditedMediaItemSequence(items)).build()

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
                transformer.start(composition, outFile.absolutePath)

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

        if (!latch.await(3, TimeUnit.HOURS)) throw IllegalStateException("timeout")
        error?.let { throw it }
    }
}
