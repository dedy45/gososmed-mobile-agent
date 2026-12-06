package com.gososmed.agent.capture

import android.content.Context
import android.os.Build
import android.util.Log
import com.gososmed.agent.AgentForegroundService
import com.gososmed.agent.control.RemoteControlManager
import java.io.BufferedReader
import java.io.InputStream
import java.io.InputStreamReader
import java.io.OutputStream
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.Executors
import java.util.concurrent.ScheduledExecutorService
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread

/**
 * Lightweight embedded HTTP & WebSocket server running strictly on local port [port] (default 8765).
 * Active ONLY when Remote Controller toggle is switched ON and Wireless Debugging + Accessibility are active.
 *
 * Serves:
 *  - GET / or GET /index.html: Self-contained interactive HTML5 browser viewer.
 *  - GET /ws: WebSocket endpoint for bidirectional 30-60 FPS live video streaming and real-time touch control.
 */
object LocalWebServer {
    enum class StartSource { NONE, MANUAL_SWITCH, REMOTE_COMMAND }

    private const val TAG = "LocalWebServer"
    const val DEFAULT_PORT = 8765
    const val REMOTE_IDLE_TIMEOUT_MS = 180_000L

    /** Max simultaneous WebSocket viewers. Prevents CPU/buffer flooding. */
    private const val MAX_CLIENTS = 4

    /** How long a browser stays authenticated after a correct PIN. */
    private const val SESSION_TTL_MS = 12 * 60 * 60 * 1000L // 12 h

    /** Max failed PIN attempts before the server refuses further tries. */
    private const val MAX_PIN_ATTEMPTS = 8

    private const val CLIENT_POOL_SIZE = 16
    private const val HTTP_CLIENT_SO_TIMEOUT_MS = 15_000
    private const val MAX_WS_PAYLOAD_BYTES = 65_536L
    private const val MAX_WS_UPLOAD_BASE64_CHARS = 8 * 1024 * 1024

    private var serverSocket: ServerSocket? = null
    private var sslServerSocket: ServerSocket? = null
    @Volatile private var running = false
    @Volatile var startSource: StartSource = StartSource.NONE
        internal set
    @Volatile private var lastActivityAtMs: Long = 0L
    private val fallbackLock = Object()
    private val stateListeners = CopyOnWriteArrayList<() -> Unit>()
    @Volatile private var idleMonitor: ScheduledExecutorService? = null
    @Volatile private var clientExecutor: java.util.concurrent.ExecutorService? = null
    private val clientSockets = CopyOnWriteArrayList<WebSocketClient>()
    private var boundIp: String = "127.0.0.1"
    @Volatile var cachedConfig: ByteArray? = null
        internal set

    /** String codec WebCodecs (`hev1.…`) untuk config yang sedang berlaku. */
    @Volatile var codec: String? = null
        internal set

    // ---------------------------------------------------------------------
    // Access control
    //
    // Threat model: the server listens on the LAN so a PC browser can connect.
    // Without authentication ANY device on the same Wi-Fi (cafe, office, hotel,
    // guest network) could watch the screen and inject taps — i.e. a remote
    // access trojan. A per-session 6-digit PIN, shown only on the phone, gates
    // every HTTP page and every WebSocket upgrade.
    // ---------------------------------------------------------------------
    @Volatile private var sessionPin: String = ""

    /**
     * Apakah PIN diwajibkan. Default true. Bisa dimatikan pengguna lewat UI
     * untuk skenario tepercaya (mis. demo di jaringan pribadi), tetapi
     * aplikasi memberi peringatan jelas karena mematikan PIN berarti siapa pun
     * di Wi-Fi yang sama bisa mengendalikan perangkat.
     */
    @Volatile private var pinRequired: Boolean = true

    fun setPinRequired(required: Boolean) {
        pinRequired = required
        if (!required) {
            // Mode tanpa PIN: terbitkan satu sesi panjang agar browser yang
            // sudah terbuka tetap bekerja tanpa halaman login.
            sessionPin = ""
            sessions.clear()
            pinAttempts.clear()
            Log.w(TAG, "PIN DINONAKTIFKAN — server lokal terbuka bagi siapa pun di jaringan ini")
        } else {
            rotatePin()
        }
    }

    /** Issued auth cookies -> expiry epoch millis. */
    private val sessions = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Failed PIN attempts per client IP, to slow brute force. */
    private val pinAttempts = java.util.concurrent.ConcurrentHashMap<String, Int>()

    /** True when a PIN is required (always, unless the host app disabled it). */
    val isAuthEnabled: Boolean get() = pinRequired && sessionPin.isNotEmpty()

    /** Whether the user turned PIN protection off (open LAN access). */
    val isPinDisabledByUser: Boolean get() = !pinRequired

    /** The PIN to display on the phone. Empty when the server is stopped. */
    fun currentPin(): String = sessionPin

    /**
     * Generates a fresh 6-digit PIN and clears all sessions. Called whenever the
     * server starts, so a PIN never survives an app restart.
     */
    fun rotatePin(): String {
        if (!pinRequired) {
            // PIN dimatikan pengguna: jangan buat PIN, jangan minta login.
            sessionPin = ""
            sessions.clear()
            pinAttempts.clear()
            Log.w(TAG, "Server lokal dimulai TANPA PIN (dimatikan pengguna)")
            return ""
        }
        val rnd = java.security.SecureRandom()
        val pin = String.format("%06d", rnd.nextInt(1_000_000))
        sessionPin = pin
        sessions.clear()
        pinAttempts.clear()
        // PIN TIDAK boleh masuk logcat: `adb logcat` dapat dibaca siapa pun
        // yang punya akses ADB, dan PIN itu satu-satunya penjaga stream layar.
        Log.i(TAG, "PIN sesi baru dibuat (6 digit)")
        return pin
    }

    private fun issueToken(): String {
        val now = System.currentTimeMillis()
        sessions.entries.removeIf { it.value <= now }
        val bytes = ByteArray(24)
        java.security.SecureRandom().nextBytes(bytes)
        val token = Base64.getUrlEncoder().withoutPadding().encodeToString(bytes)
        sessions[token] = now + SESSION_TTL_MS
        return token
    }

    private fun isValidToken(token: String?): Boolean {
        if (token.isNullOrEmpty()) return false
        val exp = sessions[token] ?: return false
        if (System.currentTimeMillis() > exp) {
            sessions.remove(token)
            return false
        }
        return true
    }

    /** Extracts the auth token from the Cookie header or the `?t=` query. */
    private fun extractToken(headers: Map<String, String>, requestLine: String): String? {
        headers["cookie"]?.let { raw ->
            for (part in raw.split(';')) {
                val kv = part.trim()
                if (kv.startsWith("goso_auth=")) return kv.substringAfter('=').trim()
            }
        }
        // requestLine is "GET /path?t=xxx HTTP/1.1" — strip the trailing version.
        val query = requestLine.substringAfter('?', "").substringBefore(' ')
        if (query.isNotEmpty()) {
            for (part in query.split('&')) {
                if (part.startsWith("t=")) return part.substringAfter('=').trim()
            }
        }
        return null
    }

    /**
     * Rejects cross-origin WebSocket upgrades (DNS-rebinding defence).
     * A browser always sends Origin; a legitimate viewer sends the server's own.
     */
    private fun originAllowed(headers: Map<String, String>): Boolean {
        val origin = headers["origin"] ?: return true // non-browser client
        return try {
            val host = java.net.URI(origin).host ?: return false
            host == boundIp || host == "localhost" || host == "127.0.0.1" || host == "::1"
        } catch (_: Exception) {
            false
        }
    }

    internal fun shellQuote(raw: String): String = "'" + raw.replace("'", "'\\''") + "'"

    internal fun sanitizeDownloadFilename(name: String): String =
        name.replace("\"", "").replace("\r", "").replace("\n", "").ifBlank { "download.bin" }

