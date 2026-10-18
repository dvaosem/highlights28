package com.dvaosem.highlights28

import android.content.ContentValues
import android.content.Context
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMetadataRetriever
import android.media.MediaMuxer
import android.net.Uri
import android.os.Environment
import android.os.ParcelFileDescriptor
import android.provider.MediaStore
import java.nio.ByteBuffer

/**
 * Bezstratový strih (bez prekódovania) cez MediaExtractor + MediaMuxer.
 * Začiatok klipu sa zarovná na predchádzajúci keyframe, takže klip môže
 * začať o 0–2 s skôr, než bolo zadané (nikdy neskôr).
 */
object Clipper {
    const val FOLDER = "Highlights28"
    private const val BUF_SIZE = 4 * 1024 * 1024

    /** Bezpečný názov súboru/priečinka. */
    fun safe(raw: String): String =
        raw.replace(Regex("[^\\p{L}\\p{N}_-]+"), "_").trim('_').take(80).ifEmpty { "klip" }

    /** Uloží hotový súbor do Movies/Highlights28/<sub>/<name>.mp4 a vráti jeho URI. */
    fun saveToMediaStore(ctx: Context, file: java.io.File, name: String, sub: String): Uri {
        val resolver = ctx.contentResolver
        val values = ContentValues().apply {
            put(MediaStore.Video.Media.DISPLAY_NAME, "$name.mp4")
            put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
            put(
                MediaStore.Video.Media.RELATIVE_PATH,
                Environment.DIRECTORY_MOVIES + "/" + FOLDER + (if (sub.isNotBlank()) "/$sub" else "")
            )
            put(MediaStore.Video.Media.IS_PENDING, 1)
        }
        val uri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("cannot create output")
        try {
            resolver.openOutputStream(uri)!!.use { o -> file.inputStream().use { it.copyTo(o) } }
            resolver.update(uri, ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }, null, null)
        } catch (e: Exception) {
            try { resolver.delete(uri, null, null) } catch (_: Exception) {}
            throw e
        }
        return uri
    }

    fun cut(
        ctx: Context,
        src: Uri,
        startMs: Long,
        endMs: Long,
        outName: String,
        sub: String = "",
        onProgress: (Int) -> Unit
    ) = cutMany(ctx, src, listOf(startMs to endMs), outName, sub, onProgress)

    /** Vystrihne viac úsekov a zlepí ich (v poradí) do jedného mp4. */
    fun cutMany(
        ctx: Context,
        src: Uri,
        ranges: List<Pair<Long, Long>>,
        outName: String,
        sub: String = "",
        onProgress: (Int) -> Unit
    ): Uri {
        require(ranges.isNotEmpty()) { "no ranges" }

        val resolver = ctx.contentResolver
        val extractor = MediaExtractor()
        var pfd: ParcelFileDescriptor? = null
        var outUri: Uri? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var ok = false

        try {
            extractor.setDataSource(ctx, src, null)

            // orientácia (video natočené na výšku)
            var rotation = 0
            val mmr = MediaMetadataRetriever()
            try {
                mmr.setDataSource(ctx, src)
                rotation = mmr.extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_ROTATION)
                    ?.toIntOrNull() ?: 0
            } catch (_: Exception) {
            } finally {
                mmr.release()
            }

            // prvá video a prvá audio stopa
            var videoIdx = -1
            var audioIdx = -1
            for (i in 0 until extractor.trackCount) {
                val mime = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (videoIdx < 0 && mime.startsWith("video/")) videoIdx = i
                else if (audioIdx < 0 && mime.startsWith("audio/")) audioIdx = i
            }
            if (videoIdx < 0) throw IllegalStateException("no video track")

            // výstup do Movies/Highlights28
            val values = ContentValues().apply {
                put(MediaStore.Video.Media.DISPLAY_NAME, "$outName.mp4")
                put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                put(
                    MediaStore.Video.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MOVIES + "/" + FOLDER + (if (sub.isNotBlank()) "/$sub" else "")
                )
                put(MediaStore.Video.Media.IS_PENDING, 1)
            }
            outUri = resolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("cannot create output")
            pfd = resolver.openFileDescriptor(outUri, "w")
                ?: throw IllegalStateException("cannot open output")

            muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
            if (rotation != 0) muxer.setOrientationHint(rotation)

            val trackMap = HashMap<Int, Int>()
            extractor.selectTrack(videoIdx)
            trackMap[videoIdx] = muxer.addTrack(extractor.getTrackFormat(videoIdx))
            if (audioIdx >= 0) {
                extractor.selectTrack(audioIdx)
                trackMap[audioIdx] = muxer.addTrack(extractor.getTrackFormat(audioIdx))
            }
            muxer.start()
            muxerStarted = true

            val buf = ByteBuffer.allocate(BUF_SIZE)
            val info = MediaCodec.BufferInfo()
            var offsetUs = 0L
            var anyWritten = false
            var lastPct = -1

            for ((ri, r) in ranges.withIndex()) {
                val startUs = r.first * 1000L
                val endUs = r.second * 1000L
                if (endUs <= startUs) continue

                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var baseUs = -1L
                var maxPts = 0L

                while (true) {
                    val track = extractor.sampleTrackIndex
                    val time = extractor.sampleTime
                    if (track < 0 || time < 0) break
                    if (time > endUs) break

                    // počiatok osi = prvý video sample po seeku
                    if (baseUs < 0) {
                        if (track != videoIdx) {
                            // audio pred prvým video keyframe-om zahodíme
                            if (!extractor.advance()) break
                            continue
                        }
                        baseUs = time
                    }

                    buf.clear()
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) break

                    val pts = time - baseUs
                    if (pts >= 0) {
                        info.set(
                            0,
                            size,
                            pts + offsetUs,
                            if (extractor.sampleFlags and MediaExtractor.SAMPLE_FLAG_SYNC != 0)
                                MediaCodec.BUFFER_FLAG_KEY_FRAME else 0
                        )
                        muxer.writeSampleData(trackMap.getValue(track), buf, info)
                        if (pts > maxPts) maxPts = pts
                    }

                    val seg = (((time - startUs) * 100L) / (endUs - startUs)).toInt().coerceIn(0, 100)
                    val pct = (ri * 100 + seg) / ranges.size
                    if (pct != lastPct) {
                        lastPct = pct
                        onProgress(pct)
                    }
                    if (!extractor.advance()) break
                }

                if (baseUs < 0) continue // úsek bez dát preskočíme
                anyWritten = true
                offsetUs += maxPts + 33_333L // ďalší úsek nadväzuje o ~1 snímku neskôr
            }

            if (!anyWritten) throw IllegalStateException("no samples in range")

            muxer.stop()
            muxerStarted = false
            ok = true
        } finally {
            try {
                if (muxerStarted) muxer?.stop()
            } catch (_: Exception) {
            }
            try {
                muxer?.release()
            } catch (_: Exception) {
            }
            try {
                extractor.release()
            } catch (_: Exception) {
            }
            try {
                pfd?.close()
            } catch (_: Exception) {
            }
            if (outUri != null) {
                if (ok) {
                    val done = ContentValues().apply { put(MediaStore.Video.Media.IS_PENDING, 0) }
                    resolver.update(outUri, done, null, null)
                } else {
                    try {
                        resolver.delete(outUri, null, null)
                    } catch (_: Exception) {
                    }
                }
            }
        }
        return outUri!!
    }
}
