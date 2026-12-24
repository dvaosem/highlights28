package com.dvaosem.highlights28

import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Environment
import android.os.Handler
import android.os.Looper
import android.provider.MediaStore
import android.text.SpannableString
import android.text.style.AbsoluteSizeSpan
import android.text.style.ForegroundColorSpan
import android.text.style.StyleSpan
import androidx.media3.common.Effect
import androidx.media3.common.MediaItem
import androidx.media3.common.MimeTypes
import androidx.media3.common.audio.AudioProcessor
import androidx.media3.common.audio.AudioProcessor.AudioFormat
import androidx.media3.common.audio.BaseAudioProcessor
import androidx.media3.common.C
import androidx.media3.effect.OverlayEffect
import androidx.media3.effect.OverlaySettings
import androidx.media3.effect.Presentation
import androidx.media3.effect.TextOverlay
import androidx.media3.transformer.Composition
import androidx.media3.transformer.EditedMediaItem
import androidx.media3.transformer.EditedMediaItemSequence
import androidx.media3.transformer.Effects
import androidx.media3.transformer.ExportException
import androidx.media3.transformer.ExportResult
import androidx.media3.transformer.ProgressHolder
import androidx.media3.transformer.Transformer
import com.google.common.collect.ImmutableList
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/** Zloženie videa z viacerých klipov + hudby na stopách + textov (Media3 Transformer). */
object Composer {

    /** Konštantná hlasitosť + fade in/out nad PCM16. lenMs = dĺžka položky (pre fade out). */
    private class GainFade(
        private val gain: Float,
        private val fiMs: Long,
        private val foMs: Long,
        private val lenMs: Long
    ) : BaseAudioProcessor() {
        private var frames = 0L
        private var rate = 44100
        private var ch = 2

        override fun onConfigure(inputAudioFormat: AudioFormat): AudioFormat {
            if (inputAudioFormat.encoding != C.ENCODING_PCM_16BIT)
                throw AudioProcessor.UnhandledAudioFormatException(inputAudioFormat)
            rate = inputAudioFormat.sampleRate
            ch = inputAudioFormat.channelCount
            return inputAudioFormat
        }

        override fun onFlush() {
            frames = 0L
        }

        override fun queueInput(inputBuffer: ByteBuffer) {
            val n = inputBuffer.remaining()
            if (n == 0) return
            val out = replaceOutputBuffer(n).order(ByteOrder.nativeOrder())
            val inp = inputBuffer.order(ByteOrder.nativeOrder())
            val frameBytes = 2 * ch
            var left = n / frameBytes
            while (left-- > 0) {
                val tMs = frames * 1000L / rate
                var g = gain
                if (fiMs > 0 && tMs < fiMs) g *= tMs.toFloat() / fiMs
                if (foMs > 0 && lenMs - tMs < foMs) g *= ((lenMs - tMs).toFloat() / foMs).coerceIn(0f, 1f)
                for (c in 0 until ch) {
                    val s = (inp.short * g).toInt().coerceIn(-32768, 32767)
                    out.putShort(s.toShort())
                }
                frames++
            }
            out.flip()
        }
    }

    /** Text viditeľný len v danom intervale celkového času (Composition-level effect). */
    private class TimedText(
        private val text: String,
        private val startUs: Long,
        private val endUs: Long,
        private val posY: Float,
        private val sizePx: Int
    ) : TextOverlay() {
        override fun getText(presentationTimeUs: Long): SpannableString {
            val visible = presentationTimeUs in startUs until endUs
            val s = SpannableString(if (visible) text else " ")
            if (visible) {
                s.setSpan(ForegroundColorSpan(Color.WHITE), 0, s.length, 0)
                s.setSpan(AbsoluteSizeSpan(sizePx), 0, s.length, 0)
                s.setSpan(StyleSpan(android.graphics.Typeface.BOLD), 0, s.length, 0)
            } else {
                s.setSpan(ForegroundColorSpan(Color.TRANSPARENT), 0, s.length, 0)
                s.setSpan(AbsoluteSizeSpan(2), 0, s.length, 0)
            }
            return s
        }

        override fun getOverlaySettings(presentationTimeUs: Long): OverlaySettings =
            OverlaySettings.Builder()
                .setBackgroundFrameAnchor(0f, posY)
                .setOverlayFrameAnchor(0f, if (posY > 0.1f) 1f else if (posY < -0.1f) -1f else 0f)
                .build()
    }