    /**
     * Parses a single HTTP `Range: bytes=...` header against [fileLength].
     * Returns `null` if no valid range header is present, or `LongRange.EMPTY`
     * if the header is syntactically present but unsatisfiable (caller returns 416).
     */
    internal fun parseHttpRange(rangeHeader: String?, fileLength: Long): LongRange? {
        if (rangeHeader.isNullOrBlank()) return null
        val trimmed = rangeHeader.trim()
        if (!trimmed.startsWith("bytes=", ignoreCase = true)) return null
        if (fileLength <= 0L) return LongRange.EMPTY
        val spec = trimmed.substring(6).substringBefore(',').trim()
        val dash = spec.indexOf('-')
        if (dash < 0) return LongRange.EMPTY
        val startPart = spec.substring(0, dash).trim()
        val endPart = spec.substring(dash + 1).trim()
        return if (startPart.isEmpty()) {
            val suffix = endPart.toLongOrNull() ?: return LongRange.EMPTY
            if (suffix <= 0L) return LongRange.EMPTY
            val start = (fileLength - suffix).coerceAtLeast(0L)
            start..(fileLength - 1L)
        } else {
            val start = startPart.toLongOrNull() ?: return LongRange.EMPTY
            val end = if (endPart.isEmpty()) fileLength - 1L else (endPart.toLongOrNull() ?: return LongRange.EMPTY)
            if (start < 0L || start >= fileLength || end < start) {
                LongRange.EMPTY
            } else {
                start..end.coerceAtMost(fileLength - 1L)
            }
        }
    }

    private fun friendlyImeName(defaultIme: String): String = when {
        defaultIme.contains("gososmed", ignoreCase = true) -> "GoSosmed Unicode Keyboard"
        defaultIme.contains("latin", ignoreCase = true) || defaultIme.contains("gboard", ignoreCase = true) -> "Gboard"
        defaultIme.contains("adbkeyboard", ignoreCase = true) -> "ADB Keyboard"
        defaultIme.contains("stf", ignoreCase = true) -> "STF Keyboard"
        defaultIme.contains("swiftkey", ignoreCase = true) -> "SwiftKey"
        defaultIme.contains("samsung", ignoreCase = true) -> "Samsung Keyboard"
        defaultIme.contains("xm", ignoreCase = true) -> "Xiaomi Keyboard"
        else -> defaultIme.substringAfterLast('.').ifBlank { "System Keyboard" }
    }

    fun setConfig(payload: ByteArray, codecString: String? = null) {
        cachedConfig = payload
        codec = codecString
        if (!codecString.isNullOrBlank()) {
            val safe = codecString.replace("\"", "")
            broadcastText("""{"type":"codec_string","codec":"$safe"}""")
        }
        broadcastBinary(payload, droppable = false)
    }
    internal fun isSocketAlive(runningFlag: Boolean, socket: ServerSocket?): Boolean =
        runningFlag && socket != null && socket.isBound && !socket.isClosed

    internal fun shouldAutoStopForIdle(
        source: StartSource,
        captureAlive: Boolean,
        activeClients: Int,
        lastActivityMs: Long,
        nowMs: Long,
        idleTimeoutMs: Long = REMOTE_IDLE_TIMEOUT_MS
    ): Boolean = source == StartSource.REMOTE_COMMAND &&
        !captureAlive &&
        activeClients <= 0 &&
        (nowMs - lastActivityMs) >= idleTimeoutMs

    val isRunning: Boolean
        get() = isSocketAlive(running, serverSocket)

    val hasClients: Boolean
        get() = running && clientSockets.isNotEmpty()

    val clientCount: Int
        get() = clientSockets.size

    fun addStateListener(listener: () -> Unit) {
        if (!stateListeners.contains(listener)) {
            stateListeners.add(listener)
        }
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        for (l in stateListeners) {
            try { l.invoke() } catch (_: Throwable) {}
        }
    }

    private fun touchActivity() {
        lastActivityAtMs = System.currentTimeMillis()
    }

    private fun notifyFallbackLoop() {
        synchronized(fallbackLock) {
            fallbackLock.notifyAll()
        }
    }

    fun getLocalUrl(): String = "http://$boundIp:$DEFAULT_PORT"
    fun getHttpsUrl(): String = "https://$boundIp:${DEFAULT_PORT + 1}"

    private fun dispatchClient(client: Socket, context: Context?) {
        touchActivity()
        val pool = clientExecutor
        if (!running || pool == null || pool.isShutdown) {
            try { client.close() } catch (_: Exception) {}
            return
        }
        try {
            client.soTimeout = HTTP_CLIENT_SO_TIMEOUT_MS
            pool.execute { handleClient(client, context) }
        } catch (_: Exception) {
            try { client.close() } catch (_: Exception) {}
        }
    }

    fun start(
        port: Int = DEFAULT_PORT,
        hostIp: String = "127.0.0.1",
        context: Context? = null,
        source: StartSource = StartSource.MANUAL_SWITCH
    ) {
        if (running) {
            touchActivity()
            if (source == StartSource.MANUAL_SWITCH && startSource != StartSource.MANUAL_SWITCH) {
                startSource = StartSource.MANUAL_SWITCH
                idleMonitor?.shutdownNow()
                idleMonitor = null
            }
            notifyStateChanged()
            return
        }
        boundIp = hostIp
        startSource = source
        lastActivityAtMs = System.currentTimeMillis()
        rotatePin()
        running = true
        clientExecutor?.shutdownNow()
        clientExecutor = Executors.newFixedThreadPool(CLIENT_POOL_SIZE)
        thread(name = "goso-web-server", isDaemon = true) {
            try {
                val ss = ServerSocket()
                ss.reuseAddress = true
                // Bind to the Wi-Fi interface ONLY. Binding to the bare port would
                // listen on 0.0.0.0, exposing the viewer on every interface
                // (mobile data, USB tether, VPN). Falls back to all interfaces only
                // if the address is not assignable.
                val addr = try {
                    java.net.InetSocketAddress(java.net.InetAddress.getByName(hostIp), port)
                } catch (_: Exception) {
                    java.net.InetSocketAddress(port)
                }
                ss.bind(addr)
                serverSocket = ss
                notifyStateChanged()
                Log.i(TAG, "LocalWebServer started on http://$hostIp:$port (source=$source, ${if (pinRequired) "PIN aktif" else "TANPA PIN"})")
                while (running && !ss.isClosed) {
                    val client = ss.accept()
                    dispatchClient(client, context)
                }
            } catch (e: Exception) {
                if (running) Log.w(TAG, "Server socket error: ${e.message}")
            } finally {
                stop()
            }
        }

        // Auto-HTTPS dual-port listener on port 8766 to unlock WebCodecs 60 FPS in browser
        val sslCtx = Tls.context
        if (sslCtx != null) {
            thread(name = "goso-https-server", isDaemon = true) {
                try {
                    val sss = sslCtx.serverSocketFactory.createServerSocket()
                    (sss as? javax.net.ssl.SSLServerSocket)?.reuseAddress = true
                    val sslAddr = try {
                        java.net.InetSocketAddress(java.net.InetAddress.getByName(hostIp), port + 1)
                    } catch (_: Exception) {
                        java.net.InetSocketAddress(port + 1)
                    }
                    sss.bind(sslAddr)
                    sslServerSocket = sss
                    while (running && !sss.isClosed) {
                        val client = sss.accept()
                        dispatchClient(client, context)
                    }
                } catch (e: Exception) {
                    if (running) Log.w(TAG, "SSL Server socket error: ${e.message}")
                }
            }
        }

        // Event-driven fallback JPEG streamer: parks completely when 0 clients or CaptureService active.
        thread(name = "goso-jpeg-fallback", isDaemon = true) {
            while (running) {
                if (clientSockets.isEmpty() || CaptureService.instance != null) {
                    synchronized(fallbackLock) {
                        while (running && (clientSockets.isEmpty() || CaptureService.instance != null)) {
                            try { fallbackLock.wait() } catch (_: InterruptedException) { break }
                        }
                    }
                    continue
                }
                try {
                    val svc = com.gososmed.agent.AgentAccessibilityService.instance
                    if (svc != null && svc.isServiceReady()) {
                        val res = svc.takeScreenshotRawBytes(scale = 0.5f, format = "jpeg", quality = 70, maxWidth = 720)
                        if (res.bytes != null && res.bytes.isNotEmpty()) {
                            val packet = ByteArray(1 + res.bytes.size)
                            packet[0] = 1.toByte() // MSG_JPEG opcode
                            System.arraycopy(res.bytes, 0, packet, 1, res.bytes.size)
                            broadcastBinary(packet)
                            AgentForegroundService.instance?.bumpPowerLease("local_web_fallback")
                        }
                    }
                } catch (_: Exception) {}
                synchronized(fallbackLock) {
                    if (running && clientSockets.isNotEmpty() && CaptureService.instance == null) {
                        try { fallbackLock.wait(500L) } catch (_: InterruptedException) {}
                    }
                }
            }
        }

        if (source == StartSource.REMOTE_COMMAND) {
            idleMonitor?.shutdownNow()
            idleMonitor = Executors.newSingleThreadScheduledExecutor { r ->
                Thread(r, "goso-web-idle").apply { isDaemon = true }
            }.also { exec ->
                exec.scheduleWithFixedDelay({
                    if (!running) return@scheduleWithFixedDelay
                    if (shouldAutoStopForIdle(
                            source = startSource,
                            captureAlive = CaptureService.instance != null,
                            activeClients = clientSockets.size,
                            lastActivityMs = lastActivityAtMs,
                            nowMs = System.currentTimeMillis()
                        )
                    ) {
                        Log.i(TAG, "LocalWebServer idle auto-stop after remote start (0 clients)")
                        stop()
                    }
                }, 30L, 30L, TimeUnit.SECONDS)
            }
        }
    }

