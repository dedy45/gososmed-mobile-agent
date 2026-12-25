package com.gososmed.agent

import android.Manifest
import android.content.BroadcastReceiver
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.PowerManager
import android.provider.Settings
import android.text.Html
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.ForegroundColorSpan
import android.util.Log
import android.view.View
import android.widget.Button
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AppCompatActivity
import androidx.appcompat.app.AppCompatDelegate
import androidx.core.content.ContextCompat
import androidx.core.os.LocaleListCompat
import com.google.android.material.tabs.TabLayout
import com.google.android.material.materialswitch.MaterialSwitch
import com.gososmed.agent.privileged.AdbPairingController
import com.gososmed.agent.privileged.AdbPairingService
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.UUID
/**
 * UI produksi agent (v0.5.0) — tab-based, TANPA scroll halaman panjang.
 *
 * Tiga tab tetap: Beranda (status perangkat + hubungkan), Setup (izin),
 * Log (aktivitas). Banner status selalu terlihat di atas tab. Panel log
 * bergaya console dengan warna per jenis entri (✓ hijau / ✗ merah /
 * kejadian biru) plus aksi Jeda / Salin / Bersihkan.
 *
 * Prinsip pairing tidak berubah: pengguna TIDAK mengetik URL server; jalur
 * utama auto-pairing lewat deep link `gososmed://pair?ws=<url>&code=<kode>`,
 * cadangan ketik kode 8 karakter. Mode debug (override URL + uji lokal)
 * tersembunyi — tap 7× teks versi. WS tetap dimiliki AgentForegroundService.
 */
class MainActivity : AppCompatActivity() {

    private lateinit var statusBigTv: TextView
    private lateinit var statusTv: TextView
    private lateinit var versionTv: TextView
    private lateinit var btnLangToggle: TextView
    private lateinit var btnThemeToggle: TextView
    private lateinit var btnNavMenu: View
    private lateinit var ivNavMenu: ImageView
    private lateinit var tvNavMenu: TextView
    private lateinit var deviceInfoTv: TextView
    private lateinit var pairTv: TextView
    private lateinit var permA11yTv: TextView
    private lateinit var permOverlayTv: TextView
    private lateinit var permBatteryTv: TextView
    private lateinit var permNotifTv: TextView
    private lateinit var adbStatusTv: TextView
    private lateinit var adbPairBtn: Button
    private lateinit var adbForgetBtn: Button
    private lateinit var devOptionsStatusTv: TextView
    private lateinit var btnOpenDevActivator: Button
    private lateinit var antiDetectionStatusTv: TextView
    private lateinit var switchAntiDetection: MaterialSwitch
    private lateinit var btnManageAntiDetection: Button
    private lateinit var btnRestoreHidingNow: Button
    private lateinit var tabLayout: TabLayout
    private lateinit var panelBeranda: View
    private lateinit var panelDiagnostik: View
    private lateinit var panelSetup: View
    private lateinit var panelLog: View
    private lateinit var btnNavHome: View
    private lateinit var btnNavDiag: View
    private lateinit var btnNavSetup: View
    private lateinit var btnNavLog: View
    private lateinit var ivNavHome: ImageView
    private lateinit var ivNavDiag: ImageView
    private lateinit var ivNavSetup: ImageView
    private lateinit var ivNavLog: ImageView
    private lateinit var tvNavHome: TextView
    private lateinit var tvNavDiag: TextView
    private lateinit var tvNavSetup: TextView
    private lateinit var tvNavLog: TextView
    private lateinit var logTv: TextView
    private lateinit var logScroll: ScrollView
    private lateinit var logCountTv: TextView
    private lateinit var logPauseBtn: Button
    private lateinit var logCopyBtn: Button
    private lateinit var logClearBtn: Button
    private lateinit var wsUrlEt: EditText
    private lateinit var pairCodeEt: EditText
    private lateinit var connectBtn: Button
    private lateinit var disconnectBtn: Button
    private lateinit var openDashboardBtn: Button
    private lateinit var dumpBtn: Button
    private lateinit var packageBtn: Button
    private lateinit var backBtn: Button
    private lateinit var homeBtn: Button
    private lateinit var tapBtn: Button
    private lateinit var batteryBtn: Button
    private lateinit var notifBtn: Button
    private lateinit var openA11yBtn: Button
    private lateinit var openAppInfoBtn: Button
    private lateinit var restrictedGuideLayout: View
    private lateinit var openOverlayBtn: Button
    private lateinit var debugSection: View
    private lateinit var envToggleGroup: com.google.android.material.button.MaterialButtonToggleGroup

    // Telemetri Live & Kontrol Ekstrem
    private lateinit var tvTelemetryBattery: TextView
    private lateinit var tvTelemetryTemp: TextView
    private lateinit var tvTelemetryRam: TextView
    private lateinit var tvTelemetryCpu: TextView
    private lateinit var tvTelemetryBatteryAlert: TextView
    private lateinit var tvTelemetryNetwork: TextView
    private lateinit var btnEchoTest: Button
    private lateinit var btnScanQr: Button
    private lateinit var tvUpdateStatus: TextView
    private lateinit var btnCheckUpdate: Button
    private lateinit var btnDownloadUpdate: Button
    private val updateCheckInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    // Health check (tab Diagnostik)
    private lateinit var tvHealthSummary: TextView
    private lateinit var tvHealthRows: TextView
    private lateinit var tvHealthErrors: TextView
    private lateinit var btnHealthRefresh: Button
    private lateinit var btnHealthCopy: Button

    // PIN protection toggle
    private lateinit var switchRequirePin: com.google.android.material.materialswitch.MaterialSwitch
    private lateinit var tvPinHint: TextView

    // Mode Server (Layar Redup & Anti-Lockscreen)
    private lateinit var switchServerMode: MaterialSwitch
    private lateinit var switchGlobalDim: MaterialSwitch
    private lateinit var permImeTv: TextView
    private lateinit var switchVirtualKeyboard: MaterialSwitch
    private lateinit var imeSettingsBtn: Button
    private var suppressImeSwitchListener = false
    private lateinit var serverModeOverlay: View
    private lateinit var serverClockTv: TextView
    private lateinit var serverStatusTv: TextView
    private lateinit var serverInfoTv: TextView

    // Remote Controller & Live Streaming (MediaCodec & Local Server)
    private lateinit var switchRemoteController: MaterialSwitch
    private lateinit var tvRemoteSubtitle: TextView
    private lateinit var layoutRemoteActiveBanner: View
    private lateinit var tvRemoteClients: TextView
    private lateinit var tvRemoteLocalUrl: TextView
    private lateinit var btnOpenLocalBrowser: Button

