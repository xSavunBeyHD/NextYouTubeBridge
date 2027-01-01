package com.nextbridge.yt

import android.content.Context
import okhttp3.Request
import java.io.BufferedReader
import java.io.File
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.Inet4Address
import java.net.NetworkInterface
import java.net.ServerSocket
import java.net.Socket
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors

object BridgeState {
    @Volatile var currentVideo: VideoItem? = null
    @Volatile var startSec: Long = 0L
    @Volatile var maxHeight: Int = 720
    @Volatile var streamStartedAtMs: Long = 0L
    @Volatile var streamBaseSec: Long = 0L
    @Volatile var activeClients: Int = 0
    val logs = CopyOnWriteArrayList<String>()

    fun log(msg: String) {
        logs.add(msg)
        while (logs.size > 30) logs.removeAt(0)
    }

    fun currentPositionSec(): Long {
        val dur = currentVideo?.durationSec ?: 0L
        val pos = if (activeClients > 0 && streamStartedAtMs > 0L) {
            streamBaseSec + ((System.currentTimeMillis() - streamStartedAtMs) / 1000L).coerceAtLeast(0L)
        } else {
            startSec
        }
        return if (dur > 0L) pos.coerceIn(0L, dur) else pos.coerceAtLeast(0L)
    }

    fun formatSec(sec: Long): String {
        val s = sec.coerceAtLeast(0L)
        val h = s / 3600
        val m = (s % 3600) / 60
        val r = s % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, r) else "%02d:%02d".format(m, r)
    }
}

