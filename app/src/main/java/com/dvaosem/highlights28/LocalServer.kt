package com.dvaosem.highlights28

import android.content.Context
import android.net.Uri
import java.io.BufferedInputStream
import java.io.FileInputStream
import java.io.IOException
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/**
 * Malý HTTP server len na 127.0.0.1. Servíruje UI (assets/index.html) a video
 * z content URI s plnou podporou HTTP Range (aj pre súbory > 4 GB).
 * Každá cesta musí začínať náhodným tokenom, takže iné appky sa k videu nedostanú.
 */
class LocalServer(
    private val ctx: Context,
    private val token: String,
    private val allowed: MutableSet<String>
) {
    companion object {
        // Pevný port: localStorage (značky, nastavenia) je viazané na origin vrátane portu
        const val PORT = 38028
    }

    private var server: ServerSocket? = null

    fun start(): Int {
        val lo = InetAddress.getByName("127.0.0.1")
        val s = try {
            ServerSocket(PORT, 50, lo)
        } catch (_: Exception) {
            ServerSocket(0, 50, lo)
        }
        server = s
        thread(isDaemon = true, name = "h28-accept") {
            while (!s.isClosed) {
                try {
                    val c = s.accept()
                    thread(isDaemon = true, name = "h28-conn") { handle(c) }
                } catch (_: Exception) {
                }
            }
        }
        return s.localPort
    }

    fun stop() {
        try {
            server?.close()
        } catch (_: Exception) {
        }
    }

    private fun handle(sock: Socket) {
        try {
            sock.soTimeout = 60000
            val inp = BufferedInputStream(sock.getInputStream())
            val out = sock.getOutputStream()

            val head = readHead(inp) ?: return
            val lines = head.split("\r\n")
            val parts = lines[0].split(" ")
            if (parts.size < 2) return
            val method = parts[0]
            val target = parts[1]

            val headers = HashMap<String, String>()
            for (i in 1 until lines.size) {
                val idx = lines[i].indexOf(':')
                if (idx > 0) headers[lines[i].substring(0, idx).trim().lowercase()] =
                    lines[i].substring(idx + 1).trim()
            }

            val uri = Uri.parse("http://127.0.0.1$target")
            val segs = uri.pathSegments
            if (method != "GET" && method != "HEAD") return respond(out, 405, "Method Not Allowed")
            if (segs.isEmpty() || segs[0] != token) return respond(out, 403, "Forbidden")

            when (segs.getOrNull(1)) {
                null, "index.html" -> serveIndex(out, method == "HEAD")
                "video" -> serveVideo(out, uri.getQueryParameter("u"), headers["range"], method == "HEAD")
                else -> respond(out, 404, "Not Found")
            }
        } catch (_: Exception) {
        } finally {
            try {
                sock.close()
            } catch (_: Exception) {
            }
        }
    }

    private fun readHead(inp: BufferedInputStream): String? {
        val sb = StringBuilder()
        while (sb.length < 16384) {
            val b = inp.read()
            if (b < 0) return null
            sb.append(b.toChar())
            if (sb.length >= 4 && sb.endsWith("\r\n\r\n")) return sb.substring(0, sb.length - 4)
        }
        return null
    }

    private fun respond(out: OutputStream, code: Int, reason: String) {
        val b = "HTTP/1.1 $code $reason\r\nContent-Length: 0\r\nConnection: close\r\n\r\n"
        out.write(b.toByteArray())
        out.flush()
    }

    private fun serveIndex(out: OutputStream, headOnly: Boolean) {
        val bytes = ctx.assets.open("index.html").use { it.readBytes() }
        val h = "HTTP/1.1 200 OK\r\nContent-Type: text/html; charset=utf-8\r\n" +
            "Content-Length: ${bytes.size}\r\nCache-Control: no-store\r\nConnection: close\r\n\r\n"
        out.write(h.toByteArray())
        if (!headOnly) out.write(bytes)
        out.flush()
    }

    private fun serveVideo(out: OutputStream, key: String?, range: String?, headOnly: Boolean) {
        if (key == null) return respond(out, 400, "Bad Request")
        if (!allowed.contains(key)) return respond(out, 403, "Forbidden")

        val pfd = try {
            ctx.contentResolver.openFileDescriptor(Uri.parse(key), "r")
        } catch (_: Exception) {
            null
        } ?: return respond(out, 404, "Not Found")

        try {
            val total = pfd.statSize
            if (total <= 0) return respond(out, 404, "Not Found")

            var start = 0L
            var end = total - 1
            var partial = false
            if (range != null && range.startsWith("bytes=")) {
                val p = range.removePrefix("bytes=").substringBefore(",").split("-")
                val s = p.getOrNull(0)?.trim()?.toLongOrNull()
                val e = p.getOrNull(1)?.trim()?.toLongOrNull()
                if (s != null) {
                    start = s
                    if (e != null) end = minOf(e, total - 1)
                    partial = true
                } else if (e != null) {
                    start = maxOf(0L, total - e)
                    partial = true
                }
            }
            if (start > end || start >= total) {
                val h = "HTTP/1.1 416 Range Not Satisfiable\r\nContent-Range: bytes */$total\r\n" +
                    "Content-Length: 0\r\nConnection: close\r\n\r\n"
                out.write(h.toByteArray())
                out.flush()
                return
            }

            val len = end - start + 1
            val sb = StringBuilder()
            sb.append(if (partial) "HTTP/1.1 206 Partial Content\r\n" else "HTTP/1.1 200 OK\r\n")
            val ct = try {
                ctx.contentResolver.getType(Uri.parse(key))?.takeIf { it.startsWith("audio/") || it.startsWith("video/") }
            } catch (_: Exception) { null } ?: "video/mp4"
            sb.append("Content-Type: $ct\r\n")
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Content-Length: $len\r\n")
            if (partial) sb.append("Content-Range: bytes $start-$end/$total\r\n")
            sb.append("Cache-Control: no-store\r\nConnection: close\r\n\r\n")
            out.write(sb.toString().toByteArray())
            if (headOnly) {
                out.flush()
                return
            }

            val fis = FileInputStream(pfd.fileDescriptor)
            fis.channel.position(start)
            val buf = ByteArray(256 * 1024)
            var left = len
            try {
                while (left > 0) {
                    val n = fis.read(buf, 0, minOf(buf.size.toLong(), left).toInt())
                    if (n < 0) break
                    out.write(buf, 0, n)
                    left -= n
                }
                out.flush()
            } catch (_: IOException) {
                // prehrávač zrušil požiadavku (seek) — to je v poriadku
            }
        } finally {
            try {
                pfd.close()
            } catch (_: Exception) {
            }
        }
    }
}