    private fun silentWav(file: File, ms: Long) {
        val rate = 44100
        val bytes = (rate * ms / 1000L) * 2L
        FileOutputStream(file).use { o ->
            val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()); h.putInt((36 + bytes).toInt()); h.put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()); h.putInt(16); h.putShort(1); h.putShort(1)
            h.putInt(rate); h.putInt(rate * 2); h.putShort(2); h.putShort(16)
            h.put("data".toByteArray()); h.putInt(bytes.toInt())
            o.write(h.array())
            val z = ByteArray(65536)
            var left = bytes
            while (left > 0) {
                val k = minOf(left, z.size.toLong()).toInt()
                o.write(z, 0, k)
                left -= k
            }
        }
    }

    private fun dims(ctx: Context, src: Uri): Pair<Int, Int> {
        val mmr = MediaMetadataRetriever()
        return try {
            mmr.setDataSource(ctx, src)
            val w = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: 0
            val h = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: 0
            val rot = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)?.toIntOrNull() ?: 0
            if (rot == 90 || rot == 270) h to w else w to h
        } catch (_: Exception) {
            0 to 0
        } finally {
            mmr.release()
        }
    }

    fun compose(ctx: Context, json: String, name: String, sub: String, onProgress: (Int) -> Unit): Uri {
        val o = JSONObject(json)
        val ov = o.optDouble("ov", 1.0).toFloat()
        val vArr = o.getJSONArray("video")
        val mArr = o.optJSONArray("music")
        val tArr = o.optJSONArray("texts")
        require(vArr.length() > 0) { "no video" }

        // jednotné rozlíšenie podľa prvého klipu (max 1080p)
        val (w0, h0) = dims(ctx, Uri.parse(vArr.getJSONObject(0).getString("uri")))
        var W = if (w0 > 0) w0 else 1280
        var H = if (h0 > 0) h0 else 720
        if (H > 1080) { W = W * 1080 / H; H = 1080 }
        W -= W % 2; H -= H % 2

        var totalMs = 0L
        val temp = ArrayList<File>()
        val outFile = File(ctx.cacheDir, "compose_${System.currentTimeMillis()}.mp4")
        val latch = CountDownLatch(1)
        var error: Exception? = null
        val main = Handler(Looper.getMainLooper())

        main.post {
            try {
                val vItems = ArrayList<EditedMediaItem>()
                for (i in 0 until vArr.length()) {
                    val c = vArr.getJSONObject(i)
                    val s = c.getLong("startMs")
                    val e = c.getLong("endMs")
                    totalMs += (e - s)
                    val clip = MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(s).setEndPositionMs(e).build()
                    val mi = MediaItem.Builder().setUri(Uri.parse(c.getString("uri")))
                        .setClippingConfiguration(clip).build()
                    val vol = (c.optDouble("vol", 1.0).toFloat() * ov).coerceIn(0f, 2f)
                    val audio = ArrayList<AudioProcessor>()
                    if (kotlin.math.abs(vol - 1f) > 0.01f) audio.add(GainFade(vol, 0, 0, e - s))
                    val video = ArrayList<Effect>()
                    video.add(Presentation.createForWidthAndHeight(W, H, Presentation.LAYOUT_SCALE_TO_FIT))
                    vItems.add(EditedMediaItem.Builder(mi).setEffects(Effects(audio, video)).build())
                }
                val sequences = ArrayList<EditedMediaItemSequence>()
                sequences.add(EditedMediaItemSequence(vItems))

                // hudba: každá stopa = (ticho do posunu) + výstrižok
                if (mArr != null) for (j in 0 until mArr.length()) {
                    val m = mArr.getJSONObject(j)
                    val off = m.getLong("offMs")
                    val s = m.getLong("startMs")
                    val e = minOf(m.getLong("endMs"), s + (totalMs - off)).coerceAtLeast(s + 100)
                    val items = ArrayList<EditedMediaItem>()
                    if (off > 50) {
                        val wav = File(ctx.cacheDir, "silence_${System.currentTimeMillis()}_$j.wav")
                        silentWav(wav, off)
                        temp.add(wav)
                        items.add(
                            EditedMediaItem.Builder(MediaItem.fromUri(Uri.fromFile(wav)))
                                .setRemoveVideo(true).build()
                        )
                    }
                    val clip = MediaItem.ClippingConfiguration.Builder()
                        .setStartPositionMs(s).setEndPositionMs(e).build()
                    val mi = MediaItem.Builder().setUri(Uri.parse(m.getString("uri")))
                        .setClippingConfiguration(clip).build()
                    val gf = GainFade(
                        m.optDouble("vol", 0.8).toFloat().coerceIn(0f, 2f),
                        m.optLong("fiMs", 0), m.optLong("foMs", 0), e - s
                    )
                    items.add(
                        EditedMediaItem.Builder(mi).setRemoveVideo(true)
                            .setEffects(Effects(listOf<AudioProcessor>(gf), emptyList<Effect>())).build()
                    )
                    sequences.add(EditedMediaItemSequence(items))
                }

                // texty: efekt na úrovni celej kompozície (čas od začiatku výsledku)
                val overlays = ArrayList<TextOverlay>()
                if (tArr != null) for (k in 0 until tArr.length()) {
                    val t = tArr.getJSONObject(k)
                    val px = (t.optInt("size", 56) * W / 1280f).toInt().coerceAtLeast(14)
                    val posY = when (t.optString("pos", "bottom")) { "top" -> 0.88f; "center" -> 0f; else -> -0.88f }
                    val st = t.getLong("tMs") * 1000L
                    overlays.add(TimedText(t.getString("text"), st, st + t.getLong("dMs") * 1000L, posY, px))
                }
                val compB = Composition.Builder(sequences)
                if (overlays.isNotEmpty()) {
                    compB.setEffects(
                        Effects(emptyList<AudioProcessor>(), listOf<Effect>(OverlayEffect(ImmutableList.copyOf(overlays))))
                    )
                }
                val composition = compB.build()

                val transformer = Transformer.Builder(ctx)
                    .setVideoMimeType(MimeTypes.VIDEO_H264)
                    .setAudioMimeType(MimeTypes.AUDIO_AAC)
                    .addListener(object : Transformer.Listener {
                        override fun onCompleted(composition: Composition, exportResult: ExportResult) {
                            latch.countDown()
                        }

                        override fun onError(
                            composition: Composition, exportResult: ExportResult, exportException: ExportException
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
                            onProgress(holder.progress.coerceIn(0, 99))
                        }
                        main.postDelayed(this, 400)
                    }
                }
                main.postDelayed(poll, 400)
            } catch (e: Exception) {
                error = e
                latch.countDown()
            }
        }

        try {
            if (!latch.await(3, TimeUnit.HOURS)) throw IllegalStateException("timeout")
            error?.let { throw it }
            return saveToMovies(ctx, outFile, name, sub)
        } finally {
            temp.forEach { try { it.delete() } catch (_: Exception) {} }
            try { outFile.delete() } catch (_: Exception) {}
        }
    }

    private fun saveToMovies(ctx: Context, f: File, name: String, sub: String): Uri {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/" + Clipper.FOLDER + (if (sub.isNotBlank()) "/$sub" else "")
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("cannot create output")
        var ok = false
        try {
            resolver.openOutputStream(uri)!!.use { out -> f.inputStream().use { it.copyTo(out) } }
            ok = true
        } finally {
            if (ok) resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
            else try { resolver.delete(uri, null, null) } catch (_: Exception) {}
        }
        return uri
    }
}