    fun stop() {
        running = false
        startSource = StartSource.NONE
        idleMonitor?.shutdownNow()
        idleMonitor = null
        notifyFallbackLoop()
        try {
            serverSocket?.close()
        } catch (_: Exception) {}
        serverSocket = null
        try {
            sslServerSocket?.close()
        } catch (_: Exception) {}
        sslServerSocket = null
        clientExecutor?.shutdownNow()
        clientExecutor = null
        for (client in clientSockets) {
            client.close()
        }
        clientSockets.clear()
        sessions.clear()
        pinAttempts.clear()
        CaptureService.instance?.updateWakeLock()
        notifyStateChanged()
        Log.i(TAG, "LocalWebServer stopped")
    }

    // ---------------------------------------------------------------------
    // PIN gate
    // ---------------------------------------------------------------------
    private fun handlePinSubmit(
        socket: Socket,
        output: OutputStream,
        headers: Map<String, String>,
        requestLine: String,
        clientIp: String
    ) {
        try {
            val attempts = pinAttempts.getOrDefault(clientIp, 0)
            if (attempts >= MAX_PIN_ATTEMPTS) {
                val body = "Terlalu banyak percobaan. Nyalakan ulang Remote Controller di HP.".toByteArray()
                output.write(
                    ("HTTP/1.1 429 Too Many Requests\r\nContent-Type: text/plain; charset=utf-8\r\n" +
                     "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
                )
                output.write(body)
                output.flush()
                return
            }

            // PIN arrives as ?pin=NNNNNN (GET form).
            val supplied = requestLine.substringAfter("pin=", "")
                .substringBefore('&')
                .substringBefore(' ')
                .trim()

            if (supplied.isNotEmpty() && supplied == sessionPin) {
                pinAttempts.remove(clientIp)
                val token = issueToken()
                val secure = if (requestLine.startsWith("POST")) "" else ""
                val header = "HTTP/1.1 302 Found\r\n" +
                        "Set-Cookie: goso_auth=$token; Path=/; HttpOnly; SameSite=Strict; Max-Age=${SESSION_TTL_MS / 1000}\r\n" +
                        "Location: /?t=$token\r\n" +
                        "Content-Length: 0\r\nConnection: close\r\n\r\n"
                output.write(header.toByteArray(Charsets.UTF_8))
                output.flush()
                Log.i(TAG, "PIN benar dari $clientIp — sesi dibuat")
            } else {
                if (pinAttempts.size >= 256) pinAttempts.clear()
                pinAttempts[clientIp] = attempts + 1
                Log.w(TAG, "PIN salah dari $clientIp (percobaan ${attempts + 1}/$MAX_PIN_ATTEMPTS)")
                serveLoginPage(output, clientIp, wrong = true)
            }
        } catch (e: Exception) {
            Log.w(TAG, "handlePinSubmit gagal: ${e.message}")
        } finally {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun serveLoginPage(output: OutputStream, clientIp: String, wrong: Boolean = false) {
        val attempts = pinAttempts.getOrDefault(clientIp, 0)
        val html = """<!DOCTYPE html>
<html lang="id"><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width,initial-scale=1">
<title>GoSosmed — Masukkan PIN</title>
<style>
:root{--bg:#070409;--panel:#160c20;--border:rgba(255,170,130,.18);--ember:#ff7a2f;--txt:#fff7f2;--muted:#b6a6b0;--err:#ef4444}
*{box-sizing:border-box;margin:0;padding:0}
body{background:var(--bg);color:var(--txt);font-family:-apple-system,BlinkMacSystemFont,"Segoe UI",Roboto,sans-serif;
min-height:100vh;display:flex;align-items:center;justify-content:center;padding:20px}
.card{background:var(--panel);border:1px solid var(--border);border-radius:18px;padding:28px 24px;width:100%;max-width:360px;
box-shadow:0 24px 60px rgba(0,0,0,.8);text-align:center}
.logo{width:44px;height:44px;margin:0 auto 14px;border-radius:12px;
background:linear-gradient(135deg,#ff7a2f,#ff5a1f);display:flex;align-items:center;justify-content:center;
font-weight:800;font-size:22px;color:#0c0612}
h1{font-size:1.05rem;margin-bottom:6px}
p{font-size:.8rem;color:var(--muted);line-height:1.5;margin-bottom:18px}
.err{color:var(--err);font-size:.78rem;margin-bottom:12px;font-weight:600}
input{width:100%;background:#09040e;border:1px solid var(--border);color:var(--txt);
font-size:1.6rem;letter-spacing:.5em;text-align:center;padding:14px 10px;border-radius:12px;
font-family:ui-monospace,monospace;outline:none}
input:focus{border-color:var(--ember);box-shadow:0 0 0 3px rgba(255,122,47,.15)}
button{width:100%;margin-top:14px;background:linear-gradient(135deg,#ff7a2f,#ff5a1f);color:#070409;
border:none;padding:13px;border-radius:12px;font-size:.92rem;font-weight:700;cursor:pointer}
button:active{transform:translateY(1px)}
.hint{margin-top:16px;font-size:.7rem;color:var(--muted);line-height:1.6}
</style></head><body>
<div class="card">
  <div class="logo">G</div>
  <h1>GoSosmed Remote Controller</h1>
  <p>Masukkan PIN 6 digit yang tampil di layar HP.</p>
  ${if (wrong) """<div class="err">PIN salah. Coba lagi.</div>""" else ""}
  <form method="GET" action="/unlock" autocomplete="off">
    <input name="pin" inputmode="numeric" pattern="[0-9]{6}" maxlength="6"
           placeholder="••••••" autofocus required>
    <button type="submit">Buka</button>
  </form>
  <div class="hint">PIN berubah setiap kali Remote Controller dinyalakan ulang.
  ${if (attempts > 0) "Percobaan gagal: $attempts" else ""}</div>
</div>
</body></html>"""
        val body = html.toByteArray(Charsets.UTF_8)
        val status = if (wrong) "401 Unauthorized" else "200 OK"
        output.write(
            ("HTTP/1.1 $status\r\nContent-Type: text/html; charset=utf-8\r\n" +
             "Cache-Control: no-store\r\n" +
             "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray(Charsets.UTF_8)
        )
        output.write(body)
        output.flush()
    }

    fun broadcastBinary(data: ByteArray, droppable: Boolean = true) {
        if (!running || clientSockets.isEmpty()) return
        val frame = encodeWsFrame(data, isBinary = true)
        for (client in clientSockets) {
            client.sendRaw(frame, droppable = droppable)
        }
    }

    fun broadcastText(text: String) {
        if (!running || clientSockets.isEmpty()) return
        val frame = encodeWsFrame(text.toByteArray(Charsets.UTF_8), isBinary = false)
        for (client in clientSockets) {
            client.sendRaw(frame)
        }
    }

    private fun handleClient(socket: Socket, context: Context?) {
        try {
            val rawInput = socket.getInputStream()
            val input = java.io.BufferedInputStream(rawInput, 65536)
            val output = socket.getOutputStream()

            fun readHttpHeaderLine(): String? {
                val sb = java.lang.StringBuilder()
                var prev = -1
                var readCount = 0
                while (true) {
                    val b = input.read()
                    if (b == -1) {
                        if (readCount == 0) return null
                        break
                    }
                    readCount++
                    if (readCount > 8192) return null
                    if (b == '\n'.code) {
                        if (prev == '\r'.code && sb.isNotEmpty()) {
                            sb.setLength(sb.length - 1)
                        }
                        break
                    }
                    sb.append(b.toChar())
                    prev = b
                }
                return sb.toString()
            }

            val requestLine = readHttpHeaderLine() ?: return socket.close()
            val headers = mutableMapOf<String, String>()
            var headerCount = 0
            while (true) {
                val line = readHttpHeaderLine() ?: break
                if (line.isEmpty()) break
                if (++headerCount > 64) {
                    socket.close()
                    return
                }
                val idx = line.indexOf(':')
                if (idx > 0) {
                    val k = line.substring(0, idx).trim().lowercase()
                    val v = line.substring(idx + 1).trim()
                    headers[k] = v
                }
            }

            if (requestLine.startsWith("OPTIONS ")) {
                val corsHeader = "HTTP/1.1 204 No Content\r\n" +
                                 "Access-Control-Allow-Origin: *\r\n" +
                                 "Access-Control-Allow-Methods: GET, POST, OPTIONS\r\n" +
                                 "Access-Control-Allow-Headers: Content-Type, Content-Length\r\n" +
                                 "Connection: close\r\n\r\n"
                output.write(corsHeader.toByteArray(Charsets.UTF_8))
                output.flush()
                socket.close()
                return
            }

            val isWsUpgrade = headers["upgrade"]?.equals("websocket", ignoreCase = true) == true
            val clientIp = try { socket.inetAddress.hostAddress ?: "?" } catch (_: Exception) { "?" }

            // ---- Access control -------------------------------------------
            // Every request (page AND websocket) must present a valid session
            // token. Without this, any device on the same Wi-Fi can watch the
            // screen and inject taps.
            val rawPath = requestLine.split(' ').getOrElse(1) { "/" }.substringBefore('?')
            val token = extractToken(headers, requestLine)

            if (rawPath == "/unlock" || rawPath == "/auth") {
                handlePinSubmit(socket, output, headers, requestLine, clientIp)
                return
            }

            // When the user explicitly disabled the PIN, skip the gate entirely.
            // The UI warns loudly that this exposes the device to the whole LAN.
            if (pinRequired && !isValidToken(token)) {
                if (isWsUpgrade) {
                    // WebSocket cannot render a login page: reject clearly.
                    val body = "Unauthorized".toByteArray()
                    output.write(
                        ("HTTP/1.1 401 Unauthorized\r\n" +
                         "Content-Type: text/plain\r\n" +
                         "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    output.write(body)
                    output.flush()
                    socket.close()
                    return
                }
                serveLoginPage(output, clientIp)
                socket.close()
                return
            }

            if (!originAllowed(headers)) {
                Log.w(TAG, "WebSocket ditolak: Origin tidak cocok (${headers["origin"]})")
                val body = "Forbidden origin".toByteArray()
                output.write(
                    ("HTTP/1.1 403 Forbidden\r\n" +
                     "Content-Type: text/plain\r\n" +
                     "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
                )
                output.write(body)
                output.flush()
                socket.close()
                return
            }

            if (isWsUpgrade) {
                if (clientSockets.size >= MAX_CLIENTS) {
                    Log.w(TAG, "Klien ditolak: batas $MAX_CLIENTS koneksi tercapai")
                    val body = "Too many clients".toByteArray()
                    output.write(
                        ("HTTP/1.1 503 Service Unavailable\r\n" +
                         "Content-Type: text/plain\r\n" +
                         "Content-Length: ${body.size}\r\nConnection: close\r\n\r\n").toByteArray()
                    )
                    output.write(body)
                    output.flush()
                    socket.close()
                    return
                }
                val wsKey = headers["sec-websocket-key"] ?: return socket.close()
                val acceptKey = computeWsAccept(wsKey)
                val response = "HTTP/1.1 101 Switching Protocols\r\n" +
                        "Upgrade: websocket\r\n" +
                        "Connection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $acceptKey\r\n\r\n"
                output.write(response.toByteArray(Charsets.UTF_8))
                output.flush()
                // Clear short HTTP header timeout once upgraded to long-lived WebSocket
                try { socket.soTimeout = 0 } catch (_: Exception) {}

                val wsClient = WebSocketClient(socket, output)
                clientSockets.add(wsClient)
                touchActivity()
                notifyFallbackLoop()
                notifyStateChanged()
                AgentForegroundService.instance?.bumpPowerLease("local_web_ws_open")
                CaptureService.instance?.updateWakeLock()

                // Immediately send status info to client
                try {
                    val defaultIme = try {
                        android.provider.Settings.Secure.getString(context?.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
                    } catch (_: Exception) { "" }
                    val imeName = when {
                        defaultIme.contains("latin", ignoreCase = true) || defaultIme.contains("gboard", ignoreCase = true) -> "Gboard"
                        defaultIme.contains("adbkeyboard", ignoreCase = true) -> "ADB Keyboard"
                        defaultIme.contains("stf", ignoreCase = true) -> "STF Keyboard"
                        defaultIme.contains("swiftkey", ignoreCase = true) -> "SwiftKey"
                        defaultIme.contains("samsung", ignoreCase = true) -> "Samsung Keyboard"
                        defaultIme.contains("xm", ignoreCase = true) -> "Xiaomi Keyboard"
                        else -> defaultIme.substringAfterLast('.').ifBlank { "System Keyboard" }
                    }
                    val statusObj = org.json.JSONObject().apply {
                        put("type", "status")
                        put("captureActive", CaptureService.instance != null)
                        put("model", android.os.Build.MODEL)
                        put("manufacturer", android.os.Build.MANUFACTURER)
                        put("activeIme", defaultIme)
                        put("activeImeName", imeName)
                        codec?.let { put("codec", it) }
                    }
                    wsClient.sendRaw(encodeWsFrame(statusObj.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                } catch (_: Exception) {}

                // Immediately send cached SPS/PPS config to newly connected client
                val config = cachedConfig
                if (config != null) {
                    val frame = encodeWsFrame(config, isBinary = true)
                    wsClient.sendRaw(frame)
                }

                // Request keyframe or provide instant snapshot fallback if MediaProjection not active
                if (CaptureService.instance != null) {
                    CaptureService.instance?.onClientConnected()
                } else if (com.gososmed.agent.AgentAccessibilityService.isServiceAlive()) {
                    kotlin.concurrent.thread(name = "goso-initial-snapshot", isDaemon = true) {
                        try {
                            val snap = com.gososmed.agent.AgentAccessibilityService.instance?.takeScreenshotRawBytes(
                                scale = 0.5f, format = "jpeg", quality = 70
                            )
                            if (snap?.bytes != null && !wsClient.isClosed) {
                                val jpegMsg = ByteArray(1 + snap.bytes.size).apply {
                                    this[0] = 0x01.toByte() // MSG_JPEG
                                    System.arraycopy(snap.bytes, 0, this, 1, snap.bytes.size)
                                }
                                wsClient.sendRaw(encodeWsFrame(jpegMsg, isBinary = true))
                            }
                        } catch (_: Exception) {}
                    }
                }
                handleWebSocketConnection(wsClient, input, context)
            } else {
                if (rawPath == "/api/ime") {
                    val defaultIme = try {
                        android.provider.Settings.Secure.getString(context?.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
                    } catch (_: Exception) { "" }
                    val imm = context?.getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
                    val allImes = imm?.inputMethodList?.map { it.id } ?: emptyList()
                    val imeName = friendlyImeName(defaultIme)
                    val registered = context?.let {
                        com.gososmed.agent.input.GoSosmedInputMethodService.isRegistered(it)
                    } ?: false
                    val json = org.json.JSONObject().apply {
                        put("ok", true)
                        put("default_ime", defaultIme)
                        put("default_ime_name", imeName)
                        put("gososmed_ime_registered", registered)
                        put("all_imes", org.json.JSONArray(allImes))
                    }
                    val jsonBytes = json.toString().toByteArray(Charsets.UTF_8)
                    output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${jsonBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                    output.write(jsonBytes)
                    output.flush()
                    socket.close()
                    return
                }

                if (rawPath == "/api/files") {
                    val fullUrl = requestLine.split(' ').getOrElse(1) { "/" }
                    val query = fullUrl.substringAfter('?', "")
                    val dirParam = query.split('&').find { it.startsWith("dir=") }?.substringAfter("dir=")?.let {
                        try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null }
                    } ?: "/sdcard/DCIM/Camera"
                    if (!isAllowedStoragePath(dirParam)) {
                        val errBytes = """{"ok":false,"error":"path_not_allowed"}""".toByteArray(Charsets.UTF_8)
                        output.write("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${errBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                        output.write(errBytes)
                        output.flush()
                        socket.close()
                        return
                    }
                    val dir = java.io.File(dirParam)
                    val arr = getDirectoryFiles(dir, context)
                    val json = org.json.JSONObject().apply {
                        put("ok", true)
                        put("dir", dir.absolutePath)
                        put("files", arr)
                    }
                    val jsonBytes = json.toString().toByteArray(Charsets.UTF_8)
                    output.write("HTTP/1.1 200 OK\r\nContent-Type: application/json; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${jsonBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                    output.write(jsonBytes)
                    output.flush()
                    socket.close()
                    return
                }
                if (rawPath == "/api/download" || rawPath == "/api/preview") {
                    val fullUrl = requestLine.split(' ').getOrElse(1) { "/" }
                    val query = fullUrl.substringAfter('?', "")
                    val filePath = query.split('&').find { it.startsWith("path=") }?.substringAfter("path=")?.let {
                        try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null }
                    }
                    if (filePath == null || !isAllowedStoragePath(filePath)) {
                        val msg = "Forbidden".toByteArray()
                        output.write("HTTP/1.1 403 Forbidden\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(msg)
                        output.flush()
                        socket.close()
                        return
                    }
                    val file = java.io.File(filePath)
                    if (file.exists() && file.isFile) {
                        val ext = file.extension.lowercase()
                        val contentType = when (ext) {
                            "mp4" -> "video/mp4"
                            "mov" -> "video/quicktime"
                            "mkv" -> "video/x-matroska"
                            "webm" -> "video/webm"
                            "jpg", "jpeg" -> "image/jpeg"
                            "png" -> "image/png"
                            "webp" -> "image/webp"
                            "gif" -> "image/gif"
                            else -> "application/octet-stream"
                        }
                        val isPreview = rawPath == "/api/preview" || query.contains("preview=1")
                        val safeName = sanitizeDownloadFilename(file.name)
                        val disp = if (isPreview) "inline" else "attachment; filename=\"$safeName\""
                        val fileLen = file.length()
                        val parsedRange = parseHttpRange(headers["range"], fileLen)

                        if (parsedRange != null && parsedRange.isEmpty()) {
                            val h416 = "HTTP/1.1 416 Range Not Satisfiable\r\n" +
                                       "Content-Range: bytes */$fileLen\r\n" +
                                       "Accept-Ranges: bytes\r\n" +
                                       "Content-Length: 0\r\n" +
                                       "Connection: close\r\n\r\n"
                            output.write(h416.toByteArray(Charsets.UTF_8))
                        } else if (parsedRange != null) {
                            val start = parsedRange.first
                            val end = parsedRange.last
                            val partLen = end - start + 1L
                            val header = "HTTP/1.1 206 Partial Content\r\n" +
                                         "Content-Type: $contentType\r\n" +
                                         "Content-Disposition: $disp\r\n" +
                                         "Content-Range: bytes $start-$end/$fileLen\r\n" +
                                         "Content-Length: $partLen\r\n" +
                                         "Access-Control-Allow-Origin: *\r\n" +
                                         "Accept-Ranges: bytes\r\n" +
                                         "Cache-Control: private, no-store\r\n" +
                                         "Connection: close\r\n\r\n"
                            output.write(header.toByteArray(Charsets.UTF_8))
                            java.io.RandomAccessFile(file, "r").use { raf ->
                                raf.seek(start)
                                val buf = ByteArray(65536)
                                var remaining = partLen
                                while (remaining > 0L) {
                                    val toRead = minOf(buf.size.toLong(), remaining).toInt()
                                    val r = raf.read(buf, 0, toRead)
                                    if (r <= 0) break
                                    output.write(buf, 0, r)
                                    remaining -= r
                                }
                            }
                        } else {
                            val header = "HTTP/1.1 200 OK\r\n" +
                                         "Content-Type: $contentType\r\n" +
                                         "Content-Disposition: $disp\r\n" +
                                         "Content-Length: $fileLen\r\n" +
                                         "Access-Control-Allow-Origin: *\r\n" +
                                         "Accept-Ranges: bytes\r\n" +
                                         "Cache-Control: private, no-store\r\n" +
                                         "Connection: close\r\n\r\n"
                            output.write(header.toByteArray(Charsets.UTF_8))
                            file.inputStream().use { it.copyTo(output) }
                        }
                    } else {
                        val msg = "File not found".toByteArray()
                        output.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray())
                        output.write(msg)
                    }
                    output.flush()
                    socket.close()
                    return
                }

                if (rawPath == "/api/delete") {
                    if (!requestLine.startsWith("POST ")) {
                        val errBytes = """{"ok":false,"error":"method_not_allowed"}""".toByteArray(Charsets.UTF_8)
                        output.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Type: application/json; charset=utf-8\r\nAllow: POST\r\nContent-Length: ${errBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                        output.write(errBytes)
                        output.flush()
                        socket.close()
                        return
                    }
                    val fullUrl = requestLine.split(' ').getOrElse(1) { "/" }
                    val query = fullUrl.substringAfter('?', "")
                    val filePath = query.split('&').find { it.startsWith("path=") }?.substringAfter("path=")?.let {
                        try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null }
                    }
                    var deleted = false
                    if (!filePath.isNullOrBlank() && isAllowedStoragePath(filePath)) {
                        val file = java.io.File(filePath)
                        try {
                            if (file.exists()) {
                                deleted = if (file.isDirectory) file.deleteRecursively() else file.delete()
                            }
                        } catch (_: Exception) {}

                        // Fallback ke Privileged Shell (Wireless ADB UID 2000) jika dibatasi Scoped Storage Android 11+
                        if (!deleted) {
                            val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get()
                            if (shell.status().available) {
                                val res = shell.exec("rm -rf ${shellQuote(filePath)}")
                                deleted = res.failure == null && res.ok && !file.exists()
                            }
                        }

                        // Sinkronkan penghapusan ke MediaStore Android
                        if (context != null) {
                            try {
                                val uri = android.provider.MediaStore.Files.getContentUri("external")
                                context.contentResolver.delete(uri, "_data=?", arrayOf(filePath))
                            } catch (_: Exception) {}
                            android.media.MediaScannerConnection.scanFile(context, arrayOf(filePath), null) { _, _ -> }
                        }
                    }

                    val json = org.json.JSONObject().apply {
                        put("ok", deleted)
                        put("path", filePath ?: "")
                        if (!deleted) put("error", "Gagal menghapus berkas (izin dibatasi OS Android)")
                    }
                    val jsonBytes = json.toString().toByteArray(Charsets.UTF_8)
                    val status = if (deleted) "200 OK" else "403 Forbidden"
                    output.write("HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${jsonBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                    output.write(jsonBytes)
                    output.flush()
                    socket.close()
                    return
                }

                if (rawPath == "/api/upload") {
                    if (!requestLine.startsWith("POST ")) {
                        val errBytes = """{"ok":false,"error":"method_not_allowed"}""".toByteArray(Charsets.UTF_8)
                        output.write("HTTP/1.1 405 Method Not Allowed\r\nContent-Type: application/json; charset=utf-8\r\nAllow: POST\r\nContent-Length: ${errBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                        output.write(errBytes)
                        output.flush()
                        socket.close()
                        return
                    }
                    val fullUrl = requestLine.split(' ').getOrElse(1) { "/" }
                    val query = fullUrl.substringAfter('?', "")
                    val rawFilename = query.split('&').find { it.startsWith("filename=") }?.substringAfter("filename=")?.let {
                        try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null }
                    } ?: "upload_${System.currentTimeMillis()}.bin"
                    val filename = sanitizeUploadFilename(rawFilename)
                    val dirParam = query.split('&').find { it.startsWith("dir=") }?.substringAfter("dir=")?.let {
                        try { java.net.URLDecoder.decode(it, "UTF-8") } catch (_: Exception) { null }
                    } ?: "/sdcard/DCIM/Camera"
                    val contentLength = headers["content-length"]?.toLongOrNull() ?: 0L
                    if (filename == null || !isAllowedStoragePath(dirParam) || contentLength < 0L) {
                        val errBytes = """{"ok":false,"error":"invalid_upload_target"}""".toByteArray(Charsets.UTF_8)
                        output.write("HTTP/1.1 403 Forbidden\r\nContent-Type: application/json; charset=utf-8\r\nContent-Length: ${errBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                        output.write(errBytes)
                        output.flush()
                        socket.close()
                        return
                    }

                    val cacheDir = context?.cacheDir ?: java.io.File(dirParam).apply { mkdirs() }
                    val tempFile = java.io.File.createTempFile("goso_up_", ".bin", cacheDir)
                    var readError: String? = null
                    var writeOk = false
                    val dir = java.io.File(dirParam)
                    val targetFile = java.io.File(dir, filename)
                    try {
                        try {
                            java.io.FileOutputStream(tempFile).use { fos ->
                                val buf = ByteArray(65536)
                                var remaining = contentLength
                                while (remaining > 0) {
                                     val toRead = Math.min(buf.size.toLong(), remaining).toInt()
                                     val r = input.read(buf, 0, toRead)
                                    if (r < 0) {
                                        readError = "Stream upload terputus sebelum selesai"
                                        break
                                    }
                                     fos.write(buf, 0, r)
                                     remaining -= r
                                 }
                                 fos.flush()
                             }
                        } catch (e: Exception) {
                            readError = e.message
                        }

                        if (readError == null) {
                            try {
                                dir.mkdirs()
                                tempFile.copyTo(targetFile, overwrite = true)
                                writeOk = targetFile.exists() && (contentLength <= 0 || targetFile.length() == tempFile.length())
                            } catch (_: Exception) {}

                            if (!writeOk) {
                                val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get()
                                if (shell.status().available) {
                                    val qTmp = shellQuote(tempFile.absolutePath)
                                    val qTarget = shellQuote(targetFile.absolutePath)
                                    val qDir = shellQuote(dir.absolutePath)
                                    shell.exec("mkdir -p $qDir")
                                    val cpRes = shell.exec("cp $qTmp $qTarget && chmod 664 $qTarget")
                                    writeOk = cpRes.failure == null && cpRes.ok && targetFile.exists()
                                }
                            }

                            if (!writeOk && context != null) {
                                try {
                                    val resolver = context.contentResolver
                                    val relPath = dirParam.removePrefix("/sdcard/").removePrefix("/storage/emulated/0/")
                                    val values = android.content.ContentValues().apply {
                                        put(android.provider.MediaStore.MediaColumns.DISPLAY_NAME, filename)
                                        put(android.provider.MediaStore.MediaColumns.RELATIVE_PATH, relPath)
                                    }
                                    val uri = resolver.insert(android.provider.MediaStore.Files.getContentUri("external"), values)
                                    if (uri != null) {
                                        resolver.openOutputStream(uri)?.use { os ->
                                            tempFile.inputStream().use { it.copyTo(os) }
                                        }
                                        writeOk = true
                                    }
                                } catch (_: Exception) {}
                            }

                            if (writeOk && context != null) {
                                android.media.MediaScannerConnection.scanFile(context, arrayOf(targetFile.absolutePath), null) { _, _ -> }
                            }
                        }
                    } finally {
                        tempFile.delete()
                    }

                     val json = org.json.JSONObject().apply {
                        put("ok", writeOk)
                         put("path", targetFile.absolutePath)
                         put("filename", filename)
                        put("size", if (writeOk) targetFile.length() else 0L)
                        if (!writeOk) put("error", readError ?: "Izin penyimpanan Android menolak penulisan ke $dirParam")
                     }
                     val jsonBytes = json.toString().toByteArray(Charsets.UTF_8)
                    val status = if (writeOk) "200 OK" else "500 Internal Server Error"
                    output.write("HTTP/1.1 $status\r\nContent-Type: application/json; charset=utf-8\r\nAccess-Control-Allow-Origin: *\r\nContent-Length: ${jsonBytes.size}\r\nConnection: close\r\n\r\n".toByteArray(Charsets.UTF_8))
                     output.write(jsonBytes)
                     output.flush()
                     socket.close()
                     return
                 }
                // Static assets router
                if (rawPath.contains("..")) {
                    val msg = "Not Found".toByteArray()
                    output.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    output.write(msg)
                    output.flush()
                    socket.close()
                    return
                }

                val target = when (rawPath) {
                    "/", "/index.html" -> "html/index.html"
                    else -> "html" + (if (rawPath.startsWith("/")) rawPath else "/$rawPath")
                }

                val mime = when {
                    target.endsWith(".html") -> "text/html; charset=utf-8"
                    target.endsWith(".js")   -> "application/javascript; charset=utf-8"
                    target.endsWith(".css")  -> "text/css; charset=utf-8"
                    target.endsWith(".png")  -> "image/png"
                    target.endsWith(".svg")  -> "image/svg+xml"
                    else -> "application/octet-stream"
                }

                val body = try { context?.assets?.open(target)?.use { it.readBytes() } } catch (_: Exception) { null }
                if (body != null) {
                    val header = "HTTP/1.1 200 OK\r\nContent-Type: $mime\r\nCache-Control: no-cache, no-store, must-revalidate\r\nPragma: no-cache\r\nContent-Length: ${body.size}\r\nConnection: close\r\n\r\n"
                    output.write(header.toByteArray(Charsets.UTF_8))
                    output.write(body)
                } else {
                    val msg = "Not Found".toByteArray()
                    output.write("HTTP/1.1 404 Not Found\r\nContent-Length: ${msg.size}\r\nConnection: close\r\n\r\n".toByteArray())
                    output.write(msg)
                }
                output.flush()
                socket.close()
            }
        } catch (e: Exception) {
            try { socket.close() } catch (_: Exception) {}
        }
    }

    private fun handleWebSocketConnection(client: WebSocketClient, input: InputStream, context: Context?) {
        try {
            while (running && !client.isClosed) {
                val b0 = input.read()
                if (b0 == -1) break
                val b1 = input.read()
                if (b1 == -1) break

                val opcode = b0 and 0x0F
                if (opcode == 0x08) { // Connection Close
                    break
                }

                val isMasked = (b1 and 0x80) != 0
                var payloadLen = (b1 and 0x7F).toLong()
                if (payloadLen == 126L) {
                    val p0 = input.read()
                    val p1 = input.read()
                    if (p0 == -1 || p1 == -1) break
                    payloadLen = ((p0 shl 8) or p1).toLong()
                } else if (payloadLen == 127L) {
                    payloadLen = 0L
                    var eof = false
                    for (i in 0 until 8) {
                        val b = input.read()
                        if (b == -1) {
                            eof = true
                            break
                        }
                        payloadLen = (payloadLen shl 8) or (b.toLong() and 0xFF)
                    }
                    if (eof) break
                }

                if (!isValidWsFrameLength(payloadLen)) break

                val mask = ByteArray(4)
                if (isMasked) {
                    var readMask = 0
                    while (readMask < 4) {
                        val r = input.read(mask, readMask, 4 - readMask)
                        if (r <= 0) break
                        readMask += r
                    }
                    if (readMask < 4) break
                }

                val payload = ByteArray(payloadLen.toInt())
                var totalRead = 0
                while (totalRead < payload.size) {
                    val r = input.read(payload, totalRead, payload.size - totalRead)
                    if (r <= 0) break
                    totalRead += r
                }
                if (totalRead < payload.size) break

                if (isMasked) {
                    for (i in payload.indices) {
                        payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
                    }
                }

                if (opcode == 0x01) { // Text message (command)
                    val cmdStr = String(payload, Charsets.UTF_8).trim()
                    if (cmdStr.startsWith("{")) {
                        try {
                            val json = org.json.JSONObject(cmdStr)
                            val cmd = json.optString("cmd", "")
                            when (cmd) {
                                "tap" -> {
                                    val x = json.optInt("x", -1)
                                    val y = json.optInt("y", -1)
                                    RemoteControlManager.handleCommand("tap:$x,$y")
                                }
                                "swipe" -> {
                                    val x1 = json.optInt("x1", -1)
                                    val y1 = json.optInt("y1", -1)
                                    val x2 = json.optInt("x2", -1)
                                    val y2 = json.optInt("y2", -1)
                                    val dur = json.optLong("duration", 200L)
                                    RemoteControlManager.handleCommand("swipe:$x1,$y1,$x2,$y2,$dur")
                                }
                                "back" -> RemoteControlManager.handleCommand("back")
                                "home" -> RemoteControlManager.handleCommand("home")
                                "recents" -> RemoteControlManager.handleCommand("recents")
                                "wake" -> RemoteControlManager.handleCommand("wake")
                                "power", "lock" -> RemoteControlManager.handleCommand("power")
                                "volume_up", "volup" -> RemoteControlManager.handleCommand("volume_up")
                                "volume_down", "voldown" -> RemoteControlManager.handleCommand("volume_down")
                                "rotate" -> RemoteControlManager.handleCommand("rotate")
                                "key", "keyevent" -> {
                                    val code = json.optInt("code", json.optInt("key", -1))
                                    if (code > 0) RemoteControlManager.handleCommand("key:$code")
                                }
                                "requestKeyFrame" -> {
                                    if (CaptureService.instance != null) {
                                        CaptureService.instance?.requestKeyFrame()
                                    } else if (com.gososmed.agent.AgentAccessibilityService.isServiceAlive()) {
                                        kotlin.concurrent.thread(name = "goso-req-snapshot", isDaemon = true) {
                                            try {
                                                val snap = com.gososmed.agent.AgentAccessibilityService.instance?.takeScreenshotRawBytes(
                                                    scale = 0.5f, format = "jpeg", quality = 70
                                                )
                                                if (snap?.bytes != null && !client.isClosed) {
                                                    val jpegMsg = ByteArray(1 + snap.bytes.size).apply {
                                                        this[0] = 0x01.toByte()
                                                        System.arraycopy(snap.bytes, 0, this, 1, snap.bytes.size)
                                                    }
                                                    client.sendRaw(encodeWsFrame(jpegMsg, isBinary = true))
                                                }
                                            } catch (_: Exception) {}
                                        }
                                    }
                                }
                                "setCodec" -> {
                                    val mime = json.optString("mime", "video/avc")
                                    CaptureService.instance?.requestCodecFallback(mime)
                                }
                                "setResolution" -> {
                                    val width = json.optInt("width", 720)
                                    val kbps = json.optInt("kbps", 2500)
                                    val fps = json.optInt("fps", 30)
                                    CaptureService.instance?.setStreamConfig(width, kbps, fps)
                                    CaptureService.instance?.requestKeyFrame()
                                }
                                "setText" -> RemoteControlManager.handleCommand("text:${json.optString("text")}")
                                "startAudio" -> CaptureService.instance?.setAudioEnabled(true)
                                "stopAudio" -> CaptureService.instance?.setAudioEnabled(false)
                                "maestroType", "typeUnicode" -> {
                                    val text = json.optString("text", "")
                                    RemoteControlManager.handleCommand("maestro_type:$text")
                                }
                                "getIme" -> {
                                    val defaultIme = try {
                                        android.provider.Settings.Secure.getString(context?.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
                                    } catch (_: Exception) { "" }
                                    val imeName = friendlyImeName(defaultIme)
                                    val resp = org.json.JSONObject().apply {
                                        put("type", "imeStatus")
                                        put("ok", true)
                                        put("default_ime", defaultIme)
                                        put("default_ime_name", imeName)
                                    }
                                    client.sendRaw(encodeWsFrame(resp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                }
                                "enableIme", "disableIme", "setGoSosmedIme" -> {
                                    val ok = when (cmd) {
                                        "enableIme" -> com.gososmed.agent.input.GoSosmedInputMethodService.enableViaShell()
                                        "disableIme" -> context?.let {
                                            com.gososmed.agent.input.GoSosmedInputMethodService.disableViaShell(it)
                                        } ?: false
                                        else -> context?.let {
                                            val active = json.optBoolean("active", true)
                                            com.gososmed.agent.input.GoSosmedInputMethodService.setActiveViaShell(it, active)
                                        } ?: false
                                    }
                                    val defaultIme = try {
                                        android.provider.Settings.Secure.getString(context?.contentResolver, android.provider.Settings.Secure.DEFAULT_INPUT_METHOD) ?: ""
                                    } catch (_: Exception) { "" }
                                    val resp = org.json.JSONObject().apply {
                                        put("type", "imeStatus")
                                        put("ok", ok)
                                        put("default_ime", defaultIme)
                                        put("default_ime_name", friendlyImeName(defaultIme))
                                    }
                                    client.sendRaw(encodeWsFrame(resp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                }
                                "listFiles" -> {
                                    val dirPath = json.optString("dir", "/sdcard/DCIM/Camera")
                                    if (!isAllowedStoragePath(dirPath)) {
                                        val errResp = org.json.JSONObject().apply {
                                            put("type", "fileList")
                                            put("ok", false)
                                            put("error", "path_not_allowed")
                                        }
                                        client.sendRaw(encodeWsFrame(errResp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                    } else {
                                        val targetDir = java.io.File(dirPath)
                                        val arr = getDirectoryFiles(targetDir, context)
                                        val listResp = org.json.JSONObject().apply {
                                            put("type", "fileList")
                                            put("ok", true)
                                            put("dir", targetDir.absolutePath)
                                            put("files", arr)
                                        }
                                        client.sendRaw(encodeWsFrame(listResp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                    }
                                }
                                "uploadFile" -> {
                                    val filename = sanitizeUploadFilename(json.optString("filename", "file_${System.currentTimeMillis()}.bin"))
                                    val dir = json.optString("dir", "/sdcard/DCIM/Camera")
                                    val base64 = json.optString("data", "")
                                    if (filename == null || !isAllowedStoragePath(dir) || base64.length > MAX_WS_UPLOAD_BASE64_CHARS) {
                                        val errResp = org.json.JSONObject().apply {
                                            put("type", "uploadResult")
                                            put("ok", false)
                                            put("error", "invalid_upload_request")
                                        }
                                        client.sendRaw(encodeWsFrame(errResp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                    } else if (base64.isNotEmpty()) {
                                        kotlin.concurrent.thread(name = "goso-upload", isDaemon = true) {
                                            try {
                                                val targetDir = java.io.File(dir).apply { mkdirs() }
                                                val targetFile = java.io.File(targetDir, filename)
                                                val bytes = android.util.Base64.decode(base64, android.util.Base64.DEFAULT)
                                                targetFile.writeBytes(bytes)
                                                val appContext = context ?: com.gososmed.agent.AgentAccessibilityService.getAppContext()
                                                if (appContext != null) {
                                                    android.media.MediaScannerConnection.scanFile(appContext, arrayOf(targetFile.absolutePath), null) { p: String?, uri: android.net.Uri? ->
                                                        val resp = org.json.JSONObject().apply {
                                                            put("type", "uploadResult")
                                                            put("ok", true)
                                                            put("filename", filename)
                                                            put("path", p ?: targetFile.absolutePath)
                                                            put("uri", uri?.toString())
                                                            put("size", bytes.size)
                                                        }
                                                        client.sendRaw(encodeWsFrame(resp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                                    }
                                                } else {
                                                    val resp = org.json.JSONObject().apply {
                                                        put("type", "uploadResult")
                                                        put("ok", true)
                                                        put("filename", filename)
                                                        put("path", targetFile.absolutePath)
                                                        put("size", bytes.size)
                                                    }
                                                    client.sendRaw(encodeWsFrame(resp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                                }
                                            } catch (t: Throwable) {
                                                val errResp = org.json.JSONObject().apply {
                                                    put("type", "uploadResult")
                                                    put("ok", false)
                                                    put("error", t.message ?: "Upload failed")
                                                }
                                                client.sendRaw(encodeWsFrame(errResp.toString().toByteArray(Charsets.UTF_8), isBinary = false))
                                            }
                                        }
                                    }
                                }
                                else -> RemoteControlManager.handleCommand(cmd)
                            }
                        } catch (_: Exception) {}
                    } else if (cmdStr.startsWith("audio:")) {
                        val on = cmdStr.substringAfter("audio:").trim() == "1"
                        CaptureService.instance?.setAudioEnabled(on)
                    } else {
                        RemoteControlManager.handleCommand(cmdStr)
                    }
                }
            }
        } catch (_: Exception) {
        } finally {
            client.close()
            clientSockets.remove(client)
            touchActivity()
            notifyFallbackLoop()
            notifyStateChanged()
            if (clientSockets.isEmpty()) {
                CaptureService.instance?.setAudioEnabled(false)
            }
            CaptureService.instance?.updateWakeLock()
        }
    }

    internal data class QueuedFrame(val data: ByteArray, val droppable: Boolean)

    internal class BoundedFrameQueue(private val maxSize: Int = 4) {
        private val lock = Object()
        private val queue = ArrayDeque<QueuedFrame>()
        private var closed = false

        fun enqueue(data: ByteArray, droppable: Boolean): Boolean {
            synchronized(lock) {
                if (closed) return false
                if (queue.size >= maxSize) {
                    val dropIdx = queue.indexOfFirst { it.droppable }
                    if (dropIdx >= 0) {
                        queue.removeAt(dropIdx)
                    } else {
                        return false
                    }
                }
                queue.addLast(QueuedFrame(data, droppable))
                lock.notifyAll()
                return true
            }
        }

        @Throws(InterruptedException::class)
        fun take(): QueuedFrame {
            synchronized(lock) {
                while (queue.isEmpty()) {
                    if (closed) throw InterruptedException("queue closed")
                    lock.wait()
                }
                return queue.removeFirst()
            }
        }

        fun close() {
            synchronized(lock) {
                closed = true
                queue.clear()
                lock.notifyAll()
            }
        }
    }

    private class WebSocketClient(private val socket: Socket, private val output: OutputStream) {
        @Volatile var isClosed = false
            private set
        private val sendQueue = BoundedFrameQueue(maxSize = 16)
        private val writerThread = thread(name = "goso-ws-writer", isDaemon = true) {
            try {
                while (!isClosed && !Thread.currentThread().isInterrupted) {
                    val frame = sendQueue.take()
                    output.write(frame.data)
                    output.flush()
                }
            } catch (_: InterruptedException) {
            } catch (_: Exception) {
            } finally {
                close()
            }
        }

        fun sendRaw(bytes: ByteArray, droppable: Boolean = false) {
            if (isClosed) return
            sendQueue.enqueue(bytes, droppable)
        }

        fun close() {
            if (isClosed) return
            isClosed = true
            sendQueue.close()
            writerThread.interrupt()
            try { socket.close() } catch (_: Exception) {}
        }
    }

    internal fun isValidWsFrameLength(payloadLen: Long): Boolean {
        return payloadLen in 0L..MAX_WS_PAYLOAD_BYTES
    }

    internal fun sanitizeUploadFilename(rawName: String): String? {
        val trimmed = rawName.trim()
        if (trimmed.isEmpty() || '\u0000' in trimmed) return null
        val normalized = trimmed.replace('\\', '/')
        val leaf = normalized.substringAfterLast('/').trim()
        if (leaf.isEmpty() || leaf == "." || leaf == "..") return null
        return leaf
    }

    internal fun isAllowedStoragePath(rawPath: String): Boolean {
        val trimmed = rawPath.trim()
        if (trimmed.isEmpty() || '\u0000' in trimmed) return false
        val slashNormalized = trimmed.replace('\\', '/')
        if (!slashNormalized.startsWith("/")) return false

        val resolvedSegments = ArrayDeque<String>()
        for (segment in slashNormalized.split('/')) {
            when (segment) {
                "", "." -> Unit
                ".." -> if (resolvedSegments.isNotEmpty()) resolvedSegments.removeLast() else return false
                else -> resolvedSegments.addLast(segment)
            }
        }
        val cleanPath = "/" + resolvedSegments.joinToString("/")
        val allowedRoots = mutableListOf("/sdcard", "/storage/emulated", "/mnt/sdcard")
        try {
            @Suppress("Deprecation")
            val ext = android.os.Environment.getExternalStorageDirectory()?.absolutePath
            if (!ext.isNullOrBlank() && ext.startsWith("/")) {
                allowedRoots += ext.trimEnd('/')
            }
        } catch (_: Throwable) {
            // Unavailable on plain JVM unit tests
        }

        val matchesNormalized = allowedRoots.any { root ->
            cleanPath == root || cleanPath.startsWith("$root/")
        }
        if (!matchesNormalized) return false

        // On POSIX / Android devices, also reject symlink escapes via canonicalPath
        if (java.io.File.separatorChar == '/') {
            return try {
                val canonical = java.io.File(cleanPath).canonicalPath
                allowedRoots.any { root ->
                    canonical == root || canonical.startsWith("$root/")
                }
            } catch (_: Exception) {
                false
            }
        }
        return true
    }

    fun computeWsAccept(key: String): String {
        val magic = "258EAFA5-E914-47DA-95CA-C5AB0DC85B11"
        val md = MessageDigest.getInstance("SHA-1")
        val digest = md.digest((key + magic).toByteArray(Charsets.US_ASCII))
        return Base64.getEncoder().encodeToString(digest)
    }

    fun encodeWsFrame(data: ByteArray, isBinary: Boolean): ByteArray {
        val opcode = if (isBinary) 0x02 else 0x01
        val firstByte = (0x80 or opcode).toByte() // FIN = 1
        val len = data.size

        return when {
            len <= 125 -> {
                val out = ByteArray(2 + len)
                out[0] = firstByte
                out[1] = len.toByte()
                System.arraycopy(data, 0, out, 2, len)
                out
            }
            len <= 65535 -> {
                val out = ByteArray(4 + len)
                out[0] = firstByte
                out[1] = 126.toByte()
                out[2] = (len shr 8).toByte()
                out[3] = (len and 0xFF).toByte()
                System.arraycopy(data, 0, out, 4, len)
                out
            }
            else -> {
                val out = ByteArray(10 + len)
                out[0] = firstByte
                out[1] = 127.toByte()
                for (i in 0 until 8) {
                    out[2 + i] = ((len.toLong() shr ((7 - i) * 8)) and 0xFF).toByte()
                }
                System.arraycopy(data, 0, out, 10, len)
                out
            }
        }
    }

    private fun getDirectoryFiles(dir: java.io.File, context: Context?): org.json.JSONArray {
        val arr = org.json.JSONArray()
        val seen = mutableSetOf<String>()

        // 1. Try Java File.listFiles()
        try {
            if (dir.exists() && dir.isDirectory) {
                dir.listFiles()?.sortedByDescending { it.lastModified() }?.forEach { f ->
                    if (seen.add(f.name)) {
                        arr.put(org.json.JSONObject().apply {
                            put("name", f.name)
                            put("size", f.length())
                            put("mtime", f.lastModified())
                            put("is_dir", f.isDirectory)
                        })
                    }
                }
            }
        } catch (_: Exception) {}

        // 2. Query via PrivilegedShellHolder (UID 2000 has raw Linux filesystem access,
        // bypassing Android 11+ Scoped Storage restrictions)
        val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get()
        if (shell.status().available) {
            try {
                val res = shell.exec("stat -c '%F|%s|%Y|%n' ${shellQuote(dir.absolutePath)}/* 2>/dev/null", 3000L)
                if (res.ok && res.stdout.isNotBlank()) {
                    val lines = res.stdout.trim().lines()
                    for (l in lines) {
                        val parts = l.split('|')
                        if (parts.size >= 4) {
                            val name = parts[3].substringAfterLast('/')
                            if (name.isNotBlank() && seen.add(name)) {
                                val isDir = parts[0].contains("directory", ignoreCase = true)
                                val size = parts[1].toLongOrNull() ?: 0L
                                val mtime = (parts[2].toLongOrNull() ?: 0L) * 1000L
                                arr.put(org.json.JSONObject().apply {
                                    put("name", name)
                                    put("size", size)
                                    put("mtime", mtime)
                                    put("is_dir", isDir)
                                })
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        // 3. MediaStore query fallback for DCIM/Camera and media folders
        val ctx = context ?: com.gososmed.agent.AgentAccessibilityService.getAppContext()
        if (ctx != null) {
            try {
                val uri = android.provider.MediaStore.Files.getContentUri("external")
                val projection = arrayOf(
                    android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME,
                    android.provider.MediaStore.Files.FileColumns.SIZE,
                    android.provider.MediaStore.Files.FileColumns.DATE_MODIFIED,
                    android.provider.MediaStore.Files.FileColumns.DATA
                )
                val selection = "${android.provider.MediaStore.Files.FileColumns.DATA} LIKE ?"
                val selectionArgs = arrayOf("${dir.absolutePath}/%")
                ctx.contentResolver.query(uri, projection, selection, selectionArgs, null)?.use { cursor ->
                    val nameCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.DISPLAY_NAME)
                    val sizeCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.SIZE)
                    val dateCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.DATE_MODIFIED)
                    val dataCol = cursor.getColumnIndex(android.provider.MediaStore.Files.FileColumns.DATA)
                    while (cursor.moveToNext() && arr.length() < 250) {
                        val fullPath = cursor.getString(dataCol) ?: continue
                        if (fullPath.substringBeforeLast('/') == dir.absolutePath) {
                            val name = cursor.getString(nameCol) ?: fullPath.substringAfterLast('/')
                            if (name.isNotBlank() && seen.add(name)) {
                                val size = cursor.getLong(sizeCol)
                                val mtime = cursor.getLong(dateCol) * 1000L
                                arr.put(org.json.JSONObject().apply {
                                    put("name", name)
                                    put("size", size)
                                    put("mtime", mtime)
                                    put("is_dir", false)
                                })
                            }
                        }
                    }
                }
            } catch (_: Exception) {}
        }

        return arr
    }

}
