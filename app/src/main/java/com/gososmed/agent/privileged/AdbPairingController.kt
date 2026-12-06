package com.gososmed.agent.privileged

import android.content.Context
import android.util.Log
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * v0.9.0 — orkestrator transport ADB: inisialisasi, pairing, sambung, putus.
 *
 * KENAPA ADA LAPISAN INI:
 * [AdbLocalShell] hanya berbicara protokol. Yang perlu tahu urutan kerja
 * (generate kunci DULU → buat shell → pasang ke [PrivilegedShellHolder] →
 * coba sambung), menyimpan status antar-restart, dan menyediakan API untuk UI
 * serta command server adalah kelas ini. Pemisahan ini yang membuat
 * penghapusan Shizuku tidak menyebar ke UI.
 *
 * ALUR SAAT APLIKASI HIDUP ([bootstrap]):
 *  1. Generate/muat kunci ADB (LAMBAT — ratusan ms; karena itu di thread IO).
 *  2. Pasang [AdbLocalShell] ke [PrivilegedShellHolder] sehingga
 *     `capabilities` langsung melaporkan field `adb_*` yang benar.
 *  3. Coba sambung diam-diam ke adbd. Kalau Debug nirkabel mati, ini gagal
 *     dengan kode `adb_*` yang jujur — TIDAK ada percobaan berulang agresif,
 *     karena menyambung tanpa Debug nirkabel tidak akan pernah berhasil.
 *
 * STATUS YANG DISIMPAN: apakah perangkat pernah berhasil pairing. Ini yang
 * membedakan pesan "belum pernah dihubungkan" dari "sesi terputus (HP baru
 * reboot)" — dua hal berbeda yang butuh tindakan berbeda dari pengguna.
 */
object AdbPairingController {

    private const val TAG = "GoAgentAdbCtl"

    private const val PREFS = "agent"
    private const val KEY_PAIRED_ONCE = "adb_paired_once"

    private val io = Executors.newSingleThreadExecutor { runnable ->
        Thread(runnable, "gososmed-adb-init").apply { isDaemon = true }
    }

    private val lock = Any()

    @Volatile
    private var appContext: Context? = null

    @Volatile
    private var shell: AdbLocalShell? = null

    /** Diisi bila inisialisasi gagal; dilaporkan apa adanya ke `capabilities`. */
    @Volatile
    private var initError = ""

    @Volatile
    private var initializing = false

    var onStateChanged: (() -> Unit)? = null

    private val stateListeners = java.util.concurrent.CopyOnWriteArrayList<() -> Unit>()

    private val autoReconnecting = java.util.concurrent.atomic.AtomicBoolean(false)
    private val reconnectAttemptCount = java.util.concurrent.atomic.AtomicInteger(0)

    @Volatile
    private var lastReconnectAttemptAtMs = 0L

    internal fun reconnectBackoffMs(attempt: Int): Long =
        (10_000L shl attempt.coerceIn(0, 5)).coerceAtMost(300_000L)

    fun addStateListener(listener: () -> Unit) {
        if (!stateListeners.contains(listener)) {
            stateListeners.add(listener)
        }
    }

    fun removeStateListener(listener: () -> Unit) {
        stateListeners.remove(listener)
    }

    private fun notifyStateChanged() {
        try {
            onStateChanged?.invoke()
        } catch (t: Throwable) {
            Log.w(TAG, "onStateChanged error: ${t.message}")
        }
        for (l in stateListeners) {
            try {
                l.invoke()
            } catch (t: Throwable) {
                Log.w(TAG, "stateListener error: ${t.message}")
            }
        }
    }

    fun registerStateListener(listener: (() -> Unit)?) {
        onStateChanged = listener
    }

    private fun bindShellStateCallback(instance: AdbLocalShell, app: Context) {
        val wasConnected = java.util.concurrent.atomic.AtomicBoolean(false)
        instance.onStateChanged = {
            val nowConnected = instance.status().connected
            if (nowConnected && wasConnected.compareAndSet(false, true)) {
                reconnectAttemptCount.set(0)
                lockProcessPrivileged(app)
            } else if (!nowConnected) {
                wasConnected.set(false)
            }
            notifyStateChanged()
        }
    }
    // ------------------------------------------------------------------ bootstrap