class BridgeServer(
    private val context: Context,
    private val port: Int = 8080
) {
    private var serverSocket: ServerSocket? = null
    private val executor = Executors.newCachedThreadPool()
    private val proxyMap = ConcurrentHashMap<String, String>()
    private val activeProcs = CopyOnWriteArrayList<Process>()

    @Volatile
    var isRunning = false
        private set

    fun start() {
        if (isRunning) return
        serverSocket = ServerSocket(port)
        isRunning = true
        BridgeState.log("Sunucu basladi: http://${getLanIp()}:$port")
        val ff = findBundledFfmpeg()
        BridgeState.log("FFmpeg: ${ff?.absolutePath ?: "BULUNAMADI"}")
        executor.execute {
            while (isRunning) {
                try {
                    val client = serverSocket?.accept() ?: break
                    executor.execute { handleClient(client) }
                } catch (_: Exception) {
                    if (!isRunning) break
                }
            }
        }
    }

    fun stopActiveStreams() {
        activeProcs.forEach { proc ->
            try { proc.destroy() } catch (_: Exception) {}
        }
        activeProcs.clear()
    }

    fun stop() {
        isRunning = false
        stopActiveStreams()
        try { serverSocket?.close() } catch (_: Exception) {}
        serverSocket = null
    }

    private fun handleClient(socket: Socket) {
        socket.use { sock ->
            try {
                val remoteIp = sock.inetAddress.hostAddress ?: "?"
                val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
                val requestLine = reader.readLine() ?: return
                val parts = requestLine.split(" ")
                if (parts.size < 2) return
                val method = parts[0]
                val path = parts[1].substringBefore("?")

                val headers = mutableMapOf<String, String>()
                while (true) {
                    val line = reader.readLine() ?: break
                    if (line.isEmpty()) break
                    val idx = line.indexOf(':')
                    if (idx > 0) {
                        headers[line.substring(0, idx).trim().lowercase()] =
                            line.substring(idx + 1).trim()
                    }
                }

                val out = sock.getOutputStream()
                when {
                    path.startsWith("/_proxy/") -> {
                        val token = path.removePrefix("/_proxy/")
                        handleProxy(token, headers["range"], out)
                    }
                    path == "/live/now.ts" -> {
                        BridgeState.log("TV istegi ($remoteIp): $method /live/now.ts")
                        if (method == "HEAD") {
                            writeText(out, 200, "video/mp2t", "")
                        } else {
                            streamNowTs(out)
                        }
                    }
                    path == "/iptv.txt" -> {
                        val ip = getLanIp()
                        val body = "I: http://$ip:$port/live/now.ts YT_CANLI\r\n"
                        writeText(out, 200, "text/plain; charset=ascii", body)
                    }
                    path == "/playlist.m3u" -> {
                        val ip = getLanIp()
                        val body = "#EXTM3U\r\n#EXTINF:-1,YT_CANLI\r\nhttp://$ip:$port/live/now.ts\r\n"
                        writeText(out, 200, "audio/x-mpegurl", body)
                    }
                    else -> {
                        val logText = BridgeState.logs.joinToString("\n")
                        val body = "Next YT Koprusu Aktif!\nUydu URL: http://${getLanIp()}:$port/live/now.ts\n\n--- CANLI LOG ---\n$logText\n"
                        writeText(out, 200, "text/plain; charset=utf-8", body)
                    }
                }
            } catch (e: Exception) {
                BridgeState.log("Baglanti kapandi: ${e.message}")
            }
        }
    }

    private fun handleProxy(token: String, rangeHeader: String?, out: OutputStream) {
        val targetUrl = proxyMap[token] ?: run {
            writeText(out, 404, "text/plain", "Not found")
            return
        }
        val reqBuilder = Request.Builder()
            .url(targetUrl)
            .header(
                "User-Agent",
                "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/128.0.0.0 Safari/537.36"
            )
        if (!rangeHeader.isNullOrBlank()) {
            reqBuilder.header("Range", rangeHeader)
        }
        YouTubeHelper.httpClient.newCall(reqBuilder.build()).execute().use { resp ->
            val sb = StringBuilder()
            sb.append("HTTP/1.0 ${resp.code} ${resp.message}\r\n")
            resp.header("Content-Type")?.let { sb.append("Content-Type: $it\r\n") }
            resp.header("Content-Length")?.let { sb.append("Content-Length: $it\r\n") }
            resp.header("Content-Range")?.let { sb.append("Content-Range: $it\r\n") }
            sb.append("Accept-Ranges: bytes\r\n")
            sb.append("Connection: close\r\n\r\n")
            out.write(sb.toString().toByteArray(Charsets.US_ASCII))
            val bodyStream = resp.body?.byteStream() ?: return
            val buf = ByteArray(65536)
            while (true) {
                val n = bodyStream.read(buf)
                if (n <= 0) break
                out.write(buf, 0, n)
            }
            out.flush()
        }
    }

    private fun streamNowTs(out: OutputStream) {
        val video = BridgeState.currentVideo ?: run {
            BridgeState.log("HATA: Video secilmedi")
            writeText(out, 404, "text/plain", "Video secilmedi")
            return
        }
        val ffmpegBin = findBundledFfmpeg() ?: run {
            BridgeState.log("HATA: FFmpeg bulunamadi!")
            writeText(out, 500, "text/plain", "FFmpeg hazir degil")
            return
        }

        val resolved = try {
            YouTubeHelper.resolve(video.url, BridgeState.maxHeight)
        } catch (e: Exception) {
            BridgeState.log("HATA resolve: ${e.message}")
            writeText(out, 500, "text/plain", "Resolve hatasi: ${e.message}")
            return
        }
        BridgeState.log("Cozuldu: ${resolved.height}p split=${resolved.isSplit}")
        val seekSec = BridgeState.startSec.coerceAtLeast(0L)

        val vToken = UUID.randomUUID().toString()
        proxyMap[vToken] = resolved.videoUrl
        val cmd = mutableListOf(
            ffmpegBin.absolutePath,
            "-hide_banner", "-loglevel", "error",
            "-fflags", "+genpts"
        )
        if (seekSec > 0) {
            cmd.addAll(listOf("-ss", seekSec.toString()))
        }
        cmd.addAll(listOf("-i", "http://127.0.0.1:$port/_proxy/$vToken"))

        if (resolved.isSplit && resolved.audioUrl != null) {
            val aToken = UUID.randomUUID().toString()
            proxyMap[aToken] = resolved.audioUrl
            if (seekSec > 0) {
                cmd.addAll(listOf("-ss", seekSec.toString()))
            }
            cmd.addAll(
                listOf(
                    "-i", "http://127.0.0.1:$port/_proxy/$aToken",
                    "-map", "0:v:0", "-map", "1:a:0"
                )
            )
        }

        cmd.addAll(
            listOf(
                "-c:v", "copy",
                "-bsf:v", "h264_mp4toannexb",
                "-c:a", "aac", "-ar", "48000", "-ac", "2", "-b:a", "128k",
                "-f", "mpegts", "pipe:1"
            )
        )

        val pb = ProcessBuilder(cmd)
        // libavdevice.so ve tüm gömülü FFmpeg .so klasörlerini LD_LIBRARY_PATH'e ekle
        val libDirs = linkedSetOf<String>()
        listOf(context.noBackupFilesDir, context.filesDir).forEach { root ->
            if (root.exists()) {
                root.walkTopDown().maxDepth(8)
                    .filter { it.isFile && (it.name.endsWith(".so") || it.name.contains(".so.")) }
                    .forEach { soFile -> soFile.parentFile?.absolutePath?.let { libDirs.add(it) } }
            }
        }
        libDirs.add(context.applicationInfo.nativeLibraryDir)
        pb.environment()["LD_LIBRARY_PATH"] = libDirs.joinToString(":")

        val proc = try {
            pb.start()
        } catch (e: Exception) {
            BridgeState.log("FFmpeg baslatilamadi: ${e.message}")
            writeText(out, 500, "text/plain", "FFmpeg start error: ${e.message}")
            return
        }

        executor.execute {
            try {
                BufferedReader(InputStreamReader(proc.errorStream)).forEachLine { line ->
                    if (line.isNotBlank()) BridgeState.log("FFmpeg: $line")
                }
            } catch (_: Exception) {}
        }

        activeProcs.add(proc)
        BridgeState.activeClients++
        BridgeState.streamBaseSec = seekSec
        BridgeState.streamStartedAtMs = System.currentTimeMillis()
        var totalBytes = 0L

        try {
            val hdr = "HTTP/1.0 200 OK\r\nContent-Type: video/mp2t\r\nCache-Control: no-cache\r\nConnection: close\r\n\r\n"
            out.write(hdr.toByteArray(Charsets.US_ASCII))
            val buf = ByteArray(16384)
            val inp = proc.inputStream
            while (true) {
                val n = inp.read(buf)
                if (n <= 0) break
                totalBytes += n
                out.write(buf, 0, n)
            }
            out.flush()
        } finally {
            BridgeState.activeClients = (BridgeState.activeClients - 1).coerceAtLeast(0)
            activeProcs.remove(proc)
            try { proc.destroy() } catch (_: Exception) {}
            BridgeState.log("Yayin bitti ($totalBytes bayt)")
        }
    }

    private fun findBundledFfmpeg(): File? {
        val searchRoots = listOfNotNull(
            File(context.noBackupFilesDir, "youtubedl-android"),
            context.noBackupFilesDir,
            context.filesDir,
            File(context.applicationInfo.nativeLibraryDir)
        )
        for (root in searchRoots) {
            if (!root.exists()) continue
            val match = root.walkTopDown().maxDepth(6).firstOrNull { f ->
                f.isFile && (f.name == "ffmpeg" || f.name == "libffmpeg.so")
            }
            if (match != null) {
                match.setExecutable(true)
                return match
            }
        }
        return null
    }

    private fun writeText(out: OutputStream, code: Int, mime: String, body: String) {
        val bytes = body.toByteArray(Charsets.UTF_8)
        val resp = "HTTP/1.0 $code OK\r\nContent-Type: $mime\r\nContent-Length: ${bytes.size}\r\nConnection: close\r\n\r\n"
        out.write(resp.toByteArray(Charsets.US_ASCII))
        out.write(bytes)
        out.flush()
    }

    companion object {
        fun getLanIp(): String {
            try {
                val ifaces = NetworkInterface.getNetworkInterfaces()
                while (ifaces.hasMoreElements()) {
                    val iface = ifaces.nextElement()
                    if (!iface.isUp || iface.isLoopback) continue
                    val addrs = iface.inetAddresses
                    while (addrs.hasMoreElements()) {
                        val addr = addrs.nextElement()
                        if (addr is Inet4Address && !addr.isLoopbackAddress) {
                            return addr.hostAddress ?: continue
                        }
                    }
                }
            } catch (_: Exception) {}
            return "127.0.0.1"
        }
    }
}
