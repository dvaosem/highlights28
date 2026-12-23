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

    /** Zistí, či zdroj obsahuje len zvukovú stopu (hudba). */
    fun isAudioOnly(ctx: Context, src: Uri): Boolean {
        val ex = MediaExtractor()
        return try {
            ex.setDataSource(ctx, src, null)
            var v = false
            var a = false
            for (i in 0 until ex.trackCount) {
                val m = ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("video/")) v = true else if (m.startsWith("audio/")) a = true
            }
            a && !v
        } catch (_: Exception) {
            false
        } finally {
            try { ex.release() } catch (_: Exception) {}
        }
    }

    /**
     * Bezstratový strih hudby. mp3 sa zlepuje po snímkoch (raw), aac/m4a ide cez MediaMuxer.
     * Výstup: Music/Highlights28/<sub>/<name>.mp3|m4a
     */
    private fun cutAudio(
        ctx: Context, src: Uri, ranges: List<Pair<Long, Long>>, outName: String, sub: String,
        onProgress: (Int) -> Unit
    ): Uri {
        val resolver = ctx.contentResolver
        val extractor = MediaExtractor()
        var outUri: Uri? = null
        var pfd: ParcelFileDescriptor? = null
        var muxer: MediaMuxer? = null
        var muxerStarted = false
        var ok = false
        try {
            extractor.setDataSource(ctx, src, null)
            var idx = -1
            for (i in 0 until extractor.trackCount) {
                val m = extractor.getTrackFormat(i).getString(MediaFormat.KEY_MIME) ?: continue
                if (m.startsWith("audio/")) { idx = i; break }
            }
            if (idx < 0) throw IllegalStateException("no audio track")
            val fmt = extractor.getTrackFormat(idx)
            val mime = fmt.getString(MediaFormat.KEY_MIME) ?: ""
            val isMp3 = mime == "audio/mpeg"
            val isAac = mime == "audio/mp4a-latm"
            if (!isMp3 && !isAac) throw IllegalStateException("unsupported audio format ($mime) - use mp3 or m4a")
            extractor.selectTrack(idx)

            val ext = if (isMp3) "mp3" else "m4a"
            val values = ContentValues().apply {
                put(MediaStore.Audio.Media.DISPLAY_NAME, "$outName.$ext")
                put(MediaStore.Audio.Media.MIME_TYPE, if (isMp3) "audio/mpeg" else "audio/mp4")
                put(
                    MediaStore.Audio.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_MUSIC + "/" + FOLDER + (if (sub.isNotBlank()) "/$sub" else "")
                )
                put(MediaStore.Audio.Media.IS_PENDING, 1)
            }
            outUri = resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
                ?: throw IllegalStateException("cannot create output")
            pfd = resolver.openFileDescriptor(outUri, "w")
                ?: throw IllegalStateException("cannot open output")

            var raw: java.io.OutputStream? = null
            var track = 0
            if (isMp3) {
                raw = java.io.FileOutputStream(pfd.fileDescriptor)
            } else {
                muxer = MediaMuxer(pfd.fileDescriptor, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
                track = muxer.addTrack(fmt)
                muxer.start()
                muxerStarted = true
            }

            val buf = ByteBuffer.allocate(BUF_SIZE)
            val info = MediaCodec.BufferInfo()
            var offsetUs = 0L
            var wrote = false
            var lastPct = -1
            for ((ri, r) in ranges.withIndex()) {
                val startUs = r.first * 1000L
                val endUs = r.second * 1000L
                if (endUs <= startUs) continue
                extractor.seekTo(startUs, MediaExtractor.SEEK_TO_PREVIOUS_SYNC)
                var baseUs = -1L
                var maxPts = 0L
                while (true) {
                    val time = extractor.sampleTime
                    if (extractor.sampleTrackIndex < 0 || time < 0 || time > endUs) break
                    if (time < startUs) { if (!extractor.advance()) break; continue }
                    buf.clear()
                    val size = extractor.readSampleData(buf, 0)
                    if (size < 0) break
                    if (baseUs < 0) baseUs = time
                    val pts = time - baseUs
                    if (raw != null) {
                        raw.write(buf.array(), buf.arrayOffset(), size)
                    } else {
                        info.set(0, size, pts + offsetUs, MediaCodec.BUFFER_FLAG_KEY_FRAME)
                        muxer!!.writeSampleData(track, buf, info)
                    }
                    if (pts > maxPts) maxPts = pts
                    val seg = (((time - startUs) * 100L) / (endUs - startUs)).toInt().coerceIn(0, 100)
                    val pct = (ri * 100 + seg) / ranges.size
                    if (pct != lastPct) { lastPct = pct; onProgress(pct) }
                    if (!extractor.advance()) break
                }
                if (baseUs < 0) continue
                wrote = true
                offsetUs += maxPts + 26_000L
            }
            if (!wrote) throw IllegalStateException("no samples in range")
            raw?.flush()
            if (muxerStarted) { muxer!!.stop(); muxerStarted = false }
            ok = true
        } finally {
            try { if (muxerStarted) muxer?.stop() } catch (_: Exception) {}
            try { muxer?.release() } catch (_: Exception) {}
            try { extractor.release() } catch (_: Exception) {}
            try { pfd?.close() } catch (_: Exception) {}
            if (outUri != null) {
                if (ok) resolver.update(outUri, ContentValues().apply { put(MediaStore.Audio.Media.IS_PENDING, 0) }, null, null)
                else try { resolver.delete(outUri, null, null) } catch (_: Exception) {}
            }
        }
        return outUri!!
    }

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
        if (isAudioOnly(ctx, src)) return cutAudio(ctx, src, ranges, outName, sub, onProgress)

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