    /**
     * Siapkan transport sekali per proses. Aman dipanggil berkali-kali
     * (idempoten) — service Android sering dibuat ulang.
     */
    fun bootstrap(context: Context) {
        val app = context.applicationContext
        appContext = app
        synchronized(lock) {
            if (shell != null || initializing) return
            initializing = true
        }
        io.execute {
            try {
                val instance = ensureShell(app) ?: return@execute
                instance.connectNow()
                if (instance.status().connected) {
                    rememberPaired(app, true)
                }
            } catch (t: Throwable) {
                initError = "adb_init_failed: ${t.message ?: t.javaClass.simpleName}"
                Log.e(TAG, "inisialisasi transport ADB gagal", t)
            } finally {
                synchronized(lock) { initializing = false }
            }
        }
    }

    // -------------------------------------------------------------------- aksi

    /**
     * Pairing dengan kode 6 digit.
     *
     * PENTING — kenapa TIDAK menyambung secara sinkron di sini:
     * Command agent dibatasi 30 dtk di server (`agenthub.DefaultTimeout`).
     * Pairing saja memakai sampai ~15 dtk + 2 dtk kelonggaran; menambahkan
     * `connectNow()` (discovery mDNS 5 dtk + socket 6 dtk) secara sinkron akan
     * membuat durasi terburuk melewati 30 dtk. Akibatnya server melaporkan
     * GAGAL padahal pairing sudah berhasil dan tersimpan — kegagalan palsu
     * yang menyesatkan pemilik HP.
     *
     * Karena itu: pairing dikembalikan sebagai hasil (itu intinya), lalu
     * penyambungan dijalankan di BELAKANGAN. Status koneksi yang sebenarnya
     * dibaca UI/`capabilities` pada polling berikutnya, apa adanya.
     *
     * Blocking hanya selama pairing. Aman dipanggil dari thread non-main.
     */
    fun pair(host: String, port: Int, code: String): Pair<Boolean, String> {
        val ctx = appContext
            ?: return false to "adb_init_failed: transport belum disiapkan"
        val instance = ensureShell(ctx)
            ?: return false to (initError.ifEmpty { "adb_init_failed: kunci ADB tidak bisa disiapkan" })

        if (port <= 0) {
            return false to "adb_pair_failed: port pairing tidak valid"
        }
        if (code.isBlank()) {
            return false to "adb_pair_failed: kode pairing kosong"
        }

        val ok = instance.pairNow(host.ifBlank { "127.0.0.1" }, port, code.trim())
        if (!ok) {
            return false to instance.status().error.ifEmpty { "adb_pair_failed: pairing gagal" }
        }
        // Pairing berhasil = kunci sudah diotorisasi adbd. Simpan statusnya
        // SEKARANG (sebelum penyambungan), karena inilah hasil yang bermakna.
        rememberPaired(ctx, true)
        // Sambung di belakang; kegagalannya dilaporkan jujur oleh status().
        instance.connectAsync()
        return true to ""
    }

    /** Coba sambung dengan penemuan otomatis; blocking. */
    fun connect(): Boolean {
        val ctx = appContext ?: return false
        val instance = ensureShell(ctx) ?: return false
        val ok = instance.connectNow()
        if (ok) rememberPaired(ctx, true)
        return ok
    }

    /** Sambung dengan host+port manual (jalur cadangan bila mDNS diblokir). */
    fun connectTo(host: String, port: Int): Boolean {
        val ctx = appContext ?: return false
        val instance = ensureShell(ctx) ?: return false
        val ok = instance.connectTo(host, port)
        if (ok) rememberPaired(ctx, true)
        return ok
    }

    /** Coba sambung di belakang (tanpa menahan pemanggil). */
    fun connectAsync(discoveryTimeoutMs: Long = 3500L) {
        val ctx = appContext ?: return
        val instance = ensureShell(ctx) ?: return
        instance.connectAsync(discoveryTimeoutMs)
    }

    /**
     * Memastikan sesi ADB aktif via auto-recovery dan silent reconnect.
     */
    fun ensureConnected(timeoutMs: Long = 3000L): Boolean {
        val ctx = appContext ?: return false
        val instance = ensureShell(ctx) ?: return false
        val ok = instance.ensureConnected(timeoutMs)
        if (ok) rememberPaired(ctx, true)
        return ok
    }