    private val projectionLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK && result.data != null) {
            val localIp = getLocalIpAddress()
            com.gososmed.agent.capture.CaptureService.start(this, result.resultCode, result.data!!)
            com.gososmed.agent.capture.LocalWebServer.start(
                port = com.gososmed.agent.capture.LocalWebServer.DEFAULT_PORT,
                hostIp = localIp,
                context = applicationContext,
                source = com.gososmed.agent.capture.LocalWebServer.StartSource.MANUAL_SWITCH
            )
            syncRemoteControllerUi()
            toast("Remote Controller aktif (Port 8765)")
        } else {
            syncRemoteControllerUi()
            toast("Izin tangkapan layar dibatalkan")
        }
    }
    // Optimasi Pabrikan HP (OEM)
    private lateinit var tvOemTitle: TextView
    private lateinit var tvOemDesc: TextView
    private lateinit var btnOemSettings: Button

    private val qrScanLauncher = registerForActivityResult(
        androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult()
    ) { result ->
        if (result.resultCode == RESULT_OK) {
            val contents = result.data?.getStringExtra("SCAN_RESULT")?.trim().orEmpty()
            if (contents.isNotEmpty()) {
                handleScannedPairCode(contents)
            }
        }
    }

    private val deviceId: String by lazy { loadOrCreateDeviceId() }
    private var versionTapCount = 0
    // v0.7.1: dialog izin overlay hanya sekali per sesi UI (tidak menghantui
    // pemilik HP setiap kali activity resume).
    private var overlayAsked = false
    private var lastStatus = ""
    /**
     * v0.9.6 — Bila pengguna menekan "Hubungkan ADB" sementara izin Notifikasi
     * belum ada, kami meminta izin dulu dan MELANJUTKAN panduan pairing secara
     * otomatis begitu izin diberikan. Tanpa flag ini, pengguna harus menekan
     * tombol dua kali (membingungkan, dan terasa seperti bug).
     */
    private var pendingPairAfterNotif = false
    private var logPaused = false
    private var pausedDirty = false
    private val logSb = SpannableStringBuilder()
    private val a11yStateChangeListener =
        android.view.accessibility.AccessibilityManager.AccessibilityStateChangeListener {
            if (!isFinishing && !isDestroyed) runOnUiThread { refreshStatus() }
        }
    private val a11yUiListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) runOnUiThread { refreshStatus() }
    }
    private val adbUiListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) runOnUiThread { refreshAdbStatus() }
    }
    private val logListener: (AgentLog.Entry) -> Unit = { entry ->
        if (!isFinishing && !isDestroyed) runOnUiThread { appendLogEntry(entry) }
    }
    private val localServerUiListener: () -> Unit = {
        if (!isFinishing && !isDestroyed) runOnUiThread { syncRemoteControllerUi() }
    }
    private val telemetryExecutor = java.util.concurrent.Executors.newSingleThreadExecutor { r ->
        Thread(r, "gososmed-ui-telemetry").apply { isDaemon = true }
    }
    @Volatile
    private var updateClientInitialized = false
    private var suppressRemoteSwitchListener = false
    private var suppressGlobalDimListener = false
    private val healthCheckInFlight = java.util.concurrent.atomic.AtomicBoolean(false)
    private val updateHttpClient: okhttp3.OkHttpClient by lazy {
        updateClientInitialized = true
        okhttp3.OkHttpClient.Builder()
            .connectTimeout(10, java.util.concurrent.TimeUnit.SECONDS)
            .readTimeout(15, java.util.concurrent.TimeUnit.SECONDS)
            .build()
    }

    private data class PendingReturn(
        val pairingCode: String,
        val returnUrl: String,
        val twaPackage: String,
        val preservePlayTwa: Boolean,
        val expiresAtMs: Long
    )

    @Volatile
    private var pendingReturn: PendingReturn? = null

    private val statusReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            val status = intent?.getStringExtra(AgentForegroundService.EXTRA_STATUS) ?: return
            val rejected = intent.getBooleanExtra(AgentForegroundService.EXTRA_REJECTED, false)
            val pairedCode = intent.getStringExtra(AgentForegroundService.EXTRA_PAIRED_CODE).orEmpty()
            lastStatus = status
            runOnUiThread {
                if (rejected) {
                    pendingReturn = null
                    pairTv.text = "Kode pairing ditolak atau kedaluwarsa.\nTerbitkan kode baru di dasbor GoSosmed, lalu coba lagi."
                }
                refreshStatus()
                if (!rejected && status.contains("paired")) {
                    maybeConsumePendingReturn(pairedCode.ifEmpty { AgentForegroundService.lastPairedCode })
                }
            }
        }
    }

    private fun prefs() = getSharedPreferences("agent", MODE_PRIVATE)

    private fun loadWsUrl(): String {
        val saved = prefs().getString("ws_url", "") ?: ""
        if (saved.isNotEmpty()) return saved
        val env = prefs().getString("ws_env", "")
        return when (env) {
            "dev" -> BuildConfig.DEV_WS_URL
            "prod" -> BuildConfig.PROD_WS_URL
            else -> BuildConfig.DEFAULT_WS_URL
        }
    }

    private fun loadPairingCode(): String = prefs().getString("pairing_code", "") ?: ""
    override fun attachBaseContext(newBase: Context) {
        val savedLang = newBase.getSharedPreferences("agent", MODE_PRIVATE)
            .getString("app_lang", "id") ?: "id"
        val locale = if (savedLang.startsWith("en", ignoreCase = true)) {
            Locale.ENGLISH
        } else {
            Locale("in", "ID")
        }
        Locale.setDefault(locale)
        val config = android.content.res.Configuration(newBase.resources.configuration)
        config.setLocales(android.os.LocaleList(locale))
        config.locale = locale
        val localizedContext = newBase.createConfigurationContext(config)
        super.attachBaseContext(localizedContext)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        val isDark = prefs().getBoolean("theme_dark", true)
        val targetNight = if (isDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
        AppCompatDelegate.setDefaultNightMode(targetNight)
        delegate.localNightMode = targetNight
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)

        // Foreground service menjaga proses tetap hidup; service memulihkan
        // koneksi tersimpan sendiri (auto-reconnect setelah kill/reboot).
        try {
            startForegroundService(Intent(this, AgentForegroundService::class.java))
        } catch (t: Throwable) {
            Log.w("GoAgent", "startForegroundService gagal di onCreate: ${t.message}")
        }

        statusBigTv = findViewById(R.id.statusBigTv)
        statusTv = findViewById(R.id.statusTv)
        versionTv = findViewById(R.id.versionTv)
        btnLangToggle = findViewById(R.id.btnLangToggle)
        btnThemeToggle = findViewById(R.id.btnThemeToggle)
        btnNavMenu = findViewById(R.id.btnNavMenu)
        ivNavMenu = findViewById(R.id.ivNavMenu)
        tvNavMenu = findViewById(R.id.tvNavMenu)
        btnNavMenu.setOnClickListener { showNavDropdownMenu(btnNavMenu) }
        deviceInfoTv = findViewById(R.id.deviceInfoTv)
        pairTv = findViewById(R.id.pairTv)
        permA11yTv = findViewById(R.id.permA11yTv)
        permOverlayTv = findViewById(R.id.permOverlayTv)
        permBatteryTv = findViewById(R.id.permBatteryTv)
        permNotifTv = findViewById(R.id.permNotifTv)
        adbStatusTv = findViewById(R.id.adbStatusTv)
        adbPairBtn = findViewById(R.id.adbPairBtn)
        adbForgetBtn = findViewById(R.id.adbForgetBtn)
        devOptionsStatusTv = findViewById(R.id.devOptionsStatusTv)
        btnOpenDevActivator = findViewById(R.id.btnOpenDevActivator)
        antiDetectionStatusTv = findViewById(R.id.antiDetectionStatusTv)
        switchAntiDetection = findViewById(R.id.switchAntiDetection)
        btnManageAntiDetection = findViewById(R.id.btnManageAntiDetection)
        btnRestoreHidingNow = findViewById(R.id.btnRestoreHidingNow)
        tabLayout = findViewById(R.id.tabLayout)
        panelBeranda = findViewById(R.id.panelBeranda)
        panelDiagnostik = findViewById(R.id.panelDiagnostik)
        panelSetup = findViewById(R.id.panelSetup)
        panelLog = findViewById(R.id.panelLog)
        btnNavHome = findViewById(R.id.btnNavHome)
        btnNavDiag = findViewById(R.id.btnNavDiag)
        btnNavSetup = findViewById(R.id.btnNavSetup)
        btnNavLog = findViewById(R.id.btnNavLog)
        ivNavHome = findViewById(R.id.ivNavHome)
        ivNavDiag = findViewById(R.id.ivNavDiag)
        ivNavSetup = findViewById(R.id.ivNavSetup)
        ivNavLog = findViewById(R.id.ivNavLog)
        tvNavHome = findViewById(R.id.tvNavHome)
        tvNavDiag = findViewById(R.id.tvNavDiag)
        tvNavSetup = findViewById(R.id.tvNavSetup)
        tvNavLog = findViewById(R.id.tvNavLog)

        btnNavHome.setOnClickListener { showPanel(0) }
        btnNavSetup.setOnClickListener { showPanel(1) }
        btnNavDiag.setOnClickListener { showPanel(2) }
        btnNavLog.setOnClickListener { showPanel(3) }

        // In-App Theme Switcher (Ember 2048 Dark ↔ Glacier Glass Light)
        btnThemeToggle.text = if (isDark) "🌙" else "☀️"
        btnThemeToggle.setOnClickListener {
            val currentDark = prefs().getBoolean("theme_dark", true)
            val newDark = !currentDark
            prefs().edit()
                .putBoolean("theme_dark", newDark)
                .putString("theme_mode", if (newDark) "dark" else "light")
                .commit()

            btnThemeToggle.text = if (newDark) "🌙" else "☀️"
            val targetMode = if (newDark) AppCompatDelegate.MODE_NIGHT_YES else AppCompatDelegate.MODE_NIGHT_NO
            AppCompatDelegate.setDefaultNightMode(targetMode)
            delegate.localNightMode = targetMode
            recreate()
        }

        // In-App Language Switcher (i18n ID ↔ EN 1-Tap)
        val activeLang = prefs().getString("app_lang", "id") ?: "id"
        val isEn = activeLang.startsWith("en", ignoreCase = true)
        btnLangToggle.text = if (isEn) "ID" else "EN"
        btnLangToggle.setOnClickListener {
            val currentLang = prefs().getString("app_lang", "id") ?: "id"
            val nextLang = if (currentLang.startsWith("en", ignoreCase = true)) "id" else "en"
            prefs().edit().putString("app_lang", nextLang).commit()

            val localeTag = if (nextLang == "id") "in-ID,id-ID" else "en-US"
            AppCompatDelegate.setApplicationLocales(
                LocaleListCompat.forLanguageTags(localeTag)
            )
        }
        logTv = findViewById(R.id.logTv)
        logScroll = findViewById(R.id.logScroll)
        logCountTv = findViewById(R.id.logCountTv)
        logPauseBtn = findViewById(R.id.logPauseBtn)
        logCopyBtn = findViewById(R.id.logCopyBtn)
        logClearBtn = findViewById(R.id.logClearBtn)
        wsUrlEt = findViewById(R.id.wsUrlEt)
        pairCodeEt = findViewById(R.id.pairCodeEt)
        connectBtn = findViewById(R.id.connectBtn)
        disconnectBtn = findViewById(R.id.disconnectBtn)
        openDashboardBtn = findViewById(R.id.openDashboardBtn)
        dumpBtn = findViewById(R.id.dumpBtn)
        packageBtn = findViewById(R.id.packageBtn)
        backBtn = findViewById(R.id.backBtn)
        homeBtn = findViewById(R.id.homeBtn)
        tapBtn = findViewById(R.id.tapBtn)
        batteryBtn = findViewById(R.id.batteryBtn)
        notifBtn = findViewById(R.id.notifBtn)
        openA11yBtn = findViewById(R.id.openAccessibilityBtn)
        openAppInfoBtn = findViewById(R.id.openAppInfoBtn)
        restrictedGuideLayout = findViewById(R.id.restrictedGuideLayout)
        openOverlayBtn = findViewById(R.id.openOverlayBtn)
        debugSection = findViewById(R.id.debugSection)
        // Telemetri
        tvTelemetryBattery = findViewById(R.id.tvTelemetryBattery)
        tvTelemetryTemp = findViewById(R.id.tvTelemetryTemp)
        tvTelemetryRam = findViewById(R.id.tvTelemetryRam)
        tvTelemetryCpu = findViewById(R.id.tvTelemetryCpu)
        tvTelemetryBatteryAlert = findViewById(R.id.tvTelemetryBatteryAlert)
        tvTelemetryNetwork = findViewById(R.id.tvTelemetryNetwork)
        btnEchoTest = findViewById(R.id.btnEchoTest)
        btnScanQr = findViewById(R.id.btnScanQr)
        envToggleGroup = findViewById(R.id.envToggleGroup)
        setupEnvToggle()

        // Health check
        tvHealthSummary = findViewById(R.id.tvHealthSummary)
        tvHealthRows = findViewById(R.id.tvHealthRows)
        tvHealthErrors = findViewById(R.id.tvHealthErrors)
        btnHealthRefresh = findViewById(R.id.btnHealthRefresh)
        btnHealthCopy = findViewById(R.id.btnHealthCopy)
        btnHealthRefresh.setOnClickListener { refreshHealthCheck() }
        btnHealthCopy.setOnClickListener {
            btnHealthCopy.isEnabled = false
            Thread {
                val reportText = try {
                    buildHealthReport().fullText()
                } finally {
                    runOnUiThread { if (!isFinishing && !isDestroyed) btnHealthCopy.isEnabled = true }
                }
                runOnUiThread {
                    val cm = getSystemService(Context.CLIPBOARD_SERVICE) as? android.content.ClipboardManager
                    cm?.setPrimaryClip(android.content.ClipData.newPlainText("health", reportText))
                    toast("Laporan health check disalin")
                }
            }.start()
        }

        // Mode Server
        switchServerMode = findViewById(R.id.switchServerMode)
        switchGlobalDim = findViewById(R.id.switchGlobalDim)
        serverModeOverlay = findViewById(R.id.serverModeOverlay)
        serverClockTv = findViewById(R.id.serverClockTv)
        serverStatusTv = findViewById(R.id.serverStatusTv)
        serverInfoTv = findViewById(R.id.serverInfoTv)

        // Update Card (Setup tab)
        tvUpdateStatus = findViewById(R.id.tvUpdateStatus)
        btnCheckUpdate = findViewById(R.id.btnCheckUpdate)
        btnDownloadUpdate = findViewById(R.id.btnDownloadUpdate)
        btnCheckUpdate.setOnClickListener { checkUpdateNow(silent = false) }
        btnDownloadUpdate.setOnClickListener { openApkDownload() }

        // Remote Controller
        switchRemoteController = findViewById(R.id.switchRemoteController)
        tvRemoteSubtitle = findViewById(R.id.tvRemoteSubtitle)
        layoutRemoteActiveBanner = findViewById(R.id.layoutRemoteActiveBanner)
        tvRemoteClients = findViewById(R.id.tvRemoteClients)
        tvRemoteLocalUrl = findViewById(R.id.tvRemoteLocalUrl)
        btnOpenLocalBrowser = findViewById(R.id.btnOpenLocalBrowser)

        // OEM
        tvOemTitle = findViewById(R.id.tvOemTitle)
        tvOemDesc = findViewById(R.id.tvOemDesc)
        btnOemSettings = findViewById(R.id.btnOemSettings)

        btnEchoTest.setOnClickListener { performEchoTest() }
        btnScanQr.setOnClickListener { startQrScan() }
        AdbPairingController.bootstrap(applicationContext)
        com.gososmed.agent.headless.DisplayPowerManager.ensureJarDeployed(applicationContext)
        setupServerMode()
        setupGlobalDim()
        setupVirtualKeyboardCard()
        setupRemoteControllerSwitch()
        // SECURITY: the local server is NOT started here. It is started only when
        // the user turns the Remote Controller switch ON and grants MediaProjection,
        // so the LAN viewer is never reachable while the app merely sits open.
        setupOemCard()
        AgentUpdateState.restoreFromPrefs(prefs())
        refreshUpdateState()
        if (AgentUpdateState.isCheckStale()) {
            checkUpdateNow(silent = true)
        }

        setupTabs()

        versionTv.text = "v${BuildConfig.VERSION_NAME} (${BuildConfig.VERSION_CODE})"
        // Ketuk badge versi -> langsung cek/tampilkan status update (tidak pernah memicu Mode Debug).
        versionTv.setOnClickListener {
            showVersionUpdateDialog()
        }
        versionTv.setOnLongClickListener {
            checkUpdateNow(silent = false)
            true
        }
        // Pintu pengembang tersembunyi dipindah ke info perangkat (7x tap) agar badge versi tidak rancu.
        deviceInfoTv.setOnClickListener {
            versionTapCount++
            if (versionTapCount >= 7) {
                debugSection.visibility =
                    if (debugSection.visibility == View.GONE) View.VISIBLE else View.GONE
                versionTapCount = 0
                if (debugSection.visibility == View.VISIBLE && wsUrlEt.text.isEmpty()) {
                    loadWsUrl().takeIf { it.isNotEmpty() }?.let { wsUrlEt.setText(it) }
                }
            } else if (versionTapCount >= 4) {
                toast("${7 - versionTapCount}x -> ${getString(R.string.debug_mode_title)}")
            }
        }

        pairTv.text = getString(R.string.device_id_format, deviceId)
        loadPairingCode().takeIf { it.isNotEmpty() }?.let { pairCodeEt.setText(it) }
        renderDeviceInfo()

        connectBtn.setOnClickListener { connectWs() }
        disconnectBtn.setOnClickListener { disconnectWs() }
        openDashboardBtn.setOnClickListener { openDashboardForCurrentEnv() }
        dumpBtn.setOnClickListener { Thread { AgentLog.event(runDump()) }.start() }
        packageBtn.setOnClickListener { Thread { AgentLog.event(runPackage()) }.start() }
        backBtn.setOnClickListener { doGlobal { it.pressBack() } }
        homeBtn.setOnClickListener { doGlobal { it.pressHome() } }
        tapBtn.setOnClickListener { Thread { doTapFirstClickable() }.start() }

        openAppInfoBtn.setOnClickListener {
            showRestrictedSettingsGuideDialog()
        }
        openA11yBtn.setOnClickListener {
            if (Build.VERSION.SDK_INT >= 33 && !AgentAccessibilityService.isEnabled()) {
                Toast.makeText(this, getString(R.string.hint_a11y_blocked_toast), Toast.LENGTH_LONG).show()
            }
            try {
                startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
            } catch (t: Throwable) {
                toast("Tidak bisa membuka Setelan Aksesibilitas: ${t.message}")
                AgentLog.event("openA11yBtn gagal: ${t.message}")
            }
        }
        openA11yBtn.setOnLongClickListener {
            showRestrictedSettingsGuideDialog()
            true
        }
        openOverlayBtn.setOnClickListener { openOverlaySettings() }
        batteryBtn.setOnClickListener { requestBatteryExemption() }
        notifBtn.setOnClickListener { requestNotifPermission() }
        // Langkah 3 (wajib untuk mode otonom penuh): ADB lokal + aktivator Opsi Pengembang.
        adbPairBtn.setOnClickListener { showAdbPairDialog() }
        adbForgetBtn.setOnClickListener { confirmAdbForget() }
        btnOpenDevActivator.setOnClickListener { showDeveloperActivatorDialog() }
        setupAntiDetectionCard()

        // Panel log: render isi yang sudah ada + dengarkan entri baru.
        // Pemilik HP selalu melihat apa yang diminta server (transparansi).
        logPauseBtn.setOnClickListener { toggleLogPause() }
        logClearBtn.setOnClickListener { clearLog() }
        logCopyBtn.setOnClickListener { copyLog() }
        AgentLog.listener = logListener
        // v0.9.7 — tampilkan sebab crash terakhir (bila ada). Sebelum ini,
        // exception yang menjatuhkan proses hilang bersama prosesnya, sehingga
        // gejala "klik Hubungkan → Langkah 1 mati" tidak bisa ditelusuri.
        AgentApp.takeLastCrash(this)?.let { crash ->
            AgentLog.add("crash sebelumnya", false, 0L, crash.replace("\n", "  |  "))
        }
        rerenderLog()
        // Dengarkan perubahan status langsung dari service di proses ini (realtime)
        AgentAccessibilityService.addStateListener(a11yUiListener)
        AdbPairingController.addStateListener(adbUiListener)


        // Auto-pairing via deep link (bila activity dibuka dari tautan dasbor).
        handlePairIntent(intent)
        refreshStatus()
    }

    // ---- Cek update APK (v0.7.0) ----
    private fun showVersionUpdateDialog() {
        val current = BuildConfig.VERSION_NAME
        val latest = AgentUpdateState.latestVersion
        val hasUpdate = latest.isNotEmpty() && AgentUpdateState.isNewer(current)
        val msg = buildString {
            append(getString(R.string.update_installed_format, current, BuildConfig.VERSION_CODE)).append("\n")
            if (hasUpdate) {
                append(getString(R.string.update_status_available, latest))
            } else if (latest.isNotEmpty()) {
                append(getString(R.string.update_status_latest))
            } else {
                append(getString(R.string.update_status_unchecked))
            }
        }

        val builder = MaterialAlertDialogBuilder(this)
            .setTitle(R.string.update_dialog_title)
            .setMessage(msg)
            .setPositiveButton(R.string.btn_check_update) { _, _ ->
                checkUpdateNow(silent = false)
            }
            .setNegativeButton(R.string.btn_close, null)

        if (hasUpdate && AgentUpdateState.apkUrl.isNotEmpty()) {
            builder.setNeutralButton(R.string.btn_download_update) { _, _ ->
                openApkDownload()
            }
        }
        builder.show()
    }

    private fun refreshUpdateState() {
        val current = BuildConfig.VERSION_NAME
        val latest = AgentUpdateState.latestVersion
        val hasUpdate = AgentUpdateState.isNewer(current)
        versionTv.text = if (hasUpdate) {
            "v$current ↑"
        } else {
            "v$current (${BuildConfig.VERSION_CODE})"
        }
        versionTv.contentDescription = if (hasUpdate) {
            getString(R.string.update_status_available, latest)
        } else {
            "v$current (${BuildConfig.VERSION_CODE})"
        }
        if (::tvUpdateStatus.isInitialized) {
            val includePre = AgentUpdateState.shouldIncludePrereleases(
                currentVersion = current,
                isDebugBuild = BuildConfig.DEBUG,
                wsUrl = loadWsUrl(),
                wsEnv = prefs().getString("ws_env", "").orEmpty()
            )
            val channelText = getString(if (includePre) R.string.update_channel_dev else R.string.update_channel_stable)
            val syncLine = when {
                updateCheckInFlight.get() -> getString(R.string.update_checking)
                hasUpdate -> getString(R.string.update_status_available, latest)
                latest.isNotEmpty() -> "${getString(R.string.update_status_latest)} (GitHub: v$latest)"
                AgentUpdateState.lastError.isNotEmpty() -> "Status: Gagal sinkron (${AgentUpdateState.lastError})"
                else -> getString(R.string.update_status_unchecked)
            }
            tvUpdateStatus.text = "Versi: v$current (${BuildConfig.VERSION_CODE}) • $channelText\n$syncLine"
            btnDownloadUpdate.visibility = if (hasUpdate && AgentUpdateState.apkUrl.isNotEmpty()) View.VISIBLE else View.GONE
        }
    }

    private fun checkUpdateNow(silent: Boolean = false, force: Boolean = false) {
        if (silent && !force && AgentUpdateState.shouldSkipAutoCheck()) {
            return
        }
        if (!updateCheckInFlight.compareAndSet(false, true)) {
            if (!silent) toast(getString(R.string.update_checking))
            return
        }
        if (::btnCheckUpdate.isInitialized) {
            btnCheckUpdate.isEnabled = false
        }
        refreshUpdateState()
        if (!silent) {
            toast(getString(R.string.update_checking))
        }
        Thread {
            try {
                val userAgent = "GoSosmedAgent/${BuildConfig.VERSION_NAME} (Android ${Build.VERSION.RELEASE}; ${Build.MODEL})"
                val current = BuildConfig.VERSION_NAME
                val includePre = AgentUpdateState.shouldIncludePrereleases(
                    currentVersion = current,
                    isDebugBuild = BuildConfig.DEBUG,
                    wsUrl = loadWsUrl(),
                    wsEnv = prefs().getString("ws_env", "").orEmpty()
                )

                var candidate: AgentUpdateState.ReleaseCandidate? = null
                val apiReq = okhttp3.Request.Builder()
                    .url(AgentUpdateState.GITHUB_RELEASES_API_URL)
                    .header("Accept", "application/vnd.github+json")
                    .header("User-Agent", userAgent)
                    .build()

                var fallbackNeeded = false
                try {
                    updateHttpClient.newCall(apiReq).execute().use { r ->
                        if (r.isSuccessful) {
                            val body = r.body?.string().orEmpty()
                            candidate = AgentUpdateState.selectBestRelease(body, includePre)
                        } else if (r.code == 403 || r.code == 429 || r.code == 404) {
                            fallbackNeeded = true
                        } else {
                            throw IllegalStateException("GitHub HTTP ${r.code}")
                        }
                    }
                } catch (e: Exception) {
                    if (e is IllegalStateException && e.message?.startsWith("GitHub HTTP ") == true) {
                        throw e
                    }
                    fallbackNeeded = true
                }

                if (fallbackNeeded || candidate == null) {
                    val atomReq = okhttp3.Request.Builder()
                        .url(AgentUpdateState.GITHUB_RELEASES_ATOM_URL)
                        .header("Accept", "application/atom+xml, application/xml, text/xml")
                        .header("User-Agent", userAgent)
                        .build()
                    updateHttpClient.newCall(atomReq).execute().use { lr ->
                        if (!lr.isSuccessful) throw IllegalStateException("GitHub Atom HTTP ${lr.code}")
                        val atomXml = lr.body?.string().orEmpty()
                        candidate = AgentUpdateState.selectBestReleaseFromAtom(atomXml, includePre)
                    }
                }

                val resolved = candidate
                if (resolved != null) {
                    AgentUpdateState.latestVersion = resolved.version
                    AgentUpdateState.apkUrl = resolved.apkUrl
                    AgentUpdateState.latestIsPrerelease = resolved.isPrerelease
                }
                AgentUpdateState.recordCheckSuccess()
                AgentUpdateState.persistToPrefs(prefs())

                val msg = if (AgentUpdateState.isNewer(current)) {
                    "Update tersedia: v${AgentUpdateState.latestVersion}"
                } else {
                    val synced = AgentUpdateState.latestVersion.ifEmpty { current }
                    "Sudah versi terbaru (GitHub: v$synced)"
                }
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    AgentLog.event("cek update${if (silent) " otomatis" else ""}: $msg")
                    if (!silent) {
                        Toast.makeText(this, msg, Toast.LENGTH_LONG).show()
                        showVersionUpdateDialog()
                    }
                }
            } catch (e: Exception) {
                AgentUpdateState.recordCheckFailure(e.message ?: e.javaClass.simpleName)
                AgentUpdateState.persistToPrefs(prefs())
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    AgentLog.event("cek update gagal: ${AgentUpdateState.lastError}")
                    if (!silent) {
                        toast("Gagal cek update: ${AgentUpdateState.lastError}")
                    }
                }
            } finally {
                updateCheckInFlight.set(false)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    if (::btnCheckUpdate.isInitialized) {
                        btnCheckUpdate.isEnabled = true
                    }
                    refreshUpdateState()
                }
            }
        }.start()
    }

    private fun openApkDownload() {
        val url = AgentUpdateState.apkUrl
        if (url.isEmpty()) {
            toast("Tautan unduhan APK belum tersedia — tekan Cek Update terlebih dahulu")
            return
        }
        try {
            startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        } catch (e: Exception) {
            Toast.makeText(this, "Tidak bisa membuka tautan unduhan", Toast.LENGTH_LONG).show()
        }
    }
    private fun showTrustAndLegalDialog() {
        val activeLang = prefs().getString("app_lang", "id") ?: "id"
        val isEn = activeLang.startsWith("en")
        val versionName = BuildConfig.VERSION_NAME
        val buildType = BuildConfig.BUILD_TYPE

        val title = if (isEn) "🛡️ Trust & Legal Center" else "🛡️ Pusat Kepercayaan & Legalitas"
        val btnGithub = if (isEn) getString(R.string.btn_view_github) else "Lihat di GitHub"
        val btnClose = if (isEn) getString(R.string.btn_close) else "Tutup"

        val message = if (isEn) {
            """
                <b>ℹ️ APPLICATION IDENTITY & SSoT</b><br/>
                • <b>Name:</b> GoSosmed Mobile Agent<br/>
                • <b>Version:</b> v$versionName (Build: $buildType)<br/>
                • <b>Release Channel:</b> Single Source of Truth (SSoT) on GitHub<br/>
                • <b>License:</b> Clean-Room Proprietary Framework with Open Transport Standards<br/>
                • <b>Binary Integrity:</b> Verified production keystore signature &amp; SHA-256 tags.<br/><br/>

                <b>🔒 PRIVACY POLICY &amp; SECURITY GUARANTEE</b><br/>
                • <b>Zero Password Theft:</b> All password inputs are automatically redacted to [REDACTED]. Credentials are never read or stored.<br/>
                • <b>Gallery Isolation:</b> Scoped Storage strictly restricts media staging to prefixes (gosmed_*, gososmed_*, reel_*, staged_*, post_*). Personal photos and camera media are 100% protected.<br/>
                • <b>Shell Security Guard:</b> Local ADB shell blocks destructive binaries and dangerous command patterns via <code>PrivilegedShell.BLOCKED_BINARIES</code> and <code>BLOCKED_PATTERNS</code> (reboot, dd, mkfs, su, fastboot, partition wipes).<br/><br/>

                <b>📜 TERMS OF SERVICE (ToS)</b><br/>
                • <b>Content Responsibility:</b> Operators retain sole control and accountability over all published creative assets and captions.<br/>
                • <b>Platform Compliance:</b> Automation is intended for ethical, legitimate operations adhering to official social media platform guidelines.<br/><br/>

                <b>⭐ OPEN TRANSPORT &amp; VERIFICATION</b><br/>
                • <b>Protocol:</b> Standard RFC WebSocket transport with deterministic state machines.<br/>
                • <b>Repository:</b> https://github.com/dedy45/gososmed-mobile-agent
            """.trimIndent()
        } else {
            """
                <b>ℹ️ TENTANG APLIKASI (ABOUT)</b><br/>
                • <b>Nama:</b> GoSosmed Mobile Agent<br/>
                • <b>Versi:</b> v$versionName (Build: $buildType)<br/>
                • <b>Kanal Rilis:</b> Single Source of Truth (SSoT) resmi di GitHub<br/>
                • <b>Arsitektur:</b> Clean-Room Automation Framework dengan protokol terbuka<br/>
                • <b>Integritas:</b> Tanda tangan rilis resmi terverifikasi &amp; checksum SHA-256 pada setiap rilis GitHub.<br/><br/>

                <b>🔒 KEBIJAKAN PRIVASI &amp; ANTI-SPYWARE</b><br/>
                • <b>Anti-Keylogger:</b> Seluruh input password diredaksi otomatis menjadi [REDACTED]. Kredensial tidak pernah dibaca atau disimpan.<br/>
                • <b>Proteksi Galeri Pribadi:</b> Hanya mengelola file staging (gosmed_*, gososmed_*, reel_*, staged_*, post_*). Foto &amp; video pribadi kamera 100% aman dan tidak pernah disentuh.<br/>
                • <b>Penjaga Keamanan Shell:</b> Shell ADB lokal memblokir biner dan pola perintah destruktif melalui <code>PrivilegedShell.BLOCKED_BINARIES</code> dan <code>BLOCKED_PATTERNS</code> (reboot, dd, mkfs, su, fastboot, hapus partisi).<br/><br/>

                <b>📜 KETENTUAN LAYANAN (TERMS OF SERVICE)</b><br/>
                • <b>Tanggung Jawab Konten:</b> Pengguna bertanggung jawab penuh atas materi konten, teks, dan media yang dipublikasikan.<br/>
                • <b>Kepatuhan Platform:</b> Automasi ditujukan untuk pengelolaan konten legal dan etis sesuai panduan resmi komunitas media sosial (Instagram, TikTok, YouTube).<br/><br/>

                <b>⭐ LISENSI &amp; VERIFIKASI GITHUB</b><br/>
                • <b>Lisensi:</b> Clean-Room Proprietary Framework with Open Transport Standards<br/>
                • <b>Repositori Resmi:</b> https://github.com/dedy45/gososmed-mobile-agent
            """.trimIndent()
        }

        try {
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Gosomed_TrustDialog)
                .setTitle(title)
                .setMessage(Html.fromHtml(message, Html.FROM_HTML_MODE_LEGACY))
                .setPositiveButton(btnGithub) { _, _ ->
                    try {
                        val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/dedy45/gososmed-mobile-agent"))
                        startActivity(intent)
                    } catch (t: Throwable) {
                        toast(if (isEn) "Failed to open web browser" else "Gagal membuka peramban web")
                    }
                }
                .setNegativeButton(btnClose, null)
                .show()
        } catch (t: Throwable) {
            Log.w("GoAgent", "showTrustAndLegalDialog error: ${t.message}")
        }
    }

    private fun showNavDropdownMenu(anchor: View) {
        val popup = androidx.appcompat.widget.PopupMenu(this, anchor)
        val activeLang = prefs().getString("app_lang", "id") ?: "id"
        val isEn = activeLang.startsWith("en")

        val menu = popup.menu
        menu.add(0, 1, 1, if (isEn) "ℹ️ About Application" else "ℹ️ Tentang Aplikasi (About)")
        menu.add(0, 2, 2, if (isEn) "🔒 Privacy Policy" else "🔒 Kebijakan Privasi")
        menu.add(0, 3, 3, if (isEn) "📜 Terms of Service" else "📜 Ketentuan Layanan (ToS)")
        menu.add(0, 4, 4, if (isEn) "⭐ License & GitHub Release" else "⭐ Lisensi & Verifikasi GitHub")
        menu.add(0, 5, 5, if (isEn) "🛡️ Complete Trust Center" else "🛡️ Pusat Kepercayaan Lengkap")
        menu.add(0, 6, 6, getString(R.string.menu_check_update))

        popup.setOnMenuItemClickListener { item ->
            when (item.itemId) {
                1 -> showAboutDetailDialog(isEn)
                2 -> showPrivacyPolicyDialog(isEn)
                3 -> showTermsOfServiceDialog(isEn)
                4 -> openGitHubRepository(isEn)
                5 -> showTrustAndLegalDialog()
                6 -> showVersionUpdateDialog()
            }
            true
        }
        popup.show()
    }

    private fun showAboutDetailDialog(isEn: Boolean) {
        val versionName = BuildConfig.VERSION_NAME
        val buildType = BuildConfig.BUILD_TYPE
        val title = if (isEn) "ℹ️ About Application" else "ℹ️ Tentang Aplikasi (About)"
        val msg = if (isEn) {
            """
                <b>GoSosmed Mobile Agent</b><br/>
                • <b>Version:</b> v$versionName (Build: $buildType)<br/>
                • <b>Release Channel:</b> Official SSoT via GitHub Releases<br/>
                • <b>Architecture:</b> Clean-Room Proprietary Automation Engine<br/>
                • <b>Transport:</b> Standard Outbound RFC WebSocket<br/>
                • <b>Integrity:</b> Verified production keystore signature &amp; SHA-256 tags.
            """.trimIndent()
        } else {
            """
                <b>GoSosmed Mobile Agent</b><br/>
                • <b>Versi:</b> v$versionName (Build: $buildType)<br/>
                • <b>Kanal Rilis:</b> SSoT resmi via GitHub Releases<br/>
                • <b>Arsitektur:</b> Clean-Room Automation Framework dengan protokol terbuka<br/>
                • <b>Transport:</b> Outbound WebSocket standar RFC<br/>
                • <b>Integritas:</b> Tanda tangan rilis resmi terverifikasi &amp; SHA-256 tags.
            """.trimIndent()
        }
        showMaterialDialog(title, msg, isEn)
    }

    private fun showPrivacyPolicyDialog(isEn: Boolean) {
        val title = if (isEn) "🔒 Privacy Policy & Security" else "🔒 Kebijakan Privasi & Keamanan"
        val msg = if (isEn) {
            """
                <b>Privacy Policy &amp; Security Guarantee:</b><br/><br/>
                1. <b>Zero Password Theft:</b> All password inputs are automatically redacted to <code>[REDACTED]</code>. Credentials are never read or stored.<br/><br/>
                2. <b>Gallery Isolation:</b> Scoped Storage strictly restricts media staging to prefixes (<code>gosmed_*</code>, <code>gososmed_*</code>, <code>reel_*</code>, <code>staged_*</code>, <code>post_*</code>). Personal photos and camera media are 100% protected.<br/><br/>
                3. <b>Shell Security Guard:</b> Local ADB shell blocks destructive binaries and dangerous command patterns via <code>PrivilegedShell.BLOCKED_BINARIES</code> and <code>BLOCKED_PATTERNS</code> (reboot, dd, mkfs, su, fastboot, partition wipes).
            """.trimIndent()
        } else {
            """
                <b>Kebijakan Privasi &amp; Komitmen Keamanan:</b><br/><br/>
                1. <b>Anti-Keylogger (Zero Password Theft):</b> Seluruh input password diredaksi otomatis menjadi <code>[REDACTED]</code>. Kredensial akun tidak pernah dibaca atau disimpan.<br/><br/>
                2. <b>Isolasi Galeri Pribadi (Scoped Storage Guard):</b> Aplikasi hanya mengelola berkas staging dengan awalan <code>gosmed_*</code>, <code>gososmed_*</code>, <code>reel_*</code>, <code>staged_*</code>, dan <code>post_*</code>. Foto &amp; video pribadi kamera 100% aman.<br/><br/>
                3. <b>Penjaga Keamanan Shell:</b> Shell ADB lokal memblokir biner dan pola perintah destruktif melalui <code>PrivilegedShell.BLOCKED_BINARIES</code> dan <code>BLOCKED_PATTERNS</code> (reboot, dd, mkfs, su, fastboot, hapus partisi).
            """.trimIndent()
        }
        showMaterialDialog(title, msg, isEn)
    }

    private fun showTermsOfServiceDialog(isEn: Boolean) {
        val title = if (isEn) "📜 Terms of Service" else "📜 Ketentuan Layanan (ToS)"
        val msg = if (isEn) {
            """
                <b>Terms of Service:</b><br/><br/>
                1. <b>Content Responsibility:</b> Operators retain sole control and accountability over published creative assets, captions, and links.<br/><br/>
                2. <b>Platform Compliance:</b> Automation is intended for ethical, legitimate operations adhering to official social media platform guidelines (Instagram, TikTok, YouTube).
            """.trimIndent()
        } else {
            """
                <b>Ketentuan Layanan (Terms of Service):</b><br/><br/>
                1. <b>Tanggung Jawab Konten:</b> Pengguna memegang kendali dan tanggung jawab penuh atas materi konten, teks, dan media yang dipublikasikan.<br/><br/>
                2. <b>Kepatuhan Platform:</b> Automasi ditujukan untuk pengelolaan konten legal dan etis sesuai panduan resmi komunitas media sosial (Instagram, TikTok, YouTube).
            """.trimIndent()
        }
        showMaterialDialog(title, msg, isEn)
    }

    private fun openGitHubRepository(isEn: Boolean) {
        try {
            val intent = Intent(Intent.ACTION_VIEW, Uri.parse("https://github.com/dedy45/gososmed-mobile-agent"))
            startActivity(intent)
        } catch (t: Throwable) {
            toast(if (isEn) "Failed to open web browser" else "Gagal membuka peramban web")
        }
    }

    private fun showMaterialDialog(title: String, htmlMessage: String, isEn: Boolean) {
        try {
            val btnGithub = if (isEn) getString(R.string.btn_view_github) else "Lihat di GitHub"
            val btnClose = if (isEn) getString(R.string.btn_close) else "Tutup"
            MaterialAlertDialogBuilder(this, R.style.ThemeOverlay_Gosomed_TrustDialog)
                .setTitle(title)
                .setMessage(Html.fromHtml(htmlMessage, Html.FROM_HTML_MODE_LEGACY))
                .setPositiveButton(btnGithub) { _, _ -> openGitHubRepository(isEn) }
                .setNegativeButton(btnClose, null)
                .show()
        } catch (t: Throwable) {
            Log.w("GoAgent", "showMaterialDialog error: ${t.message}")
        }
    }


    // ---- Tab & Sticky Bottom Navigation ----

    private fun setupTabs() {
        tabLayout.removeAllTabs()
        tabLayout.addTab(tabLayout.newTab().setText(R.string.tab_beranda))
        tabLayout.addTab(tabLayout.newTab().setText(R.string.tab_setup))
        tabLayout.addTab(tabLayout.newTab().setText(R.string.tab_diagnostik))
        tabLayout.addTab(tabLayout.newTab().setText(R.string.tab_log))
        tabLayout.addOnTabSelectedListener(object : TabLayout.OnTabSelectedListener {
            override fun onTabSelected(tab: TabLayout.Tab) = showPanel(tab.position)
            override fun onTabUnselected(tab: TabLayout.Tab) {}
            override fun onTabReselected(tab: TabLayout.Tab) {}
        })
        val savedTab = prefs().getInt("active_tab", 0).coerceIn(0, 3)
        showPanel(savedTab)
    }

    private fun showPanel(index: Int) {
        prefs().edit().putInt("active_tab", index).apply()
        panelBeranda.visibility = if (index == 0) View.VISIBLE else View.GONE
        panelSetup.visibility = if (index == 1) View.VISIBLE else View.GONE
        panelDiagnostik.visibility = if (index == 2) View.VISIBLE else View.GONE
        panelLog.visibility = if (index == 3) View.VISIBLE else View.GONE

        // Tab Diagnostik selalu menampilkan kondisi terkini saat dibuka (tanpa memaksa reconnect ADB).
        if (index == 2) {
            try { refreshHealthCheck(attemptReconnect = false) } catch (_: Throwable) {}
        }

        // Update Bottom Nav Bar Visual State (1: Beranda, 2: Setup, 3: Diagnostik, 4: Log)
        val primaryColor = ContextCompat.getColor(this, R.color.primary)
        val mutedColor = ContextCompat.getColor(this, R.color.text_secondary)

        btnNavHome.setBackgroundResource(if (index == 0) R.drawable.bg_bottom_nav_item_active else 0)
        btnNavSetup.setBackgroundResource(if (index == 1) R.drawable.bg_bottom_nav_item_active else 0)
        btnNavDiag.setBackgroundResource(if (index == 2) R.drawable.bg_bottom_nav_item_active else 0)
        btnNavLog.setBackgroundResource(if (index == 3) R.drawable.bg_bottom_nav_item_active else 0)

        ivNavHome.alpha = if (index == 0) 1.0f else 0.5f
        ivNavSetup.alpha = if (index == 1) 1.0f else 0.5f
        ivNavDiag.alpha = if (index == 2) 1.0f else 0.5f
        ivNavLog.alpha = if (index == 3) 1.0f else 0.5f

        tvNavHome.setTextColor(if (index == 0) primaryColor else mutedColor)
        tvNavSetup.setTextColor(if (index == 1) primaryColor else mutedColor)
        tvNavDiag.setTextColor(if (index == 2) primaryColor else mutedColor)
        tvNavLog.setTextColor(if (index == 3) primaryColor else mutedColor)

        tvNavHome.paint.isFakeBoldText = (index == 0)
        tvNavSetup.paint.isFakeBoldText = (index == 1)
        tvNavDiag.paint.isFakeBoldText = (index == 2)
        tvNavLog.paint.isFakeBoldText = (index == 3)

        btnNavMenu.setBackgroundResource(0)
        ivNavMenu.alpha = 0.5f
        tvNavMenu.setTextColor(mutedColor)
        tvNavMenu.paint.isFakeBoldText = false
        if (index == 0 || index == 1 || index == 2) {
            refreshStatus()
        }
    }

    // ---- Panel log (berwarna + jeda/salin/bersih) ----

    private fun colorFor(kind: AgentLog.Kind): Int = ContextCompat.getColor(this, when (kind) {
        AgentLog.Kind.OK -> R.color.log_ok
        AgentLog.Kind.ERR -> R.color.log_err
        AgentLog.Kind.INFO -> R.color.log_info
    })

    private fun renderEntry(sb: SpannableStringBuilder, e: AgentLog.Entry) {
        val start = sb.length
        sb.append(e.toString()).append("\n")
        sb.setSpan(
            ForegroundColorSpan(colorFor(e.kind)),
            start, sb.length, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE
        )
    }

    private fun rerenderLog() {
        logSb.clear()
        AgentLog.snapshot().forEach { renderEntry(logSb, it) }
        logTv.text = logSb
        updateLogCount()
        scrollLogToBottom()
    }

    private fun appendLogEntry(e: AgentLog.Entry) {
        if (logPaused) {
            pausedDirty = true
            updateLogCount()
            return
        }
        if (AgentLog.size() >= 30 || logSb.length > 8_000) {
            rerenderLog()
            return
        }
        renderEntry(logSb, e)
        logTv.text = logSb
        updateLogCount()
        scrollLogToBottom()
    }

    private fun toggleLogPause() {
        logPaused = !logPaused
        if (!logPaused && pausedDirty) {
            pausedDirty = false
            rerenderLog()
        }
        logPauseBtn.text = getString(if (logPaused) R.string.log_resume else R.string.log_pause)
        updateLogCount()
    }

    private fun clearLog() {
        AgentLog.clear()
        logPaused = false
        pausedDirty = false
        logPauseBtn.text = getString(R.string.log_pause)
        logSb.clear()
        logTv.text = logSb
        updateLogCount()
    }

    private fun copyLog() {
        val cm = getSystemService(ClipboardManager::class.java)
        cm.setPrimaryClip(
            ClipData.newPlainText("gososmed-agent-log", AgentLog.snapshot().joinToString("\n"))
        )
        toast("Log disalin ke clipboard")
    }

    private fun updateLogCount() {
        val suffix = when {
            logPaused && pausedDirty -> " · DIJEDA (ada entri baru)"
            logPaused -> " · DIJEDA"
            else -> ""
        }
        logCountTv.text = getString(R.string.log_lines_format, AgentLog.size()) + suffix
    }

    private fun scrollLogToBottom() {
        logScroll.post { logScroll.fullScroll(View.FOCUS_DOWN) }
    }

    // ---- Info perangkat & status izin ----

    private fun renderDeviceInfo() {
        val dm = resources.displayMetrics
        val (physW, physH) = PhysicalDisplayMetrics.getRealSize(this)
        deviceInfoTv.text = buildString {
            append("Model: ${Build.MANUFACTURER} ${Build.MODEL}".trim())
            append("\nAndroid: ${Build.VERSION.RELEASE} (API ${Build.VERSION.SDK_INT})")
            append("\nLayar: ${physW}×${physH} @ ${dm.density}x")
            append("\nID: $deviceId")
        }
    }

    private fun refreshPerms() {
        // v0.9.6 — PERBAIKAN REGRESI LANGKAH 1.
        //
        // v0.9.5 memakai `instance?.isServiceReady()`, yaitu
        // `rootInActiveWindow != null`. Nilai itu SEMENTARA null saat berpindah
        // activity, layar terkunci, atau app target FLAG_SECURE — sehingga
        // pengguna yang sudah mengaktifkan dengan benar tetap melihat
        // "BELUM AKTIF" dan dipaksa mengaktifkan ulang setiap pindah tab.
        //
        // Sumber kebenaran yang benar untuk IZIN adalah
        // `AgentAccessibilityService.isEnabled()` (flag `bound`), diperkuat
        // dengan pembacaan `Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES`
        // supaya status tetap benar walau OEM me-restart layanan di proses
        // terpisah. Kesiapan live (rootInActiveWindow) TIDAK lagi dipakai di
        // sini; ia tetap dipakai internal oleh perintah dump/tap.
        AgentAccessibilityService.reconcileFromSettings(this)
        val a11y = AgentAccessibilityService.isEnabled()
        val isModernAndroid = Build.VERSION.SDK_INT >= 33

        if (a11y) {
            permA11yTv.text = "${getString(R.string.step_1_title)} — ${getString(R.string.status_active_short)}"
            openA11yBtn.isEnabled = false
            openA11yBtn.text = getString(R.string.btn_already_active)
            openAppInfoBtn.visibility = View.GONE
            restrictedGuideLayout.visibility = View.GONE
        } else {
            val a11yBlocked = AgentAccessibilityService.isRestrictedBlocked(this)
            val a11yStatus = if (a11yBlocked) getString(R.string.status_a11y_blocked) else getString(R.string.status_inactive_short)
            permA11yTv.text = "${getString(R.string.step_1_title)} — $a11yStatus"
            openA11yBtn.isEnabled = true
            openA11yBtn.text = getString(if (isModernAndroid) R.string.btn_activate_a11y else R.string.btn_activate)

            if (isModernAndroid) {
                openAppInfoBtn.visibility = View.VISIBLE
                restrictedGuideLayout.visibility = View.VISIBLE
            } else {
                openAppInfoBtn.visibility = View.GONE
                restrictedGuideLayout.visibility = View.GONE
            }
        }
        // Baterai: cek nyata ke sistem (bukan tebakan).
        val pm = getSystemService(PowerManager::class.java)
        val batteryFree = pm?.isIgnoringBatteryOptimizations(packageName) == true
        permBatteryTv.text = "${getString(R.string.battery_title)} — ${getString(if (batteryFree) R.string.status_active_short else R.string.status_not_yet_short)}"
        batteryBtn.isEnabled = !batteryFree
        batteryBtn.text = getString(if (batteryFree) R.string.btn_already_exempt else R.string.btn_exempt)

        // Notifikasi: wajib hanya di Android 13+.
        val notifGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        permNotifTv.text = "${getString(R.string.notif_title)} — ${getString(if (notifGranted) R.string.status_active_short else R.string.status_not_yet_short)}"
        notifBtn.isEnabled = !notifGranted
        notifBtn.text = getString(if (notifGranted) R.string.btn_already_active else R.string.btn_allow)

        // v0.9.0 — Langkah 2 (WAJIB): izin overlay / Background Activity Launch.
        val overlayOk = AgentOverlay.canDraw(this)
        permOverlayTv.text = "${getString(R.string.step_2_title)} — ${getString(if (overlayOk) R.string.status_active_short else R.string.status_inactive_short)}"
        openOverlayBtn.isEnabled = !overlayOk
        openOverlayBtn.text = getString(if (overlayOk) R.string.btn_already_active else R.string.btn_activate)
        refreshImeStatus()
        refreshAdbStatus()
    }

    private fun refreshAdbStatus() {
        val st = AdbPairingController.status()
        val step3Title = getString(R.string.step_3_title)
        val label = when {
            st.connected -> "$step3Title — ${getString(R.string.status_adb_connected_short)}"
            st.paired -> "$step3Title — ${getString(R.string.status_adb_disconnected_short)}"
            else -> "$step3Title — ${getString(R.string.status_adb_unpaired_short)}"
        }
        adbStatusTv.text = label
        adbPairBtn.text = getString(if (st.connected) R.string.btn_reconnect else R.string.btn_connect)
        // Tombol "Putuskan" hanya berguna bila sudah pernah dipasangkan,
        // karena itulah yang menghapus identitas tersimpan.
        adbForgetBtn.visibility = if (st.paired) View.VISIBLE else View.GONE

        // Alasan spesifik ditampilkan supaya pemilik HP tahu langkah berikutnya.
        if (!st.connected && st.error.isNotEmpty()) {
            adbStatusTv.append("\n${adbReasonText(st.error)}")
        }
        refreshDevOptionsStatus()
        refreshAntiDetectionStatus()
    }

    private fun refreshDevOptionsStatus() {
        if (!::devOptionsStatusTv.isInitialized) return
        val enabled = DeveloperOptionsGuide.isDeveloperOptionsEnabled(this)
        val profile = DeveloperOptionsGuide.detectCurrentDevice()
        devOptionsStatusTv.text = if (enabled) {
            "Opsi Pengembang: AKTIF ✓ · ${profile.skinName}"
        } else {
            "Opsi Pengembang: BELUM AKTIF · ${profile.skinName} (${profile.deviceLabel})"
        }
        devOptionsStatusTv.setTextColor(
            ContextCompat.getColor(this, if (enabled) R.color.status_ok else R.color.status_warn)
        )
        btnOpenDevActivator.text = getString(
            if (enabled) R.string.btn_open_dev_guide else R.string.btn_open_dev_activator
        )
    }

    private fun showDeveloperActivatorDialog() {
        val profile = DeveloperOptionsGuide.detectCurrentDevice()
        val enabled = DeveloperOptionsGuide.isDeveloperOptionsEnabled(this)
        val msg = buildString {
            append("Perangkat terdeteksi:\n").append(profile.deviceLabel).append("\n")
            append("Antarmuka: ").append(profile.skinName).append("\n")
            append("Status Opsi Pengembang: ").append(if (enabled) "AKTIF ✓" else "BELUM AKTIF").append("\n\n")
            append("Android melarang aplikasi lain menyalakan Opsi Pengembang secara otomatis tanpa ADB/root yang sudah aktif. Ikuti langkah sesuai perangkat Anda:\n\n")
            append("1. Buka ").append(profile.menuPath).append(".\n")
            append("2. Ketuk baris \"").append(profile.targetRowName).append("\" sebanyak ")
                .append(profile.tapCountText).append(" sampai muncul pesan mode pengembang aktif.\n")
            append("3. Setelah aktif, buka ").append(profile.postEnableLocation)
                .append(" lalu aktifkan Debug nirkabel.")
            if (!profile.extraTip.isNullOrBlank()) {
                append("\n\nCatatan: ").append(profile.extraTip)
            }
        }
        MaterialAlertDialogBuilder(this)
            .setTitle("Aktifkan Opsi Pengembang")
            .setMessage(msg)
            .setPositiveButton("Buka Tentang Ponsel") { _, _ ->
                if (!DeveloperOptionsGuide.openAboutPhoneForBuildNumber(this)) {
                    toast("Buka ${profile.menuPath} secara manual")
                }
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    private fun setupAntiDetectionCard() {
        val manager = com.gososmed.agent.hiding.DynamicHidingManager.getInstance(applicationContext)
        switchAntiDetection.isChecked = manager.getConfig().masterEnabled
        switchAntiDetection.setOnCheckedChangeListener { _, isChecked ->
            val current = manager.getConfig()
            if (current.masterEnabled != isChecked) {
                Thread {
                    manager.saveConfig(current.copy(masterEnabled = isChecked))
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) refreshAntiDetectionStatus()
                    }
                }.start()
            }
        }
        btnManageAntiDetection.setOnClickListener {
            com.gososmed.agent.hiding.HidingUiController.showManagerDialog(this) {
                refreshAntiDetectionStatus()
            }
        }
        btnRestoreHidingNow.setOnClickListener {
            Thread {
                val ok = manager.restoreAll(force = true)
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    val err = manager.lastHidingError.ifEmpty { "Gagal memulihkan, pastikan ADB Langkah 3 aktif" }
                    toast(if (ok) "Pengaturan sistem dipulihkan" else err)
                    refreshAntiDetectionStatus()
                }
            }.start()
        }
        refreshAntiDetectionStatus()
    }

    private fun refreshAntiDetectionStatus() {
        if (!::antiDetectionStatusTv.isInitialized) return
        val manager = com.gososmed.agent.hiding.DynamicHidingManager.getInstance(applicationContext)
        val cfg = manager.getConfig()
        val adbReady = com.gososmed.agent.privileged.PrivilegedShellHolder.get().status().available
        val hasHidden = manager.hasHiddenSignals()
        if (switchAntiDetection.isChecked != cfg.masterEnabled) {
            switchAntiDetection.isChecked = cfg.masterEnabled
        }
        antiDetectionStatusTv.text = buildString {
            append(if (cfg.masterEnabled) "Aktif" else "Nonaktif")
            append(" · ${cfg.rules.size} app")
            append(" · ADB ").append(if (adbReady) "siap" else "belum aktif")
            if (manager.a11yPausedByHiding) {
                append("\nAksesibilitas sedang dijeda sementara untuk app target.")
            } else if (hasHidden) {
                append("\nSinyal debug sedang disembunyikan.")
            }
            if (manager.lastHidingError.isNotEmpty()) {
                append("\nKendala: ${manager.lastHidingError}")
            }
            append("\nTidak menembus Play Integrity atau deteksi root.")
        }
        btnRestoreHidingNow.visibility = if (hasHidden) View.VISIBLE else View.GONE
    }

    /**
     * Terjemahkan kode `adb_*` (kontrak §4.1) menjadi kalimat yang bisa
     * ditindak. Kode tak dikenal ditampilkan APA ADANYA, bukan disembunyikan —
     * menyembunyikan kode membuat penelusuran mustahil.
     */
    private fun adbReasonText(code: String): String {
        val bare = code.substringBefore(':').trim()
        // v0.9.8 — KEGAGALAN TEKNIS BUKAN "KODE SALAH". Tanpa cabang ini, kartu
        // status menyuruh pengguna membuat kode baru untuk kegagalan yang tidak
        // ada hubungannya dengan kode — persis kebingungan yang terjadi pada
        // v0.9.7 (NoSuchMethodException Conscrypt disajikan sebagai "buat kode
        // baru"). Pesannya sengaja menyebutkan bahwa kode pengguna benar.
        if (AdbPairingController.isTechnicalFailure(code)) {
            return "Pairing gagal karena masalah TEKNIS di APK ini — kode pairing Anda " +
                "TIDAK salah, jadi membuat kode baru tidak akan menolong.\n$code"
        }
        return when (bare) {
            "adb_not_paired" ->
                "Belum dihubungkan. Ketuk Hubungkan, lalu masukkan kode 6 angka dari Pengaturan > Opsi Pengembang > Debug nirkabel > Pairing baru."
            "adb_pair_failed" ->
                "Pairing gagal — kode salah atau sudah kedaluwarsa (berlaku 10 menit). Buat kode baru lalu coba lagi."
            "adb_auth_failed" ->
                "Kunci agent ditolak perangkat. Ketuk Putuskan, lalu Hubungkan lagi dengan kode baru."
            "adb_disconnected" ->
                "Sesi terputus. Biasanya karena Debug nirkabel mati (HP baru di-restart). Nyalakan lagi lalu Hubungkan."
            "adb_port_unknown" ->
                "Port Debug nirkabel tidak ditemukan otomatis. Isi alamat IP dan port secara manual di dialog Hubungkan."
            "adb_disabled" ->
                "Debug nirkabel sedang mati di HP. Nyalakan di Pengaturan > Opsi Pengembang."
            else -> code
        }
    }

    /**
     * v0.9.6 — ALUR PAIRING ala SHIZUKU (Notifikasi RemoteInput = jalur utama).
     *
     * CACAT v0.9.5 yang diperbaiki di sini:
     *
     *  1. `AdbPairingService.start(this)` lalu `startActivity(Settings)` pada
     *     BARIS BERIKUTNYA — keduanya dalam satu frame. Service memerlukan
     *     waktu untuk `startForeground()` dan memasang notifikasi; sementara
     *     Setelan sudah merebut fokus lebih dulu. Di sini kami memberi jeda
     *     pendek yang terukur supaya notifikasi benar-benar terpasang.
     *
     *  2. TIDAK ADA penjelasan apa pun kepada pengguna tentang APA yang harus
     *     dilakukan di layar Setelan, dan tentang KENAPA kode bisa berganti.
     *     Kami tampilkan dialog singkat 3 langkah — inilah bagian yang membuat
     *     alur ini benar-benar bisa dipakai orang biasa.
     */
    private fun showAdbPairDialog() {
        // v0.9.6 — PRASYARAT KERAS jalur utama (notifikasi).
        // Bila POST_NOTIFICATIONS belum diberikan pada Android 13+, notifikasi
        // pairing TIDAK AKAN TERLIHAT — dan karena itu jalur utamanya hilang.
        // Kami meminta izin lebih dulu, lalu membuka panduan setelahnya.
        if (Build.VERSION.SDK_INT >= 33 &&
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED
        ) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle("Izin Notifikasi diperlukan")
                .setMessage(
                    "Pairing memakai baris notifikasi untuk mengetik kode 6 angka tanpa " +
                        "menutup layar kode di Setelan. Tanpa izin Notifikasi, cara ini " +
                        "tidak bisa dipakai.\n\nKetuk \"Izinkan\" pada permintaan berikutnya."
                )
                .setPositiveButton("Lanjut") { _, _ ->
                    pendingPairAfterNotif = true
                    requestNotifPermission()
                }
                .setNegativeButton("Batal", null)
                .show()
            return
        }
        openAdbPairGuide()
    }

    private fun openAdbPairGuide() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Hubungkan Otomasi Lanjutan (ADB)")
            .setMessage(
                buildString {
                    append("Ikuti 3 langkah ini — jangan tutup layar kode di tengah jalan:\n\n")
                    append("1.  Di Setelan yang terbuka, masuk ke \"Debug nirkabel\".\n\n")
                    append("2.  Ketuk \"Pasangkan perangkat dengan kode pairing\".\n")
                    append("     Layar kode 6 angka muncul — BIARKAN TERBUKA.\n\n")
                    append("3.  Begitu dialog kode terbuka, agent mencoba membaca\n")
                    append("     port+kode otomatis lewat Aksesibilitas dan langsung\n")
                    append("     memasangkan. Jika pembacaan otomatis tidak tersedia\n")
                    append("     di OEM ini, tarik panel notifikasi lalu ketik 6 angka\n")
                    append("     di baris \"Ketik Kode Pairing\".\n\n")
                    append("     Cara itu TIDAK menutup layar kode di Setelan — jadi\n")
                    append("     kodenya tidak berganti. Justru JANGAN menutup layar itu.\n\n")
                    append("Port juga terdeteksi otomatis lewat mDNS; Anda tidak perlu\n")
                    append("mengetik IP atau port apa pun.")
                }
            )
            .setPositiveButton("Mengerti, buka Setelan") { _, _ ->
                // BARU setelah pengguna siap: nyalakan service...
                AdbPairingService.start(this)
                // ...beri waktu notifikasi terpasang, lalu navigasi.
                // 400 ms cukup karena onCreate/onStartCommand service
                // berjalan di main looper yang sama dan sudah dijadwalkan lebih
                // dulu daripada runnable ini.
                adbStatusTv.postDelayed({ openDeveloperSettingsForPairing() }, 400L)
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun openDeveloperSettingsForPairing() {
        // Shizuku-parity: Buka langsung sub-layar Wireless Debugging atau highlight barisnya
        val candidates = listOf(
            // 1. Shizuku TileService intent (membuka langsung dialog/halaman Wireless Debugging)
            Intent("android.service.quicksettings.action.QS_TILE_PREFERENCES").apply {
                putExtra(
                    Intent.EXTRA_COMPONENT_NAME,
                    android.content.ComponentName(
                        "com.android.settings",
                        "com.android.settings.development.qstile.DevelopmentTiles\$WirelessDebugging"
                    )
                )
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            // 2. AOSP standard intent
            Intent("android.settings.WIRELESS_DEBUGGING_SETTINGS").apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            // 3. Highlight toggle_adb_wireless di Opsi Pengembang (Shizuku pattern)
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                putExtra(":settings:fragment_args_key", "toggle_adb_wireless")
                putExtra(":settings:show_fragment_args", android.os.Bundle().apply {
                    putString(":settings:fragment_args_key", "toggle_adb_wireless")
                })
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            // 4. Opsi Pengembang biasa
            Intent(Settings.ACTION_APPLICATION_DEVELOPMENT_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            // 5. Setelan umum
            Intent(Settings.ACTION_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            }
        )
        for (intent in candidates) {
            try {
                startActivity(intent)
                return
            } catch (_: Exception) {
                // lanjut ke kandidat berikutnya
            }
        }
        toast("Buka Setelan > Opsi Pengembang > Debug nirkabel")
    }

    /**
     * Jalankan pairing di thread IO dengan umpan balik di UI.
     *
     * PESAN DIBUAT AKURAT: `pair()` mengembalikan hasil PAIRING, lalu
     * penyambungan berjalan di belakang (lihat AdbPairingController.pair —
     * alasan: batas 30 dtk command server). Jadi pesan sukses menyebut
     * pairing, dan status koneksi dibaca dari kartu status beberapa saat
     * kemudian — bukan diklaim "terhubung" padahal sesinya belum terbentuk.
     */
    private fun runAdbPair(host: String, port: Int, code: String) {
        AgentLog.event("otomasi lanjutan: pairing…")
        adbPairBtn.isEnabled = false
        adbStatusTv.text = "Otomasi Lanjutan (ADB) — PAIRING…"
        Thread {
            val (ok, reason) = AdbPairingController.pair(host, port, code)
            runOnUiThread {
                adbPairBtn.isEnabled = true
                if (ok) {
                    toast("Pairing berhasil — menyambung…")
                    AgentLog.event("otomasi lanjutan: pairing berhasil ✓ (menyambung)")
                } else {
                    toast(adbReasonText(reason))
                    AgentLog.event("otomasi lanjutan gagal: ${reason.ifEmpty { "tanpa alasan" }}")
                }
                refreshPerms()
                // Penyambungan berjalan di belakang; segarkan sekali lagi
                // supaya kartu status menampilkan keadaan sebenarnya.
                adbStatusTv.postDelayed({ refreshAdbStatus() }, 4_000)
            }
        }.start()
    }

    /** Konfirmasi sebelum menghapus identitas otomasi secara permanen. */
    private fun confirmAdbForget() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Putuskan otomasi lanjutan?")
            .setMessage(
                "Kunci otomasi di HP ini akan dihapus. Setelah itu Anda harus " +
                    "melakukan pairing ulang dengan kode baru dari Debug nirkabel.\n\n" +
                    "Otomasi dasar (Aksesibilitas) TIDAK terpengaruh dan tetap berjalan."
            )
            .setPositiveButton("Putuskan") { _, _ ->
                AdbPairingController.forget()
                AgentLog.event("otomasi lanjutan: diputuskan, kunci dihapus")
                refreshPerms()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    // ---- Auto-pairing (App Link & deep link dari dasbor) ----

    /**
     * Menangani `https://pair.bamsbung.id/pair-agent?...`,
     * `https://dev-pair.bamsbung.id/pair-agent?...`, dan `gososmed://pair?...`.
     * Validasi allowlist host dan enum `return_to` didelegasikan ke PairingLinkParser.
     */
    private fun handlePairIntent(intent: Intent?) {
        val rawUri = intent?.data?.toString() ?: return
        when (val result = PairingLinkParser.parseUri(rawUri, loadWsUrl(), BuildConfig.DEBUG)) {
            is PairingLinkParser.Result.NotPairingLink -> return
            is PairingLinkParser.Result.Rejected -> {
                intent.data = null
                AgentLog.event("tautan pairing ditolak (${result.reason}): ${result.detail}")
                toast(getString(R.string.pair_link_rejected_toast, result.detail))
            }
            is PairingLinkParser.Result.Valid -> {
                intent.data = null
                dispatchParsedPairingLink(result.link)
            }
        }
    }

    private fun dispatchParsedPairingLink(link: PairingLinkParser.ParsedPairingLink) {
        if (link.requiresUserConfirmation) {
            androidx.appcompat.app.AlertDialog.Builder(this)
                .setTitle(R.string.pair_link_lan_confirm_title)
                .setMessage(getString(R.string.pair_link_lan_confirm_msg, link.wsUrl, link.code))
                .setPositiveButton(R.string.btn_connect) { _, _ ->
                    applyParsedPairingLink(link)
                }
                .setNegativeButton(R.string.btn_close, null)
                .show()
            return
        }
        applyParsedPairingLink(link)
    }

    private fun applyParsedPairingLink(link: PairingLinkParser.ParsedPairingLink) {
        if (::envToggleGroup.isInitialized) {
            if (link.env == PairingLinkParser.TargetEnv.DEV) {
                envToggleGroup.check(R.id.btnEnvDev)
            } else {
                envToggleGroup.check(R.id.btnEnvProd)
            }
        }
        if (::pairCodeEt.isInitialized) {
            pairCodeEt.setText(link.code)
        }
        val returnUrl = link.buildReturnUrl()
        pendingReturn = if (returnUrl != null) {
            PendingReturn(
                pairingCode = link.code,
                returnUrl = returnUrl,
                twaPackage = link.env.twaPackage,
                preservePlayTwa = link.surface == PairingLinkParser.ClientSurface.PLAY_TWA,
                expiresAtMs = System.currentTimeMillis() + 30_000L
            )
        } else {
            null
        }
        AgentLog.event("tautan pairing diterima (${link.env.wireValue}) — menghubungkan otomatis…")
        doConnect(link.wsUrl, link.code, allowEnvFallback = !link.explicitEnv)
    }

    private fun hasCoreAutomationPermissions(): Boolean {
        val a11yReady = AgentAccessibilityService.isEnabled()
        val overlayReady = AgentOverlay.canDraw(this)
        val pm = getSystemService(android.os.PowerManager::class.java)
        val batteryFree = pm?.isIgnoringBatteryOptimizations(packageName) == true
        return a11yReady && overlayReady && batteryFree
    }

    private fun maybeConsumePendingReturn(pairedCode: String) {
        val pending = pendingReturn ?: return
        if (System.currentTimeMillis() > pending.expiresAtMs) {
            pendingReturn = null
            return
        }
        if (pairedCode.isEmpty() || !pairedCode.equals(pending.pairingCode, ignoreCase = true)) {
            return
        }
        if (!hasCoreAutomationPermissions()) {
            // Biarkan pengguna menyelesaikan izin wajib dasar di wizard Agent; tombol Buka Dasbor tetap tersedia.
            pendingReturn = null
            return
        }
        // Konsumsi sekali pakai sebelum membuka dasbor agar reconnect rutin tidak pernah menarik user kembali.
        pendingReturn = null
        toast(getString(R.string.pair_auto_return_toast))
        openDashboard(pending.returnUrl, pending.twaPackage, pending.preservePlayTwa)
    }

    private fun openDashboardForCurrentEnv() {
        val currentEnv = PairingLinkParser.inferEnvFromUrl(loadWsUrl())
        val twaInstalled = isPackageInstalled(currentEnv.twaPackage)
        val url = if (twaInstalled) {
            "${currentEnv.dashboardBaseUrl}?source=play_twa"
        } else {
            currentEnv.dashboardBaseUrl
        }
        openDashboard(url, currentEnv.twaPackage, preservePlayTwa = twaInstalled)
    }

    private fun isPackageInstalled(pkg: String): Boolean {
        return try {
            packageManager.getLaunchIntentForPackage(pkg) != null
        } catch (_: Throwable) {
            false
        }
    }

    private fun openDashboard(url: String, twaPackage: String, preservePlayTwa: Boolean) {
        val finalUrl = if (preservePlayTwa && !url.contains("source=play_twa")) {
            val sep = if (url.contains('?')) "&" else "?"
            "$url${sep}source=play_twa"
        } else {
            url
        }
        val uri = Uri.parse(finalUrl)

        // 1) Prioritaskan GoSosmed TWA Client jika terpasang (proses terpisah, 0 WebView di Agent).
        if (isPackageInstalled(twaPackage)) {
            try {
                val twaIntent = Intent(Intent.ACTION_VIEW, uri).apply {
                    setPackage(twaPackage)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                }
                startActivity(twaIntent)
                return
            } catch (t: Throwable) {
                AgentLog.event("openDashboard TWA fallback ke Custom Tabs: ${t.message}")
            }
        }

        // 2) Chrome Custom Tabs (berjalan di proses Chrome, mewarisi sesi login Google & cookie).
        try {
            val darkColors = androidx.browser.customtabs.CustomTabColorSchemeParams.Builder()
                .setToolbarColor(0xFF09090B.toInt())
                .setNavigationBarColor(0xFF09090B.toInt())
                .build()
            val customTabsIntent = androidx.browser.customtabs.CustomTabsIntent.Builder()
                .setDefaultColorSchemeParams(darkColors)
                .setShowTitle(true)
                .build()
            customTabsIntent.launchUrl(this, uri)
            return
        } catch (t: Throwable) {
            AgentLog.event("openDashboard Custom Tabs gagal, fallback browser: ${t.message}")
        }

        // 3) Fallback browser sistem (tidak pernah silent return / uncaught crash).
        try {
            startActivity(Intent(Intent.ACTION_VIEW, uri).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (t: Throwable) {
            AgentLog.event("openDashboard gagal membuka browser: ${t.message}")
            toast(getString(R.string.dashboard_open_failed_toast))
        }
    }

    private fun requestBatteryExemption() {
        try {
            val i = Intent(Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS)
                .setData(Uri.parse("package:$packageName"))
            startActivity(i)
        } catch (e: Exception) {
            // Beberapa ROM menolak intent langsung — buka halaman setelan saja.
            try {
                startActivity(Intent(Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS))
            } catch (e2: Exception) {
                toast("Buka Setelan → Baterai → bebaskan Agent GoSosmed")
            }
        }
    }

    private fun requestNotifPermission() {
        if (Build.VERSION.SDK_INT >= 33) {
            requestPermissions(arrayOf(Manifest.permission.POST_NOTIFICATIONS), 1001)
        }
    }

    // ---- Izin "tampil di atas app lain" (v0.7.1, PENENTU harvest) ----

    /**
     * Tanpa izin ini agent TIDAK BISA membuka app target dari server: Android
     * memblokir Background Activity Launch dan permintaan launch ditelan tanpa
     * error (insiden produksi 2026-09-11: kelima platform gagal, layar tetap
     * di launcher). Izin overlay adalah pengecualian BAL resmi — pola yang
     * dipakai mobilerun-portal. Karena itu izin ini diminta SEKALI per sesi
     * secara proaktif, bukan disembunyikan di tab Setup.
     */
    private fun maybeAskOverlay() {
        if (AgentOverlay.canDraw(this) || overlayAsked) return
        overlayAsked = true
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle("Satu izin lagi agar otomasi bisa jalan")
            .setMessage(
                "Agent GoSosmed butuh izin \"Tampilkan di atas aplikasi lain\".\n\n" +
                    "Tanpa izin ini Android memblokir agent saat membuka " +
                    "Instagram/TikTok/Facebook/Threads/YouTube, sehingga cek sesi " +
                    "selalu gagal." +
                    if (isXiaomiFamily()) {
                        "\n\nKhusus MIUI/HyperOS: di halaman izin aplikasi, nyalakan juga " +
                            "\"Tampilkan jendela pop-up saat berjalan di latar belakang\" " +
                            "dan \"Mulai otomatis\" (Autostart)."
                    } else {
                        ""
                    }
            )
            .setPositiveButton("Buka Setelan") { _, _ -> openOverlaySettings() }
            .setNegativeButton("Nanti", null)
            .show()
    }

    private fun openOverlaySettings() {
        try {
            startActivity(
                Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION)
                    .setData(Uri.parse("package:$packageName"))
            )
        } catch (e: Exception) {
            // Sebagian ROM menolak intent per-package — buka daftar umumnya.
            try {
                startActivity(Intent(Settings.ACTION_MANAGE_OVERLAY_PERMISSION))
            } catch (e2: Exception) {
                toast("Buka Setelan → Aplikasi → Agent GoSosmed → Tampilkan di atas aplikasi lain")
            }
        }
    }

    private fun isXiaomiFamily(): Boolean {
        val m = Build.MANUFACTURER.lowercase()
        return m.contains("xiaomi") || m.contains("redmi") || m.contains("poco")
    }
    /**
     * Panduan pembukaan Restricted Settings (Setelan Dibatasi) pada Android 13+.
     *
     * Menu ⋮ (tiga titik) di Info Aplikasi HANYA BISA DIBUKA SEKALI oleh Android.
     * Bila pengguna menutupnya tanpa memilih "Izinkan setelan yang dibatasi", menu
     * tersebut hilang permanen. Dialog ini memperingatkan secara keras sebelum
     * mengarahkan pengguna ke ACTION_APPLICATION_DETAILS_SETTINGS.
     */
    private fun showRestrictedSettingsGuideDialog() {
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(R.string.dialog_restricted_title)
            .setMessage(R.string.dialog_restricted_message)
            .setPositiveButton(R.string.btn_open_app_settings) { _, _ ->
                try {
                    val intent = Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS).apply {
                        data = Uri.fromParts("package", packageName, null)
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    }
                    startActivity(intent)
                } catch (e: Exception) {
                    AgentLog.event("gagal buka app details: ${e.message}")
                    try {
                        startActivity(Intent(Settings.ACTION_SETTINGS))
                    } catch (e2: Throwable) {
                        toast("Buka Setelan → Aplikasi → GoSosmed Agent secara manual")
                    }
                }
            }
            .setNegativeButton(R.string.btn_close, null)
            .show()
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        refreshPerms()
        if (requestCode == 1001) {
            val granted = grantResults.isNotEmpty() &&
                grantResults[0] == PackageManager.PERMISSION_GRANTED
            val wasPendingPair = pendingPairAfterNotif
            pendingPairAfterNotif = false
            if (granted) {
                if (wasPendingPair) openAdbPairGuide()
            } else {
                val blocked = Build.VERSION.SDK_INT >= 33 &&
                    !shouldShowRequestPermissionRationale(android.Manifest.permission.POST_NOTIFICATIONS)
                if (blocked) {
                    toast("Izin Notifikasi diblokir — aktifkan di Setelan Notifikasi aplikasi")
                    try {
                        val i = Intent(Settings.ACTION_APP_NOTIFICATION_SETTINGS).apply {
                            putExtra(Settings.EXTRA_APP_PACKAGE, packageName)
                        }
                        startActivity(i)
                    } catch (_: Throwable) {
                        try {
                            startActivity(Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null)))
                        } catch (_: Throwable) {}
                    }
                } else {
                    toast("Tanpa izin Notifikasi, pairing lewat notifikasi tidak bisa dipakai.")
                }
            }
        }
    }

    private fun refreshStatus() {
        // v0.9.6 — status banner memakai definisi izin yang benar (lihat
        // refreshPerms); bukan kesiapan live yang fluktuatif.
        AgentAccessibilityService.reconcileFromSettings(this)
        val a11yReady = AgentAccessibilityService.isEnabled()
        val paired = loadPairingCode().isNotEmpty()
        val svc = AgentForegroundService.instance
        val wsConnected = svc?.getWsClient()?.isConnected() == true
        val effectiveStatus = lastStatus.ifEmpty { svc?.getLastWsStatus().orEmpty() }
        when {
            wsConnected || effectiveStatus.contains("paired") || effectiveStatus == "connected" -> {
                statusBigTv.text = getString(R.string.status_connected)
                statusBigTv.setTextColor(ContextCompat.getColor(this, R.color.status_ok))
            }
            effectiveStatus.contains("connecting") || effectiveStatus.contains("menghubungkan") -> {
                statusBigTv.text = getString(R.string.status_connecting)
                statusBigTv.setTextColor(ContextCompat.getColor(this, R.color.status_warn))
            }
            effectiveStatus.contains("ditolak") || effectiveStatus.contains("stopped") ||
                effectiveStatus.contains("disconnected") || effectiveStatus.contains("closed") -> {
                statusBigTv.text = getString(R.string.status_disconnected)
                statusBigTv.setTextColor(ContextCompat.getColor(this, R.color.status_err))
            }
            else -> {
                statusBigTv.text = getString(R.string.status_not_connected)
                statusBigTv.setTextColor(ContextCompat.getColor(this, R.color.status_idle))
            }
        }
        statusTv.text = buildString {
            append(getString(if (a11yReady) R.string.status_a11y_ok else R.string.status_a11y_off))
            if (paired) append("\n").append(getString(R.string.status_code_saved))
        }
        refreshPerms()
        refreshTelemetry()
    }

    private val telemetryRefreshInFlight = java.util.concurrent.atomic.AtomicBoolean(false)

    private fun refreshTelemetry() {
        if (telemetryExecutor.isShutdown) return
        if (!telemetryRefreshInFlight.compareAndSet(false, true)) return
        try {
            telemetryExecutor.execute {
                try {
                    val snap = DeviceTelemetryHelper.getSnapshot(applicationContext)
                    runOnUiThread {
                        if (!isFinishing && !isDestroyed) {
                            applyTelemetrySnapshot(snap)
                        }
                    }
                } finally {
                    telemetryRefreshInFlight.set(false)
                }
            }
        } catch (_: Throwable) {
            telemetryRefreshInFlight.set(false)
        }
    }

    private fun applyTelemetrySnapshot(snap: DeviceTelemetryHelper.TelemetrySnapshot) {
        // Baterai & status charging
        val chargingStr = getString(if (snap.isCharging) R.string.telemetry_battery_charging else R.string.telemetry_battery_discharging)
        val batteryVal = if (snap.batteryPct >= 0) "${snap.batteryPct}%$chargingStr" else "N/A"
        tvTelemetryBattery.text = getString(R.string.telemetry_battery_format, batteryVal)
        tvTelemetryBatteryAlert.visibility = if (!snap.isCharging && snap.batteryPct in 0..20) View.VISIBLE else View.GONE

        // Suhu perangkat
        val tempColor = if (snap.temperatureCelsius >= 40.0f) {
            ContextCompat.getColor(this, R.color.status_err)
        } else {
            ContextCompat.getColor(this, R.color.text_primary)
        }
        val tempState = getString(if (snap.temperatureCelsius >= 40.0f) R.string.telemetry_temp_hot else R.string.telemetry_temp_normal)
        val tempStr = String.format(Locale.US, "%.1f", snap.temperatureCelsius)
        tvTelemetryTemp.text = getString(R.string.telemetry_temp_format, tempStr, tempState)
        tvTelemetryTemp.setTextColor(tempColor)

        // Memori RAM proses Agent vs RAM Sistem OS
        val agentRamStr = DeviceTelemetryHelper.formatAgentRam(snap.agentPssKb, snap.agentJavaHeapMb)
        val sysRamStr = DeviceTelemetryHelper.formatSystemRam(snap.systemRamUsedBytes, snap.systemRamTotalBytes)
        tvTelemetryRam.text = getString(R.string.telemetry_ram_format, agentRamStr, sysRamStr)

        // CPU Cores, Status Termal OS, & Mode Lease Daya
        val thermalLabelRes = when (snap.thermalLevel) {
            DeviceTelemetryHelper.ThermalLevel.NORMAL -> R.string.telemetry_thermal_normal
            DeviceTelemetryHelper.ThermalLevel.WARM -> R.string.telemetry_thermal_warm
            DeviceTelemetryHelper.ThermalLevel.HOT -> R.string.telemetry_thermal_hot
            DeviceTelemetryHelper.ThermalLevel.THROTTLING -> R.string.telemetry_thermal_throttling
            DeviceTelemetryHelper.ThermalLevel.CRITICAL -> R.string.telemetry_thermal_critical
        }
        val powerLabelRes = if (snap.powerLeaseActive) R.string.telemetry_power_active else R.string.telemetry_power_idle
        tvTelemetryCpu.text = getString(
            R.string.telemetry_cpu_format,
            snap.cpuCores,
            getString(thermalLabelRes),
            getString(powerLabelRes)
        )
        val cpuColor = when (snap.thermalLevel) {
            DeviceTelemetryHelper.ThermalLevel.THROTTLING,
            DeviceTelemetryHelper.ThermalLevel.CRITICAL -> ContextCompat.getColor(this, R.color.status_err)
            DeviceTelemetryHelper.ThermalLevel.HOT -> ContextCompat.getColor(this, R.color.status_warn)
            else -> ContextCompat.getColor(this, R.color.text_primary)
        }
        tvTelemetryCpu.setTextColor(cpuColor)

        // Jaringan & latensi
        val latencyStr = if (snap.pingLatencyMs >= 0) "${snap.pingLatencyMs}ms" else getString(R.string.telemetry_network_waiting)
        tvTelemetryNetwork.text = getString(R.string.telemetry_network_format, snap.wifiSsid, latencyStr)

        // Sinkronisasi data ke Server Mode Overlay jika sedang aktif
        if (serverModeOverlay.visibility == View.VISIBLE) {
            serverClockTv.text = SimpleDateFormat("HH:mm:ss", Locale.US).format(Date())
            serverInfoTv.text = getString(R.string.server_overlay_info_format, snap.batteryPct, tempStr, latencyStr)
        }
    }

    /**
     * Menyusun laporan kesehatan dari kondisi nyata subsistem.
     * Tidak menampilkan data sensitif; hanya status boolean + detail singkat.
     */
    private fun buildHealthReport(): HealthReport {
        AgentAccessibilityService.reconcileFromSettings(this)
        val ws = AgentForegroundService.instance?.getWsClient()
        val pm = getSystemService(PowerManager::class.java)
        val notifGranted = Build.VERSION.SDK_INT < 33 ||
            checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED
        val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get().status()
        val isAdbTrulyConnected = shell.available && shell.connected && shell.uid >= 0
        val phantomDisabled = if (isAdbTrulyConnected) {
            com.gososmed.agent.privileged.PhantomProcessGuard.isMonitorDisabled()
        } else {
            false
        }
        val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? android.view.inputmethod.InputMethodManager
        val enabledImes = imm?.enabledInputMethodList ?: emptyList()
        val imeRegistered = enabledImes.any {
            it.id == com.gososmed.agent.input.GoSosmedInputMethodService.IME_ID ||
            it.packageName == packageName
        }
        val serverRunning = com.gososmed.agent.capture.LocalWebServer.isRunning
        val pin = com.gososmed.agent.capture.LocalWebServer.currentPin()
        val inputs = HealthReport.HealthInputs(
            a11yAlive = AgentAccessibilityService.isServiceAlive(),
            a11yReady = AgentAccessibilityService.isReady(),
            a11yEnabled = AgentAccessibilityService.isEnabled(),
            wsConnected = ws?.isConnected() == true,
            overlayOk = AgentOverlay.canDraw(this),
            batteryFree = pm?.isIgnoringBatteryOptimizations(packageName) == true,
            notifGranted = notifGranted,
            adbAvailable = shell.available,
            adbConnected = shell.connected,
            adbPaired = shell.paired,
            adbUid = shell.uid,
            adbPort = shell.port,
            phantomDisabled = phantomDisabled,
            imeRegistered = imeRegistered,
            localServerRunning = serverRunning,
            localServerPinActive = pin.isNotEmpty(),
            localServerClients = com.gososmed.agent.capture.LocalWebServer.clientCount,
            localServerTriggeredRemotely = com.gososmed.agent.capture.LocalWebServer.startSource == com.gososmed.agent.capture.LocalWebServer.StartSource.REMOTE_COMMAND,
            captureAlive = com.gososmed.agent.capture.CaptureService.instance != null,
            errorLines = AgentLog.recentErrors(limit = 8),
            devOptionsEnabled = DeveloperOptionsGuide.isDeveloperOptionsEnabled(this)
        )
        return HealthReport.fromInputs(inputs)
    }

    private fun refreshHealthCheck(attemptReconnect: Boolean = true) {
        if (!healthCheckInFlight.compareAndSet(false, true)) return
        btnHealthRefresh.isEnabled = false
        btnHealthRefresh.text = "Memeriksa…"
        Thread {
            try {
                // 1. Reconcile accessibility from system settings
                AgentAccessibilityService.reconcileFromSettings(this)
                // 2. Auto-reconnect ADB hanya jika diminta eksplisit dan perangkat pernah pairing
                if (attemptReconnect) {
                    val shellStatus = com.gososmed.agent.privileged.PrivilegedShellHolder.get().status()
                    if (shellStatus.paired && !shellStatus.connected) {
                        com.gososmed.agent.privileged.AdbPairingController.ensureConnected(2000L)
                    }
                }
                // 3. Bangun health report segar
                val report = buildHealthReport()
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    tvHealthSummary.text = report.summary()
                    tvHealthRows.text = report.rowsText()
                    tvHealthErrors.text = report.errorsText()
                    refreshTelemetry()
                    btnHealthRefresh.isEnabled = true
                    btnHealthRefresh.text = getString(R.string.btn_recheck)
                    if (attemptReconnect) toast("Status diagnostik diperbarui ✓")
                }
            } catch (t: Throwable) {
                runOnUiThread {
                    if (isFinishing || isDestroyed) return@runOnUiThread
                    tvHealthSummary.text = "⚠️ Pemeriksaan gagal"
                    tvHealthRows.text = t.message ?: t.javaClass.simpleName
                    tvHealthErrors.text = "Tidak ada error."
                    refreshTelemetry()
                    btnHealthRefresh.isEnabled = true
                    btnHealthRefresh.text = getString(R.string.btn_recheck)
                }
            } finally {
                healthCheckInFlight.set(false)
            }
        }.start()
    }

    private fun performEchoTest() {
        btnEchoTest.isEnabled = false
        btnEchoTest.text = getString(R.string.btn_echo_testing)
        val client = AgentForegroundService.instance?.getWsClient()
        if (client != null && client.isConnected()) {
            client.sendEchoPing { rttMs ->
                runOnUiThread {
                    btnEchoTest.isEnabled = true
                    btnEchoTest.text = getString(R.string.btn_echo_test)
                    vibrateFeedback()
                    if (rttMs >= 0) {
                        toast("✓ Latensi Ping RTT Server: ${rttMs}ms")
                    } else {
                        toast("Gagal mendapatkan respons echo dari server")
                    }
                    refreshTelemetry()
                }
            }
        } else {
            // Pengukuran latensi soket jaringan nyata jika server WebSocket GoSosmed belum tersambung
            Thread {
                val start = System.currentTimeMillis()
                val reachable = try {
                    val sock = java.net.Socket()
                    sock.connect(java.net.InetSocketAddress("1.1.1.1", 53), 2500)
                    sock.close()
                    true
                } catch (_: Exception) { false }
                val rtt = System.currentTimeMillis() - start
                runOnUiThread {
                    btnEchoTest.isEnabled = true
                    btnEchoTest.text = getString(R.string.btn_echo_test)
                    vibrateFeedback()
                    if (reachable) {
                        toast("✓ Latensi Internet: ${rtt}ms (WebSocket Server belum login)")
                    } else {
                        toast("Perangkat offline — periksa koneksi internet/Wi-Fi")
                    }
                    refreshTelemetry()
                }
            }.start()
        }
    }

    private fun vibrateFeedback() {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val vm = getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as? android.os.VibratorManager
                vm?.defaultVibrator
            } else {
                @Suppress("DEPRECATION")
                getSystemService(Context.VIBRATOR_SERVICE) as? android.os.Vibrator
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                vibrator?.vibrate(android.os.VibrationEffect.createOneShot(45, android.os.VibrationEffect.DEFAULT_AMPLITUDE))
            } else {
                @Suppress("DEPRECATION")
                vibrator?.vibrate(45)
            }
        } catch (_: Throwable) {}
    }

    private fun startQrScan() {
        val isEn = (prefs().getString("app_lang", "id") ?: "id").startsWith("en")
        val options = if (isEn) {
            arrayOf(
                "⚡ In-App Auto QR Scanner (Recommended)",
                "🔍 Open Google Lens Camera",
                "📱 Open Native QR Scanner / AI Camera"
            )
        } else {
            arrayOf(
                "⚡ Scan QR Otomatis di Aplikasi (Disarankan)",
                "🔍 Buka Kamera Google Lens",
                "📱 Buka Pemindai QR Bawaan HP / Kamera AI"
            )
        }
        androidx.appcompat.app.AlertDialog.Builder(this)
            .setTitle(if (isEn) "Select QR Code Scanner" else "Pilih Metode Scan QR Code")
            .setItems(options) { _, which ->
                when (which) {
                    0 -> startInAppGmsQrScan()
                    1 -> openGoogleLensCamera()
                    2 -> openNativeQrScannerOrFullCamera()
                }
            }
            .setNegativeButton(if (isEn) "Cancel" else "Batal", null)
            .show()
    }

    private fun startInAppGmsQrScan() {
        try {
            val options = com.google.mlkit.vision.codescanner.GmsBarcodeScannerOptions.Builder()
                .setBarcodeFormats(com.google.mlkit.vision.barcode.common.Barcode.FORMAT_QR_CODE)
                .enableAutoZoom()
                .build()
            val scanner = com.google.mlkit.vision.codescanner.GmsBarcodeScanning.getClient(this, options)
            scanner.startScan()
                .addOnSuccessListener { barcode ->
                    val raw = barcode.rawValue?.trim().orEmpty()
                    if (raw.isNotEmpty()) {
                        handleScannedPairCode(raw)
                    }
                }
                .addOnFailureListener {
                    // Jika modul Play Services belum siap, otomatis alihkan ke Google Lens / Pemindai Bawaan
                    openGoogleLensCamera()
                }
        } catch (_: Throwable) {
            openGoogleLensCamera()
        }
    }

    private fun openGoogleLensCamera() {
        val candidates = listOf(
            Intent(Intent.ACTION_VIEW, Uri.parse("googleapp://lens")).apply {
                setPackage("com.google.android.googlequicksearchbox")
            },
            Intent(Intent.ACTION_VIEW, Uri.parse("googleapp://lens")),
            packageManager.getLaunchIntentForPackage("com.google.ar.lens")
        ).filterNotNull()

        for (intent in candidates) {
            try {
                intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                startActivity(intent)
                toast("Arahkan Google Lens ke QR Code di dasbor GoSosmed")
                return
            } catch (_: Throwable) {}
        }
        openNativeQrScannerOrFullCamera()
    }

    private fun openNativeQrScannerOrFullCamera() {
        // 1) Prioritaskan aplikasi pemindai QR resmi bawaan OEM (mis. Xiaomi Scanner)
        val scannerPackages = listOf(
            "com.xiaomi.scanner",
            "com.miui.qr",
            "com.coloros.ocrscanner",
            "com.oplus.scanner",
            "com.sec.android.app.qragent"
        )
        for (pkg in scannerPackages) {
            try {
                val launchIntent = packageManager.getLaunchIntentForPackage(pkg)
                if (launchIntent != null) {
                    launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    startActivity(launchIntent)
                    toast("Arahkan pemindai QR ke dasbor GoSosmed")
                    return
                }
            } catch (_: Throwable) {}
        }

        // 2) Gunakan INTENT_ACTION_STILL_IMAGE_CAMERA (mode kamera penuh dengan AI/QR aktif),
        //    BUKAN ACTION_IMAGE_CAPTURE (yang mematikan fitur deteksi QR & Google Lens!).
        try {
            val fullCam = Intent(android.provider.MediaStore.INTENT_ACTION_STILL_IMAGE_CAMERA).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            }
            startActivity(fullCam)
            toast("Arahkan kamera ke QR Code di dasbor GoSosmed")
        } catch (_: Throwable) {
            toast("Buka Google Lens atau Pemindai QR bawaan HP Anda")
        }
    }

    private fun handleScannedPairCode(raw: String) {
        when (val result = PairingLinkParser.parseQrPayload(raw, loadWsUrl(), BuildConfig.DEBUG)) {
            is PairingLinkParser.Result.Valid -> {
                dispatchParsedPairingLink(result.link)
            }
            is PairingLinkParser.Result.Rejected -> {
                AgentLog.event("QR pairing ditolak (${result.reason}): ${result.detail}")
                toast(getString(R.string.pair_link_rejected_toast, result.detail))
            }
            is PairingLinkParser.Result.NotPairingLink -> {
                toast(getString(R.string.pair_link_rejected_toast, "QR tidak dikenali"))
            }
        }
    }

    private val powerWakeReceiver = object : android.content.BroadcastReceiver() {
        override fun onReceive(context: android.content.Context?, intent: android.content.Intent?) {
            if (intent?.action == android.content.Intent.ACTION_SCREEN_ON) {
                val isServerMode = prefs().getBoolean("server_mode", false)
                val activatedAt = prefs().getLong("server_mode_activated_at", 0L)
                val elapsed = System.currentTimeMillis() - activatedAt
                if (isServerMode && elapsed > 2500L) {
                    com.gososmed.agent.headless.DisplayPowerManager.setDisplayPower(true)
                    runOnUiThread {
                        applyServerMode(false)
                        switchServerMode.isChecked = false
                        toast("Layar dihidupkan via tombol Power")
                    }
                }
            }
        }
    }

    private fun setupServerMode() {
        val isServerMode = prefs().getBoolean("server_mode", false)
        switchServerMode.isChecked = isServerMode
        if (isServerMode) {
            applyServerMode(true)
        }

        switchServerMode.setOnCheckedChangeListener { _, isChecked ->
            applyServerMode(isChecked)
        }

        // Sentuhan pada kanvas headless hanya menampilkan petunjuk tombol Power (tidak merusak automasi)
        serverModeOverlay.setOnClickListener {
            toast(getString(R.string.server_overlay_hint))
        }

        try {
            val filter = android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_ON)
            ContextCompat.registerReceiver(this, powerWakeReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (_: Throwable) {}
    }

    private fun applyServerMode(enabled: Boolean) {
        prefs().edit().putBoolean("server_mode", enabled).putLong("server_mode_activated_at", if (enabled) System.currentTimeMillis() else 0L).apply()
        AgentForegroundService.instance?.setServerModePinned(enabled)
        val lp = window.attributes
        if (enabled) {
            window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            lp.screenBrightness = 0.01f
            window.attributes = lp
            // JANGAN tutupi layar dengan serverModeOverlay agar MediaProjection merekam UI asli secara jernih
            serverModeOverlay.visibility = View.GONE
            refreshTelemetry()
            // 1. Matikan panel fisik display di tingkat driver hardware (isPoweredOn = 0 - identik scrcpy -S)
            com.gososmed.agent.headless.DisplayPowerManager.setDisplayPower(false)
            // 2. Kunci kecerahan & timeout OS via shell UID 2000
            Thread {
                try {
                    val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get()
                    if (shell.status().available) {
                        shell.exec("settings put system screen_brightness_mode 0")
                        shell.exec("settings put system screen_brightness 0")
                        shell.exec("settings put system screen_off_timeout 2147483647")
                    }
                } catch (_: Throwable) {}
            }.start()
        } else {
            window.clearFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
            lp.screenBrightness = android.view.WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
            serverModeOverlay.visibility = View.GONE
            // 1. Hidupkan kembali panel fisik display di tingkat driver hardware (isPoweredOn = 1)
            com.gososmed.agent.headless.DisplayPowerManager.setDisplayPower(true)
            // 2. Pulihkan kecerahan OS ke normal via shell UID 2000
            Thread {
                try {
                    val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get()
                    if (shell.status().available) {
                        shell.exec("settings put system screen_brightness 120")
                        shell.exec("settings put system screen_off_timeout 600000")
                    }
                } catch (_: Throwable) {}
            }.start()
        }
    }

    private fun setupGlobalDim() {
        val isGlobalDim = prefs().getBoolean("global_dim_mode", false)
        switchGlobalDim.isChecked = isGlobalDim

        switchGlobalDim.setOnCheckedChangeListener { _, isChecked ->
            if (suppressGlobalDimListener) return@setOnCheckedChangeListener
            applyGlobalDim(isChecked)
        }
    }

    private fun applyGlobalDim(enabled: Boolean) {
        Thread {
            try {
                val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get()
                if (shell.status().available) {
                    prefs().edit().putBoolean("global_dim_mode", enabled).apply()
                    if (enabled) {
                        shell.exec("settings put system screen_brightness 1")
                        shell.exec("settings put system screen_off_timeout 2147483647")
                    } else {
                        shell.exec("settings put system screen_brightness 120")
                        shell.exec("settings put system screen_off_timeout 600000")
                    }
                } else if (enabled) {
                    prefs().edit().putBoolean("global_dim_mode", false).apply()
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        suppressGlobalDimListener = true
                        switchGlobalDim.isChecked = false
                        suppressGlobalDimListener = false
                        toast(getString(R.string.global_dim_need_adb_toast))
                    }
                } else {
                    prefs().edit().putBoolean("global_dim_mode", false).apply()
                }
            } catch (e: Throwable) {
                Log.w("GoAgent", "applyGlobalDim error: ${e.message}")
            }
        }.start()
    }

    private fun setupVirtualKeyboardCard() {
        permImeTv = findViewById(R.id.permImeTv)
        switchVirtualKeyboard = findViewById(R.id.switchVirtualKeyboard)
        imeSettingsBtn = findViewById(R.id.imeSettingsBtn)

        refreshImeStatus()

        switchVirtualKeyboard.setOnCheckedChangeListener { _, isChecked ->
            if (suppressImeSwitchListener) return@setOnCheckedChangeListener
            Thread {
                val shell = com.gososmed.agent.privileged.PrivilegedShellHolder.get()
                if (shell.status().available) {
                    val ok = if (isChecked) {
                        com.gososmed.agent.input.GoSosmedInputMethodService.enableViaShell()
                    } else {
                        com.gososmed.agent.input.GoSosmedInputMethodService.disableViaShell(this)
                    }
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        refreshImeStatus()
                        if (ok) {
                            toast(getString(if (isChecked) R.string.ime_enabled_toast else R.string.ime_disabled_toast))
                        } else {
                            toast(getString(R.string.ime_manual_toast))
                            openInputMethodSettings()
                        }
                    }
                } else {
                    runOnUiThread {
                        if (isFinishing || isDestroyed) return@runOnUiThread
                        refreshImeStatus()
                        toast(getString(R.string.ime_manual_toast))
                        openInputMethodSettings()
                    }
                }
            }.start()
        }

        imeSettingsBtn.setOnClickListener {
            openInputMethodSettings()
        }
    }

    private fun refreshImeStatus() {
        if (!::permImeTv.isInitialized || !::switchVirtualKeyboard.isInitialized) return
        val registered = com.gososmed.agent.input.GoSosmedInputMethodService.isRegistered(this)
        permImeTv.text = "${getString(R.string.ime_title)} — ${getString(if (registered) R.string.status_active_short else R.string.status_inactive_short)}"
        suppressImeSwitchListener = true
        switchVirtualKeyboard.isChecked = registered
        suppressImeSwitchListener = false
    }

    private fun openInputMethodSettings() {
        try {
            startActivity(Intent(Settings.ACTION_INPUT_METHOD_SETTINGS))
        } catch (_: Throwable) {
            try {
                startActivity(Intent(Settings.ACTION_SETTINGS))
            } catch (t: Throwable) {
                toast("Buka Setelan → Bahasa & Masukan → Keyboard secara manual")
            }
        }
    }

    private fun setupRemoteControllerSwitch() {
        com.gososmed.agent.capture.LocalWebServer.addStateListener(localServerUiListener)
        syncRemoteControllerUi()

        // ---- PIN protection toggle -------------------------------------
        switchRequirePin = findViewById(R.id.switchRequirePin)
        tvPinHint = findViewById(R.id.tvPinHint)
        val pinPrefs = prefs()
        val pinRequired = pinPrefs.getBoolean("require_pin", true)
        switchRequirePin.isChecked = pinRequired
        com.gososmed.agent.capture.LocalWebServer.setPinRequired(pinRequired)
        updatePinHint(pinRequired)

        switchRequirePin.setOnCheckedChangeListener { _, isChecked ->
            pinPrefs.edit().putBoolean("require_pin", isChecked).apply()
            com.gososmed.agent.capture.LocalWebServer.setPinRequired(isChecked)
            updatePinHint(isChecked)
            if (!isChecked) {
                toast("PIN dimatikan — siapa pun di Wi-Fi ini bisa mengakses tanpa PIN")
            } else {
                toast("PIN diaktifkan kembali")
            }
            syncRemoteControllerUi()
        }

        switchRemoteController.setOnCheckedChangeListener { _, isChecked ->
            if (suppressRemoteSwitchListener) return@setOnCheckedChangeListener
            if (isChecked) {
                // Prasyarat: Aksesibilitas wajib aktif
                val a11yAlive = AgentAccessibilityService.isServiceAlive()
                if (!a11yAlive) {
                    suppressRemoteSwitchListener = true
                    switchRemoteController.isChecked = false
                    suppressRemoteSwitchListener = false
                    toast(getString(R.string.remote_need_a11y_toast))
                    return@setOnCheckedChangeListener
                }

                val mpm = getSystemService(Context.MEDIA_PROJECTION_SERVICE) as? android.media.projection.MediaProjectionManager
                if (mpm != null) {
                    projectionLauncher.launch(mpm.createScreenCaptureIntent())
                } else {
                    suppressRemoteSwitchListener = true
                    switchRemoteController.isChecked = false
                    suppressRemoteSwitchListener = false
                    toast("MediaProjection tidak didukung di perangkat ini")
                }
            } else {
                com.gososmed.agent.capture.CaptureService.stop(this)
                com.gososmed.agent.capture.LocalWebServer.stop()
                syncRemoteControllerUi()
                toast(getString(R.string.remote_disabled_toast))
            }
        }

        btnOpenLocalBrowser.setOnClickListener {
            val ip = getLocalIpAddress()
            // Default ke HTTPS :8766 — secure context, jadi WebCodecs
            // (hardware decode, HEVC) aktif. HTTP :8765 tetap tersedia
            // sebagai fallback MSE bila sertifikat ditolak.
            val url = "https://$ip:${com.gososmed.agent.capture.LocalWebServer.DEFAULT_PORT + 1}"
            try {
                startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
            } catch (e: Exception) {
                toast("Gagal membuka browser: ${e.message}")
            }
        }

        if (intent?.getBooleanExtra("start_remote", false) == true) {
            switchRemoteController.isChecked = true
        }
    }

    private fun updatePinHint(required: Boolean) {
        tvPinHint.text = getString(if (required) R.string.pin_hint else R.string.pin_hint_off)
        tvPinHint.setTextColor(
            androidx.core.content.ContextCompat.getColor(
                this,
                if (required) R.color.text_secondary else R.color.status_warn
            )
        )
    }

    private fun syncRemoteControllerUi() {
        if (!::switchRemoteController.isInitialized) return
        val captureAlive = com.gososmed.agent.capture.CaptureService.instance != null
        val serverAlive = com.gososmed.agent.capture.LocalWebServer.isRunning
        val anyActive = captureAlive || serverAlive
        if (switchRemoteController.isChecked != anyActive) {
            suppressRemoteSwitchListener = true
            switchRemoteController.isChecked = anyActive
            suppressRemoteSwitchListener = false
        }
        applyRemoteState(captureAlive, serverAlive)
    }

    private fun applyRemoteState(captureAlive: Boolean, serverAlive: Boolean) {
        val active = captureAlive || serverAlive
        val localIp = getLocalIpAddress()
        val port = com.gososmed.agent.capture.LocalWebServer.DEFAULT_PORT
        val httpsPort = port + 1
        layoutRemoteActiveBanner.visibility = if (active) View.VISIBLE else View.GONE
        if (active) {
            val url = "https://$localIp:$httpsPort"
            val httpUrl = "http://$localIp:$port"
            val pin = com.gososmed.agent.capture.LocalWebServer.currentPin()
            val pinRequired = com.gososmed.agent.capture.LocalWebServer.isAuthEnabled
            val modeLabel = when {
                captureAlive && serverAlive -> "Aktif • $localIp"
                captureAlive -> "Capture Aktif • $localIp"
                com.gososmed.agent.capture.LocalWebServer.startSource == com.gososmed.agent.capture.LocalWebServer.StartSource.REMOTE_COMMAND ->
                    "Server :$port aktif (dipicu remote, idle auto-stop 3 mnt)"
                else -> "Server Lokal :$port aktif (JPEG fallback)"
            }
            tvRemoteSubtitle.text = modeLabel
            tvRemoteLocalUrl.text = buildString {
                append(url).append(" (HTTPS, WebCodecs)")
                append('\n').append(httpUrl).append(" (HTTP, fallback MSE)")
                if (pinRequired && pin.isNotEmpty()) {
                    append("\n\nPIN: ").append(pin)
                    append("\nMasukkan PIN ini di browser PC.")
                } else if (!pinRequired) {
                    append("\n\n⚠️ Tanpa PIN — siapa pun di Wi-Fi ini bisa masuk.")
                }
            }
            val clients = com.gososmed.agent.capture.LocalWebServer.clientCount
            tvRemoteClients.text = "Port $httpsPort / $port • $clients klien"
        } else {
            val displayIp = if (localIp != "127.0.0.1") localIp else "Wi-Fi"
            val url = if (localIp != "127.0.0.1") {
                "https://$localIp:$httpsPort\nhttp://$localIp:$port (fallback MSE)"
            } else {
                "Menghubungkan ke Wi-Fi..."
            }
            tvRemoteSubtitle.text = "Siap diaktifkan • $displayIp"
            tvRemoteLocalUrl.text = url
            tvRemoteClients.text = "Port $httpsPort / $port"
        }
    }

    fun getLocalIpAddress(): String {
        try {
            val interfaces = java.net.NetworkInterface.getNetworkInterfaces()?.toList() ?: emptyList()
            val sorted = interfaces.sortedByDescending {
                val n = it.name.lowercase()
                when {
                    n.startsWith("wlan") -> 3
                    n.startsWith("eth") -> 2
                    !it.isLoopback && it.isUp -> 1
                    else -> 0
                }
            }
            for (intf in sorted) {
                if (intf.isLoopback || !intf.isUp) continue
                for (addr in intf.inetAddresses) {
                    if (!addr.isLoopbackAddress && addr is java.net.Inet4Address) {
                        val host = addr.hostAddress
                        if (!host.isNullOrBlank() && host != "127.0.0.1") {
                            return host
                        }
                    }
                }
            }
        } catch (_: Exception) {}
        return "127.0.0.1"
    }
    private fun setupOemCard() {
        val oemName = OemOptimizationHelper.getOemName()
        tvOemTitle.text = getString(R.string.oem_title_format, oemName)
        btnOemSettings.text = getString(R.string.btn_oem_format, oemName)
        btnOemSettings.setOnClickListener {
            if (!OemOptimizationHelper.openOemBackgroundSettings(this)) {
                toast("Buka Setelan → Aplikasi → GoSosmed Agent → Baterai / Autostart secara manual")
            }
        }
    }
    private fun setupEnvToggle() {
        val currentUrl = loadWsUrl()
        val isDev = currentUrl.contains("dev-api")
        envToggleGroup.check(if (isDev) R.id.btnEnvDev else R.id.btnEnvProd)

        envToggleGroup.addOnButtonCheckedListener { _, checkedId, isChecked ->
            if (isChecked) {
                val isDevSelected = checkedId == R.id.btnEnvDev
                val newUrl = if (isDevSelected) BuildConfig.DEV_WS_URL else BuildConfig.PROD_WS_URL
                val envName = if (isDevSelected) {
                    "Development (${PairingLinkParser.DEV_WS_HOST})"
                } else {
                    "Produksi (${PairingLinkParser.PROD_WS_HOST})"
                }
                prefs().edit()
                    .putString("ws_url", newUrl)
                    .putString("ws_env", if (isDevSelected) "dev" else "prod")
                    .apply()
                if (debugSection.visibility == View.VISIBLE) {
                    wsUrlEt.setText(newUrl)
                }
                toast("Server diatur ke $envName")
                AgentLog.event("lingkungan server: $envName")
                checkUpdateNow(silent = true, force = true)
            }
        }
    }


    private fun connectWs() {
        // Prioritas URL:
        // 1) Override manual di debugSection (jika sedang dibuka)
        // 2) URL tersimpan sebelumnya (mis. dari deep link dev/prod terakhir)
        // 3) Default sesuai kanal build (DEV_WS_URL di dev/debug, PROD_WS_URL di release stabil)
        val overrideUrl = if (debugSection.visibility == View.VISIBLE)
            wsUrlEt.text.toString().trim() else ""
        val url = overrideUrl
            .ifEmpty { loadWsUrl() }
        val code = pairCodeEt.text.toString().trim().uppercase()
        if (code.isEmpty()) {
            toast("Ketik kode 8 karakter dari dasbor, atau gunakan tombol Hubungkan HP ini di dasbor")
            return
        }
        doConnect(url, code)
    }

    private fun doConnect(url: String, code: String, allowEnvFallback: Boolean = true) {
        val i = Intent(this, AgentForegroundService::class.java).apply {
            action = AgentForegroundService.ACTION_SET_PAIRING
            putExtra(AgentForegroundService.EXTRA_WS_URL, url)
            putExtra(AgentForegroundService.EXTRA_PAIRING_CODE, code)
            putExtra(AgentForegroundService.EXTRA_ALLOW_ENV_FALLBACK, allowEnvFallback)
        }
        try {
            startForegroundService(i)
        } catch (t: Throwable) {
            toast("Gagal memulai layanan agent: ${t.message}")
            AgentLog.event("doConnect startForegroundService gagal: ${t.message}")
        }
        pairTv.text = "ID perangkat: $deviceId"
        lastStatus = "connecting…"
        refreshStatus()
    }

    private fun disconnectWs() {
        val i = Intent(this, AgentForegroundService::class.java).apply {
            action = AgentForegroundService.ACTION_STOP_WS
        }
        try {
            startService(i)
        } catch (t: Throwable) {
            AgentLog.event("disconnectWs startService gagal: ${t.message}")
        }
        prefs().edit().remove("pairing_code").apply()
        lastStatus = "stopped"
        AgentLog.event("sambungan diputus oleh pengguna")
        refreshStatus()
    }

    // ---- Lifecycle: terima broadcast status dari service ----

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        setIntent(intent)
        handlePairIntent(intent)
        handleValidationIntent(intent)
        if (AgentForegroundService.lastPairedCode.isNotEmpty()) {
            maybeConsumePendingReturn(AgentForegroundService.lastPairedCode)
        }
    }

    /** Watchdog berkala untuk memastikan UI selalu menampilkan status nyata tanpa boros thread. */
    private val liveStatusTicker = object : Runnable {
        override fun run() {
            if (!isFinishing && !isDestroyed) {
                refreshStatus()
                window.decorView.postDelayed(this, 3000L)
            }
        }
    }

    override fun onResume() {
        super.onResume()
        refreshStatus()
        refreshUpdateState()
        if (AgentUpdateState.isCheckStale()) {
            checkUpdateNow(silent = true)
        }
        // SECURITY: do not start the LAN server on resume. Only sync UI to real state.
        syncRemoteControllerUi()
        window.decorView.removeCallbacks(liveStatusTicker)
        window.decorView.postDelayed(liveStatusTicker, 3000L)
        // v0.7.1: izin overlay = pengecualian Background Activity Launch.
        // Tanpa ini agent tidak pernah bisa membuka app target dari server.
        maybeAskOverlay()
        if (AgentOverlay.canDraw(this)) AgentOverlay.ensure(this)
        val filter = IntentFilter(AgentForegroundService.ACTION_STATUS)
        try {
            ContextCompat.registerReceiver(this, statusReceiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        } catch (e: Exception) {
            Log.w("GoAgent", "registerReceiver gagal: ${e.message}")
        }
        try {
            val am = getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            am?.addAccessibilityStateChangeListener(a11yStateChangeListener)
        } catch (e: Exception) {
            Log.w("GoAgent", "addAccessibilityStateChangeListener gagal: ${e.message}")
        }
        // Sinkronisasi asinkron pasca kembali dari Setelan OS (binder service / AppOps delay)
        val delays = longArrayOf(300L, 800L, 1500L)
        for (d in delays) {
            window.decorView.postDelayed({
                if (!isFinishing && !isDestroyed) {
                    refreshStatus()
                    if (AgentOverlay.canDraw(this)) AgentOverlay.ensure(this)
                }
            }, d)
        }
        handleValidationIntent(intent)
        if (AgentForegroundService.lastPairedCode.isNotEmpty()) {
            maybeConsumePendingReturn(AgentForegroundService.lastPairedCode)
        }
    }

    override fun onPause() {
        super.onPause()
        window.decorView.removeCallbacks(liveStatusTicker)
        try {
            unregisterReceiver(statusReceiver)
        } catch (_: Exception) {
            // belum terdaftar — abaikan
        }
        try {
            val am = getSystemService(android.view.accessibility.AccessibilityManager::class.java)
            am?.removeAccessibilityStateChangeListener(a11yStateChangeListener)
        } catch (_: Exception) {
            // abaikan
        }
    }

    override fun onDestroy() {
        try {
            unregisterReceiver(powerWakeReceiver)
        } catch (_: Throwable) {}
        val isServerMode = prefs().getBoolean("server_mode", false)
        if (isServerMode) {
            com.gososmed.agent.headless.DisplayPowerManager.setDisplayPower(true)
        }
        window.decorView.removeCallbacks(liveStatusTicker)
        adbStatusTv.removeCallbacks(null)
        logTv.removeCallbacks(null)
        AgentAccessibilityService.removeStateListener(a11yUiListener)
        AdbPairingController.removeStateListener(adbUiListener)
        com.gososmed.agent.capture.LocalWebServer.removeStateListener(localServerUiListener)
        telemetryExecutor.shutdownNow()
        if (AgentLog.listener === logListener) {
            AgentLog.listener = null
        }
        if (updateClientInitialized) {
            try {
                updateHttpClient.dispatcher.executorService.shutdown()
                updateHttpClient.connectionPool.evictAll()
            } catch (_: Throwable) {}
        }
        super.onDestroy()
    }

    // ---- Kanal validasi adb (dipakai QA; tidak terlihat di UI produksi) ----

    private fun handleValidationIntent(intent: Intent?) {
        // P0-2 (Plan 07): kanal validasi ini setara AgentReceiver — ia bisa
        // dump UI, tap, dan setText atas nama pengguna. MainActivity
        // exported=true (LAUNCHER + deep link), jadi tanpa guard ini aplikasi
        // lain di HP dapat memicunya lewat:
        //   am start -n com.gososmed.agent/.MainActivity --es cmd dump
        // Release WAJIB menolak, sama seperti AgentReceiver.
        if (!BuildConfig.DEBUG) {
            if (intent?.hasExtra("cmd") == true) {
                Log.w("GoAgent", "cmd extra ditolak pada build release (P0-2)")
                intent.removeExtra("cmd")
            }
            return
        }
        val cmd = intent?.getStringExtra("cmd") ?: return
        var attempts = 0
        val runner = object : Runnable {
            override fun run() {
                attempts++
                // v0.9.6 — Di sini kesiapan LIVE memang relevan (kita akan
                // benar-benar dump/tap window). Tetap tahan terhadap instance
                // null sesaat akibat restart layanan OEM: anggap siap bila
                // layanan ter-bind, lalu serahkan hasil apa adanya.
                val svc = AgentAccessibilityService.instance
                val ready = svc != null && (svc.isServiceReady() || AgentAccessibilityService.isEnabled())
                if (!ready && attempts < 6) {
                    logTv.postDelayed(this, 500L)
                    return
                }
                kotlin.concurrent.thread(name = "goso-debug-cmd") {
                    when (cmd) {
                        AgentCommand.CMD_DUMP -> { val r = runDump(); writeResult("dump", r) }
                        AgentCommand.CMD_PACKAGE -> { val r = runPackage(); writeResult("package", r) }
                        AgentCommand.CMD_BACK -> { val r = runGlobal("back") { it.pressBack() }; writeResult("back", r) }
                        AgentCommand.CMD_HOME -> { val r = runGlobal("home") { it.pressHome() }; writeResult("home", r) }
                        AgentCommand.CMD_TAP_BY_TEXT -> {
                            val text = intent.getStringExtra("text") ?: ""
                            val r = runTapByText(text)
                            writeResult("tapByText", r)
                        }
                        AgentCommand.CMD_SET_TEXT -> {
                            val text = intent.getStringExtra("text") ?: ""
                            val r = runSetText(text)
                            writeResult("setText", r)
                        }
                        AgentCommand.CMD_START_APP -> {
                            val pkg = intent.getStringExtra("package") ?: ""
                            val activity = intent.getStringExtra("activity") ?: ""
                            val r = runStartApp(pkg, activity)
                            writeResult("startApp", r)
                        }
                        AgentCommand.CMD_KILL_APP -> {
                            val pkg = intent.getStringExtra("package") ?: ""
                            val r = runKillApp(pkg)
                            writeResult("killApp", r)
                        }
                        AgentCommand.CMD_HAS_PACKAGE -> {
                            val pkg = intent.getStringExtra("package") ?: ""
                            val r = runHasPackage(pkg)
                            writeResult("hasPackage", r)
                        }
                        AgentCommand.CMD_LIST_PACKAGES -> {
                            val r = runListPackages()
                            writeResult("listPackages", r)
                        }
                        else -> writeResult(cmd, "ERR_UNKNOWN_CMD")
                    }
                }
            }
        }
        logTv.post(runner)
        intent.removeExtra("cmd")
    }

    // ---- Helper perintah lokal (mode debug) ----

    private fun runDump(): String {
        return AgentAccessibilityService.withInstance { svc ->
            val xml = svc.dumpXml()
            val pkg = svc.currentPackage()
            writeRawXml("agent_dump_raw.xml", xml)
            "PACKAGE=$pkg DUMP_CHARS=${xml.length}"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun runPackage(): String {
        return AgentAccessibilityService.withInstance { svc ->
            "PACKAGE=${svc.currentPackage()}"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun doGlobal(action: (AgentAccessibilityService) -> Boolean) {
        AgentLog.event(runGlobal("global", action))
        refreshStatus()
    }

    private fun runGlobal(label: String, action: (AgentAccessibilityService) -> Boolean): String {
        return AgentAccessibilityService.withInstance { svc ->
            val ok = action(svc)
            "$label=$ok"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun doTapFirstClickable() {
        AgentAccessibilityService.withInstance { svc ->
            val b = svc.tapFirstClickable()
            runOnUiThread {
                if (b != null) AgentLog.event("tap first clickable at [${b.left},${b.top}][${b.right},${b.bottom}]")
                else AgentLog.event("no clickable node found")
            }
        } ?: runOnUiThread { toast("Aktifkan aksesibilitas dulu di tab Setup") }
    }

    private fun runTapByText(text: String): String {
        return AgentAccessibilityService.withInstance { svc ->
            val ok = svc.tapByText(text)
            "tapByText=$ok text=$text"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun runSetText(text: String): String {
        return AgentAccessibilityService.withInstance { svc ->
            val ok = svc.setText(text)
            "setText=$ok"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun runStartApp(pkg: String, activity: String = ""): String {
        return AgentAccessibilityService.withInstance { svc ->
            val act = activity.ifEmpty { null }
            val ok = svc.startApp(pkg, act)
            "startApp=$ok pkg=$pkg activity=$activity"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun runListPackages(): String {
        return AgentAccessibilityService.withInstance { svc ->
            val pkgs = svc.listPackages()
            "listPackages=${pkgs.size} ${pkgs.joinToString(",")}"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun runKillApp(pkg: String): String {
        return AgentAccessibilityService.withInstance { svc ->
            val ok = svc.killApp(pkg)
            "killApp=$ok pkg=$pkg"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    private fun runHasPackage(pkg: String): String {
        return AgentAccessibilityService.withInstance { svc ->
            val ok = svc.hasPackage(pkg)
            "hasPackage=$ok pkg=$pkg"
        } ?: "ERR_SERVICE_NOT_READY"
    }

    // Menulis hasil ke internal files dir (run-as readable) agar adb dapat
    // mengambil bukti deterministik tanpa izin storage.
    private fun writeResult(tag: String, value: String) {
        AgentReceiver.ResultStore.write(this, tag, value)
    }

    private fun writeRawXml(name: String, xml: String) {
        try {
            java.io.File(filesDir, name).writeText(xml)
            Log.i("GoAgent", "raw xml ${xml.length} chars -> files/$name")
        } catch (e: Exception) {
            Log.e("GoAgent", "writeRawXml failed: ${e.message}")
        }
    }

    private fun toast(msg: String) = Toast.makeText(this, msg, Toast.LENGTH_SHORT).show()

    // device_id persisten di SharedPreferences (identitas HP untuk agenthub).
    private fun loadOrCreateDeviceId(): String {
        val prefs = getSharedPreferences("agent", MODE_PRIVATE)
        prefs.getString("device_id", null)?.let { return it }
        val id = "agent-" + UUID.randomUUID().toString().substring(0, 8)
        prefs.edit().putString("device_id", id).apply()
        return id
    }
}
