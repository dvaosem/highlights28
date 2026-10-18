package com.dvaosem.highlights28

import android.content.Context
import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sqrt

/**
 * Hľadá zaujímavé momenty zo zvuku (lokálne, bez uploadu): hvizd rozhodcu (úzke tonálne pásmo
 * 2–4,8 kHz) a hlasné úseky (krik, oslava). Vráti JSON [{t, score, kind}] zoradené podľa času.
 */
object AudioAnalyzer {
    private const val FRAME = 512
    private const val BIN_SEC = 0.5

    fun analyze(ctx: Context, uri: Uri, onProgress: (Int) -> Unit): String {
        val ex = MediaExtractor()
        var codec: MediaCodec? = null
        try {
            ex.setDataSource(ctx, uri, null)
            var idx = -1
            for (i in 0 until ex.trackCount) {
                if (ex.getTrackFormat(i).getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true) {
                    idx = i; break
                }
            }
            if (idx < 0) throw IllegalStateException("no audio track")
            ex.selectTrack(idx)
            val fmt = ex.getTrackFormat(idx)
            val durUs = if (fmt.containsKey(MediaFormat.KEY_DURATION)) fmt.getLong(MediaFormat.KEY_DURATION) else 0L
            codec = MediaCodec.createDecoderByType(fmt.getString(MediaFormat.KEY_MIME)!!)
            codec.configure(fmt, null, null, 0)
            codec.start()

            var sr = fmt.getInteger(MediaFormat.KEY_SAMPLE_RATE)
            var ch = fmt.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
            var float = false

            val maxBins = ((if (durUs > 0) durUs / 1_000_000.0 else 4 * 3600.0) / BIN_SEC).toInt() + 20
            val binRms = DoubleArray(maxBins)
            val binCnt = IntArray(maxBins)
            val binRatio = DoubleArray(maxBins)
            val binRatioRms = DoubleArray(maxBins)

            // Goertzel koeficienty (2000–4800 Hz po 50 Hz) pre decimovaný signál
            var dec = maxOf(1, Math.round(sr / 16000.0).toInt())
            var fs2 = sr.toDouble() / dec
            var coeffs = DoubleArray(0)
            fun setup() {
                dec = maxOf(1, Math.round(sr / 16000.0).toInt())
                fs2 = sr.toDouble() / dec
                val list = ArrayList<Double>()
                var f = 2000.0
                while (f <= 4800.0 && f < fs2 / 2) { list.add(2 * cos(2 * PI * f / fs2)); f += 50.0 }
                coeffs = list.toDoubleArray()
            }
            setup()

            val fr = DoubleArray(FRAME)
            var fn = 0
            var accSum = 0.0
            var accN = 0
            var total2 = 0L // počet decimovaných vzoriek

            fun frameDone() {
                var ss = 0.0
                for (v in fr) ss += v * v
                val rms = sqrt(ss / FRAME)
                var best = 0.0
                if (rms > 1e-4) {
                    for (c in coeffs) {
                        var s1 = 0.0; var s2 = 0.0
                        for (v in fr) { val s0 = v + c * s1 - s2; s2 = s1; s1 = s0 }
                        val mag2 = s1 * s1 + s2 * s2 - c * s1 * s2
                        val r = mag2 / ((FRAME / 2.0) * ss + 1e-12)
                        if (r > best) best = r
                    }
                }
                val tSec = (total2 - FRAME / 2).toDouble() / fs2
                val b = (tSec / BIN_SEC).toInt().coerceIn(0, maxBins - 1)
                binRms[b] += rms; binCnt[b]++
                if (best > binRatio[b]) { binRatio[b] = best; binRatioRms[b] = rms }
            }

            val info = MediaCodec.BufferInfo()
            var inDone = false
            var outDone = false
            var lastPct = -1
            while (!outDone) {
                if (!inDone) {
                    val ii = codec.dequeueInputBuffer(5000)
                    if (ii >= 0) {
                        val buf = codec.getInputBuffer(ii)!!
                        val n = ex.readSampleData(buf, 0)
                        if (n < 0) {
                            codec.queueInputBuffer(ii, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inDone = true
                        } else {
                            codec.queueInputBuffer(ii, 0, n, ex.sampleTime, 0)
                            if (durUs > 0) {
                                val p = (ex.sampleTime * 100 / durUs).toInt().coerceIn(0, 99)
                                if (p != lastPct) { lastPct = p; onProgress(p) }
                            }
                            ex.advance()
                        }
                    }
                }
                val oi = codec.dequeueOutputBuffer(info, 5000)
                if (oi == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED) {
                    val of = codec.outputFormat
                    sr = of.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                    ch = of.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                    float = of.containsKey(MediaFormat.KEY_PCM_ENCODING) &&
                        of.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_FLOAT
                    setup()
                } else if (oi >= 0) {
                    if (info.size > 0) {
                        val ob = codec.getOutputBuffer(oi)!!
                        ob.position(info.offset); ob.limit(info.offset + info.size)
                        ob.order(ByteOrder.nativeOrder())
                        val frames: Int
                        if (float) {
                            val fb = ob.asFloatBuffer(); frames = fb.remaining() / ch
                            for (f in 0 until frames) {
                                var m = 0.0
                                for (c in 0 until ch) m += fb.get()
                                accSum += m / ch; accN++
                                if (accN == dec) {
                                    fr[fn++] = accSum / dec; accSum = 0.0; accN = 0; total2++
                                    if (fn == FRAME) { frameDone(); fn = 0 }
                                }
                            }
                        } else {
                            val sb = ob.asShortBuffer(); frames = sb.remaining() / ch
                            for (f in 0 until frames) {
                                var m = 0.0
                                for (c in 0 until ch) m += sb.get()
                                accSum += m / ch / 32768.0; accN++
                                if (accN == dec) {
                                    fr[fn++] = accSum / dec; accSum = 0.0; accN = 0; total2++
                                    if (fn == FRAME) { frameDone(); fn = 0 }
                                }
                            }
                        }
                    }
                    codec.releaseOutputBuffer(oi, false)
                    if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) outDone = true
                }
            }

            // vyhodnotenie
            var last = maxBins - 1
            while (last > 0 && binCnt[last] == 0) last--
            val n = last + 1
            val level = DoubleArray(n) { if (binCnt[it] > 0) binRms[it] / binCnt[it] else 0.0 }
            val sorted = level.filter { it > 0 }.sorted()
            if (sorted.isEmpty()) return "[]"
            val median = maxOf(sorted[sorted.size / 2], 1e-4)

            class C(val t: Double, val score: Double, val kind: String)
            val cands = ArrayList<C>()
            for (i in 0 until n) {
                val loud = level[i] / median
                val whistle = binRatio[i] >= 0.15 && binRatioRms[i] >= 1.5 * median
                if (whistle) cands.add(C(i * BIN_SEC, 2.0 + loud, "whistle"))
                else if (loud >= 2.2) cands.add(C(i * BIN_SEC, loud, "noise"))
            }
            // zlúčenie blízkych kandidátov (15 s) – necháme najsilnejší
            val merged = ArrayList<C>()
            for (c in cands) {
                val l = merged.lastOrNull()
                if (l != null && c.t - l.t < 15.0) {
                    if (c.score > l.score) { merged[merged.size - 1] = c }
                } else merged.add(c)
            }
            val top = merged.sortedByDescending { it.score }.take(60).sortedBy { it.t }
            val arr = JSONArray()
            for (c in top) arr.put(JSONObject().put("t", Math.round(c.t * 10) / 10.0).put("score", Math.round(c.score * 10) / 10.0).put("kind", c.kind))
            return arr.toString()
        } finally {
            try { codec?.stop() } catch (_: Exception) {}
            try { codec?.release() } catch (_: Exception) {}
            try { ex.release() } catch (_: Exception) {}
        }
    }
}