    fun lockProcessPrivileged(ctx: Context) {
        val instance = shell ?: return
        if (!instance.status().available) return
        io.execute {
            try {
                val pkg = ctx.packageName
                // Shizuku-parity 1:1: 6 perintah penguncian hak akses, baterai & autostart
                instance.exec("cmd deviceidle whitelist +$pkg")
                instance.exec("dumpsys deviceidle whitelist +$pkg")
                instance.exec("cmd appops set $pkg RUN_IN_BACKGROUND allow")
                instance.exec("cmd appops set $pkg RUN_ANY_IN_BACKGROUND allow")
                instance.exec("cmd appops set $pkg REQUEST_IGNORE_BATTERY_OPTIMIZATIONS allow")
                instance.exec("cmd appops set $pkg AUTO_START allow")
                instance.exec("cmd appops set $pkg MANAGE_EXTERNAL_STORAGE allow")
                instance.exec("settings put global settings_enable_monitor_phantom_procs false")
                instance.exec("settings put secure accessibility_enabled 1")
                // Daftarkan GoSosmed Unicode IME (hanya enable agar siap dipakai on-demand,
                // TANPA mengubah keyboard default pengguna supaya pengetikan manual tetap normal).
                instance.exec("ime enable ${com.gososmed.agent.input.GoSosmedInputMethodService.IME_ID}")
                Log.i(TAG, "lockProcessPrivileged sukses untuk $pkg")
            } catch (t: Throwable) {
                Log.w(TAG, "lockProcessPrivileged gagal: ${t.message}")
            }
        }
    }
    /**
     * Otomatis sambung ulang di latar belakang bila perangkat sudah pernah dipasangkan
     * (server mode 100% tanpa kabel).
     *
     * Idempoten: bila sudah tersambung atau sedang mencoba menyambung, tidak membuat tugas ganda.
     */
    fun maybeAutoReconnect(discoveryTimeoutMs: Long = 3500L): Boolean {
        if (AdbPairingService.isRunning()) return false
        val ctx = appContext ?: return false
        val instance = ensureShell(ctx) ?: return false
        val st = instance.status()
        if (st.connected) {
            reconnectAttemptCount.set(0)
            return false
        }
        if (!st.paired) return false
        val now = System.currentTimeMillis()
        val requiredDelay = reconnectBackoffMs(reconnectAttemptCount.get())
        if (lastReconnectAttemptAtMs > 0L && now - lastReconnectAttemptAtMs < requiredDelay) {
            return false
        }
        if (!autoReconnecting.compareAndSet(false, true)) return false
        lastReconnectAttemptAtMs = now
        reconnectAttemptCount.incrementAndGet()
        io.execute {
            try {
                instance.connectNow(discoveryTimeoutMs)
                if (instance.status().connected) {
                    reconnectAttemptCount.set(0)
                    rememberPaired(ctx, true)
                }
            } finally {
                autoReconnecting.set(false)
            }
        }
        return true
    }

    /**
     * Putuskan sesi. Kunci TETAP tersimpan sehingga pairing tidak perlu
     * diulang saat Debug nirkabel dinyalakan lagi.
     */
    fun disconnect() {
        shell?.disconnectNow()
    }

    /**
     * Lupakan identitas sepenuhnya (kunci dihapus). Dipakai bila pengguna
     * ingin memulai bersih — konsekuensinya pairing harus diulang.
     */
    fun forget() {
        val ctx = appContext ?: return
        synchronized(lock) {
            shell?.shutdown()
            shell = null
            PrivilegedShellHolder.reset()
            AdbKeyStore.clear(ctx)
            rememberPaired(ctx, false)
            try {
                prefs(ctx).edit().remove("cached_adb_port").apply()
            } catch (_: Throwable) {}
        }
        notifyStateChanged()
    }

    /** Status untuk `capabilities` dan UI. Tidak pernah melempar. */
    fun status(): ShellStatus {
        val instance = shell
            ?: return ShellStatus(
                available = false,
                paired = false,
                connected = false,
                uid = -1,
                error = initError.ifEmpty { "adb_not_paired: otomasi lanjutan belum disiapkan" },
                port = -1,
            )
        return instance.status()
    }

    /** true bila perangkat pernah berhasil pairing (dibaca dari prefs). */
    fun everPaired(): Boolean {
        val ctx = appContext ?: return false
        return prefs(ctx).getBoolean(KEY_PAIRED_ONCE, false)
    }

    /**
     * v0.9.8 — PISAHKAN KEGAGALAN TEKNIS DARI KEGAGALAN KODE.
     *
     * ================== MENGAPA INI PENTING ==================
     *
     * Sebelum v0.9.8, setiap kegagalan pairing disajikan ke pengguna dengan
     * kalimat "kode salah atau kedaluwarsa — buat kode baru lalu coba lagi".
     * Untuk kegagalan yang sebenarnya bersifat TEKNIS (mis. kelas library tidak
     * ada, metode tersembunyi tidak bisa direfleksikan), kalimat itu MENYESATKAN
     * TOTAL: pengguna lalu berulang kali membuat kode baru dan mengetiknya,
     * padahal kodenya tidak pernah salah.
     *
     * Itu persis yang terjadi pada v0.9.7: kegagalan
     * `NoSuchMethodException: com.android.org.conscrypt.Conscrypt
     * .exportKeyingMaterial` ditampilkan sebagai "buat kode baru", sehingga
     * akar masalahnya (Conscrypt tidak dibundel) tidak pernah terlihat.
     *
     * Penanda di bawah menandai kegagalan yang TIDAK mungkin diperbaiki dengan
     * kode baru. Dipakai oleh UI aplikasi (tab Setup) MAUPUN oleh notifikasi,
     * supaya pesannya konsisten di semua permukaan.
     */
    fun isTechnicalFailure(reason: String): Boolean {
        if (reason.isEmpty()) return false
        val markers = listOf(
            // Kelas/metode library tidak ada atau tidak bisa diakses.
            "NoSuchMethodException",
            "NoSuchFieldException",
            "ClassNotFoundException",
            "NoClassDefFoundError",
            // Pustaka native gagal dimuat.
            "UnsatisfiedLinkError",
            "ExceptionInInitializerError",
            // Transport belum siap — bukan salah kode pengguna.
            "adb_init_failed",
        )
        return markers.any { reason.contains(it, ignoreCase = true) }
    }

    // ------------------------------------------------------------------ internal

    /**
     * Pastikan shell sudah ada. Bila bootstrap belum jalan (mis. command
     * datang terlalu awal), jalankan inisialisasi sinkron di thread pemanggil —
     * sudah dipastikan pemanggil bukan main thread.
     */
    private fun ensureShell(ctx: Context): AdbLocalShell? {
        shell?.let { return it }
        synchronized(lock) {
            shell?.let { return it }
            return try {
                val app = ctx.applicationContext
                val keys = AdbKeyStore.loadOrCreate(app)
                val instance = AdbLocalShell(app, keys)
                bindShellStateCallback(instance, app)
                instance.markPaired(prefs(app).getBoolean(KEY_PAIRED_ONCE, false))
                shell = instance
                PrivilegedShellHolder.install(instance)
                initError = ""
                Log.i(TAG, "transport ADB siap (belum tentu tersambung)")
                instance
            } catch (t: Throwable) {
                initError = "adb_init_failed: ${t.message ?: t.javaClass.simpleName}"
                Log.e(TAG, "penyiapan transport ADB gagal", t)
                null
            }
        }
    }

    private fun prefs(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun rememberPaired(ctx: Context, value: Boolean) {
        try {
            prefs(ctx).edit().putBoolean(KEY_PAIRED_ONCE, value).apply()
        } catch (t: Throwable) {
            Log.w(TAG, "gagal menyimpan status paired: ${t.message}")
        }
        shell?.markPaired(value)
    }

    /**
     * Tunggu inisialisasi selesai (dipakai unit test / pemanggil yang butuh
     * kepastian). Mengembalikan false bila lewat batas.
     */
    fun awaitReady(timeoutMs: Long = 5_000L): Boolean {
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (shell != null) return true
            try {
                TimeUnit.MILLISECONDS.sleep(50)
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return false
            }
        }
        return shell != null
    }
}
