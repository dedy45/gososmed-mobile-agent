package com.gososmed.agent.hiding

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import com.gososmed.agent.AgentAccessibilityService
import com.gososmed.agent.AgentForegroundService
import com.gososmed.agent.AgentLog
import com.gososmed.agent.AgentWsClient
import com.gososmed.agent.privileged.PrivilegedShell
import com.gososmed.agent.privileged.PrivilegedShellHolder
import com.gososmed.agent.privileged.ShellResult
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONObject

/**
 * Engine Penyamaran Dinamis per-app (terinspirasi pola Shizuku-Next Hiding.kt).
 *
 * Sinyal yang didukung:
 *  1. `DEVELOPER_OPTIONS` (`global/development_settings_enabled` = `0`)
 *  2. `USB_DEBUGGING` (`global/adb_enabled` = `0`)
 *  3. `WIRELESS_DEBUGGING` (`global/adb_wifi_enabled` = `0` — opsional, dapat memutus sesi ADB)
 *  4. `ACCESSIBILITY` (`secure/enabled_accessibility_services` + `secure/accessibility_enabled`)
 *     — hanya menghapus komponen GoSosmed (layanan A11y lain milik user dipertahankan)
 *     dan memakai ADB foreground watcher untuk memulihkan otomatis.
 *
 * Batas jujur:
 *  - Wajib ADB shell (`UID 2000`) aktif.
 *  - Tidak menembus Play Integrity, deteksi root/bootloader, atau pemindaian nama paket.
 */
class DynamicHidingManager(
    private val store: HidingStore = MemoryHidingStore(),
    private val configStore: HidingConfigStore = MemoryHidingConfigStore(),
    private val shellProvider: () -> PrivilegedShell = { PrivilegedShellHolder.get() },
    private val clockMs: () -> Long = { System.currentTimeMillis() },
    private val isAutomationLeaseActive: () -> Boolean = {
        try {
            AgentForegroundService.hasActiveAutomationLeaseGlobal()
        } catch (_: Throwable) {
            false
        }
    },
    private val isServerConnected: () -> Boolean = {
        try {
            AgentWsClient.instance?.isConnected() == true
        } catch (_: Throwable) {
            false
        }
    }
) {

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val reconcileMutex = Mutex()
    private val watcherLock = Any()
    private var a11yWatcherJob: Job? = null
    private val tag = "GoAgentHiding"

    @Volatile
    private var lastObservedPackage: String? = null

    @Volatile
    private var restartedFor: String? = null

    @Volatile
    private var restartCooldownUntilMs: Long = 0L

    @Volatile
    private var returnedFromTransient: Boolean = false

    @Volatile
    private var consecutiveRecoveryDumpFailures: Int = 0

    @Volatile
    var writeDeniedCooldownUntilMs: Long = 0L
        private set

    @Volatile
    var lastHidingError: String = ""
        private set

    @Volatile
    var a11yPausedByHiding: Boolean = false
        private set

    internal data class WatcherState(
        val protectedPackage: String,
        val startedAtMs: Long,
        val consecutiveDumpFailures: Int = 0
    )

    internal sealed class WatcherAction {
        data class Continue(val nextState: WatcherState) : WatcherAction()
        data class Restore(val reason: String) : WatcherAction()
    }

    companion object {
        const val WATCHER_POLL_MS = 1_500L
        const val MAX_A11Y_HIDE_DURATION_MS = 10 * 60_000L
        const val WRITE_DENIED_COOLDOWN_MS = 5 * 60_000L
        const val MAX_CONSECUTIVE_DUMP_FAILURES = 5

        const val SELF_A11Y_COMPONENT = "com.gososmed.agent/com.gososmed.agent.AgentAccessibilityService"
        private const val SELF_A11Y_SHORT_COMPONENT = "com.gososmed.agent/.AgentAccessibilityService"
        private const val PREF_KEY_A11Y_SERVICES = "secure/enabled_accessibility_services"
        private const val PREF_KEY_A11Y_ENABLED = "secure/accessibility_enabled"

        val AUTOMATION_TARGET_PACKAGES: Set<String> = setOf(
            "com.facebook.katana",
            "com.instagram.android",
            "com.instagram.barcelona",
            "com.ss.android.ugc.trill",
            "com.shopee.id",
            "com.google.android.youtube",
            "com.twitter.android",
        )

        val DISALLOWED_SIGNALS_FOR_AUTOMATION_TARGETS: Set<Signal> = setOf(
            Signal.ACCESSIBILITY,
            Signal.WIRELESS_DEBUGGING,
        )

        private val TRANSIENT_SYSTEM_PACKAGES: Set<String> = setOf(
            "com.android.systemui",
            "android",
            "com.miui.securitycenter",
            "com.miui.securitycore",
            "com.miui.gallery",
            "com.miui.notification",
            "com.miui.powerkeeper",
            "com.google.android.permissioncontroller",
            "com.android.permissioncontroller",
            "com.google.android.providers.media.module",
            "com.android.intentresolver",
            "com.google.android.apps.photos",
            "com.google.android.documentsui",
            "com.android.documentsui",
        )

        val DEFAULT_SIGNALS_TO_HIDE: Set<Signal> = setOf(
            Signal.DEVELOPER_OPTIONS,
            Signal.USB_DEBUGGING
        )

        val DEFAULT_PROTECTED_PACKAGES: Set<String> = setOf(
            "com.btpn.dc",
            "com.bca",
            "com.bca.mybca",
            "com.jago.digitalBanking",
            "id.co.bankbkemobile.digitalbank",
            "id.bmri.livin",
            "id.co.bri.brimo",
            "id.co.bni.newmobile",
            "id.co.cimbniaga.octomobile",
            "id.dana",
            "com.shopeepay.id",
            "com.finaccel.android",
            "com.binance.dev",
            "com.binance.cloud.tokocrypto",
            "com.paypal.android.p2pmobile",
            "com.wallet.crypto.trustapp"
        )

        fun disallowedSignalsForPackage(packageName: String): Set<Signal> =
            if (packageName in AUTOMATION_TARGET_PACKAGES) DISALLOWED_SIGNALS_FOR_AUTOMATION_TARGETS else emptySet()

        fun sanitizeConfig(config: HidingConfig): HidingConfig {
            var changed = false
            val clean = linkedMapOf<String, Set<Signal>>()
            for ((pkg, signals) in config.rules) {
                val blocked = disallowedSignalsForPackage(pkg)
                val filtered = if (blocked.isEmpty()) signals else signals - blocked
                if (filtered.size != signals.size) changed = true
                if (filtered.isNotEmpty()) clean[pkg] = filtered
            }
            return if (changed) config.copy(rules = clean) else config
        }

        internal fun parseA11yServices(raw: String?): List<String> =
            raw?.trim()
                ?.takeIf { it.isNotEmpty() && it != "null" }
                ?.split(':')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                .orEmpty()

        internal fun isSelfA11yService(component: String): Boolean =
            component == SELF_A11Y_COMPONENT || component == SELF_A11Y_SHORT_COMPONENT

        internal fun removeSelfA11yService(raw: String?): String =
            parseA11yServices(raw).filterNot(::isSelfA11yService).joinToString(":")

        internal fun mergeA11yServices(currentRaw: String?, savedRaw: String?): String {
            val merged = linkedSetOf<String>()
            merged.addAll(parseA11yServices(currentRaw))
            val savedTokens = parseA11yServices(savedRaw)
            if (savedTokens.isEmpty()) {
                merged.add(SELF_A11Y_COMPONENT)
            } else {
                merged.addAll(savedTokens)
            }
            return merged.joinToString(":")
        }

        internal fun isTransientSystemPackage(pkg: String): Boolean {
            val lower = pkg.lowercase()
            return lower in TRANSIENT_SYSTEM_PACKAGES ||
                lower.contains("inputmethod") ||
                lower.contains("keyboard") ||
                lower.contains("gboard")
        }

        internal fun evaluateRestartResult(res: ShellResult): Boolean {
            val combined = "${res.stdout}\n${res.stderr}"
            return res.ok && res.exitCode == 0 &&
                !combined.contains("Error", ignoreCase = true) &&
                !combined.contains("Exception", ignoreCase = true)
        }

        fun defaultConfig(): HidingConfig = HidingConfig(
            masterEnabled = true,
            rules = DEFAULT_PROTECTED_PACKAGES.associateWith { DEFAULT_SIGNALS_TO_HIDE }
        )

        @Volatile
        private var instance: DynamicHidingManager? = null

        fun getInstance(context: Context? = null): DynamicHidingManager {
            return instance ?: synchronized(this) {
                instance ?: DynamicHidingManager(
                    store = if (context != null) PrefsHidingStore(context) else MemoryHidingStore(),
                    configStore = if (context != null) PrefsHidingConfigStore(context) else MemoryHidingConfigStore(),
                ).also { instance = it }
            }
        }

        internal fun installForTest(manager: DynamicHidingManager?) {
            instance = manager
        }
    }

    private fun log(msg: String) {
        try { Log.i(tag, msg) } catch (_: Throwable) {}
        try { AgentLog.event(msg) } catch (_: Throwable) {}
    }

    private fun logWarn(msg: String) {
        try { Log.w(tag, msg) } catch (_: Throwable) {}
        try { AgentLog.event("WARN: $msg") } catch (_: Throwable) {}
    }

    fun isWriteBlockedByCooldown(): Boolean = clockMs() < writeDeniedCooldownUntilMs

    private fun isWriteSecureSettingsDenied(res: ShellResult): Boolean {
        val combined = "${res.stdout}\n${res.stderr}\n${res.failure.orEmpty()}"
        return combined.contains("WRITE_SECURE_SETTINGS", ignoreCase = true) ||
            combined.contains("SecurityException", ignoreCase = true)
    }

    private fun recordPutFailure(keyId: String, res: ShellResult) {
        val reason = PrivilegedShell.formatFailureReason(res) ?: "exit_code_${res.exitCode}"
        logWarn("Anti-Deteksi: gagal menulis $keyId ($reason)")
        if (isWriteSecureSettingsDenied(res)) {
            writeDeniedCooldownUntilMs = clockMs() + WRITE_DENIED_COOLDOWN_MS
            lastHidingError = "Izin WRITE_SECURE_SETTINGS ditolak sistem. Aktifkan setelan keamanan USB debugging di Opsi Pengembang jika tersedia (atau matikan/nyalakan Debugging USB dan restart HP bila baru diaktifkan), lalu coba lagi."
        } else {
            lastHidingError = "Gagal menulis $keyId ($reason)"
        }
    }

    private fun clearErrorOnSuccess() {
        lastHidingError = ""
        writeDeniedCooldownUntilMs = 0L
    }

    private fun currentSettingMatches(
        shell: PrivilegedShell,
        namespace: String,
        name: String,
        expected: String
    ): Boolean {
        val current = shell.exec("settings get $namespace $name")
        if (!current.ok) return false
        val raw = current.stdout.trim()
        return if (raw == "null") expected.isEmpty() else raw == expected
    }

    private fun setPausedFlag(paused: Boolean) {
        a11yPausedByHiding = paused
        try { AgentAccessibilityService.hidingPausedByStealth = paused } catch (_: Throwable) {}
    }

    fun hasSavedKeys(): Boolean = store.getAllSavedKeys().isNotEmpty()

    fun hasSavedA11yKeys(): Boolean {
        val saved = store.getAllSavedKeys()
        return PREF_KEY_A11Y_SERVICES in saved || PREF_KEY_A11Y_ENABLED in saved
    }

    fun getConfig(): HidingConfig {
        val loaded = configStore.load(defaultConfig())
        val clean = sanitizeConfig(loaded)
        if (clean != loaded) {
            configStore.save(clean)
            logWarn("Anti-Deteksi: sinyal terlarang pada paket otomasi GoSosmed dibersihkan dari config")
        }
        return clean
    }

    fun saveConfig(config: HidingConfig, shell: PrivilegedShell = shellProvider()) {
        val clean = sanitizeConfig(config)
        configStore.save(clean)
        if (!clean.masterEnabled && hasHiddenSignals() && shell.status().available) {
            restoreAll(shell, force = true)
        }
    }

    fun hasHiddenSignals(): Boolean = store.getAllSavedKeys().isNotEmpty() || a11yPausedByHiding

    fun hideSignal(signal: Signal, shell: PrivilegedShell = shellProvider(), targetPackage: String = ""): Boolean {
        if (targetPackage.isNotEmpty() && signal in disallowedSignalsForPackage(targetPackage)) {
            logWarn("Anti-Deteksi: sinyal ${signal.name} diblokir untuk paket otomasi GoSosmed ($targetPackage)")
            return false
        }
        if (!shell.status().available) {
            logWarn("hideSignal: shell tidak tersedia untuk sinyal ${signal.name}")
            return false
        }

        if (signal == Signal.ACCESSIBILITY) {
            return hideAccessibilitySignal(shell, targetPackage)
        }

        var allSuccess = true
        for (key in signal.keys) {
            val savedBefore = store.getOriginal(key.id)
            val candidateOriginal = if (savedBefore == null) {
                val current = shell.exec("settings get ${key.namespace} ${key.name}")
                if (current.ok && current.stdout.isNotBlank() && current.stdout.trim() != "null") {
                    current.stdout.trim()
                } else {
                    null
                }
            } else {
                null
            }
            val putRes = shell.exec("settings put ${key.namespace} ${key.name} ${key.hiddenValue}")
            if (!putRes.ok || putRes.exitCode != 0) {
                allSuccess = false
                recordPutFailure(key.id, putRes)
                if (isWriteSecureSettingsDenied(putRes)) {
                    return false
                }
            } else if (savedBefore == null && candidateOriginal != null) {
                store.saveOriginal(key.id, candidateOriginal)
            }
        }
        val targetDesc = if (targetPackage.isNotEmpty()) " untuk $targetPackage" else ""
        if (allSuccess) {
            clearErrorOnSuccess()
            log("Anti-Deteksi: Sinyal ${signal.name} disembunyikan$targetDesc")
        }
        return allSuccess
    }

    private fun hideAccessibilitySignal(shell: PrivilegedShell, targetPackage: String): Boolean {
        val svcKey = SettingKey("secure", "enabled_accessibility_services", "")
        val enabledKey = SettingKey("secure", "accessibility_enabled", "0")
        val savedSvc = store.getOriginal(svcKey.id)
        val curSvcRes = shell.exec("settings get secure enabled_accessibility_services")
        val curSvcRaw = if (curSvcRes.ok) curSvcRes.stdout.trim() else ""
        val curTokens = parseA11yServices(curSvcRaw)
        val selfTokens = curTokens.filter(::isSelfA11yService)
        val otherTokens = curTokens.filterNot(::isSelfA11yService)
        val remainingValue = otherTokens.joinToString(":")
        val candidateSvc = if (savedSvc == null && selfTokens.isNotEmpty()) {
            selfTokens.joinToString(":")
        } else {
            null
        }
        val savedEnabled = store.getOriginal(enabledKey.id)
        val candidateEnabled = if (savedEnabled == null) {
            val curEn = shell.exec("settings get secure accessibility_enabled")
            if (curEn.ok) curEn.stdout.trim().takeIf { it.isNotEmpty() && it != "null" } else null
        } else {
            null
        }
        if (selfTokens.isEmpty() && savedSvc == null) {
            return false
        }
        // Set flag BEFORE writing settings so AgentAccessibilityService.onUnbind() skips auto-revive.
        setPausedFlag(true)

        val escapedRemaining = remainingValue.replace("'", "'\\''")
        val r1 = shell.exec("settings put secure enabled_accessibility_services '$escapedRemaining'")
        if (!r1.ok || r1.exitCode != 0) {
            setPausedFlag(false)
            recordPutFailure(svcKey.id, r1)
            return false
        }
        if (savedSvc == null && candidateSvc != null) {
            store.saveOriginal(svcKey.id, candidateSvc)
        }

        // Only turn accessibility_enabled off when no other user accessibility service remains.
        if (otherTokens.isEmpty()) {
            val r2 = shell.exec("settings put secure accessibility_enabled 0")
            if (!r2.ok || r2.exitCode != 0) {
                recordPutFailure(enabledKey.id, r2)
                val rollbackMerged = mergeA11yServices(remainingValue, savedSvc ?: candidateSvc)
                val escapedRollback = rollbackMerged.replace("'", "'\\''")
                val rollback = shell.exec("settings put secure enabled_accessibility_services '$escapedRollback'")
                if (rollback.ok && rollback.exitCode == 0) {
                    store.clearOriginal(svcKey.id)
                    setPausedFlag(false)
                }
                return false
            }
            if (savedEnabled == null && candidateEnabled != null) {
                store.saveOriginal(enabledKey.id, candidateEnabled)
            }
        }
        clearErrorOnSuccess()
        val targetDesc = if (targetPackage.isNotEmpty()) " untuk $targetPackage" else ""
        val extra = if (otherTokens.isNotEmpty()) " (${otherTokens.size} layanan lain tetap aktif)" else ""
        log("Anti-Deteksi: Sinyal ACCESSIBILITY GoSosmed dijeda sementara$targetDesc$extra (ADB watcher aktif)")
        return true
    }

    fun restoreSignal(signal: Signal, shell: PrivilegedShell = shellProvider()): Boolean {
        if (!shell.status().available) {
            logWarn("restoreSignal: shell tidak tersedia untuk sinyal ${signal.name}")
            return false
        }

        if (signal == Signal.ACCESSIBILITY) {
            return restoreAccessibilitySignal(shell)
        }

        var allSuccess = true
        for (key in signal.keys) {
            val original = store.getOriginal(key.id) ?: continue
            if (currentSettingMatches(shell, key.namespace, key.name, original)) {
                store.clearOriginal(key.id)
                log("Anti-Deteksi: key usang ${key.id} dibersihkan (nilai sistem sudah $original)")
                continue
            }
            val putRes = shell.exec("settings put ${key.namespace} ${key.name} $original")
            if (!putRes.ok || putRes.exitCode != 0) {
                allSuccess = false
                recordPutFailure(key.id, putRes)
                if (isWriteSecureSettingsDenied(putRes)) {
                    return false
                }
            } else {
                store.clearOriginal(key.id)
            }
        }
        return allSuccess
    }

    private fun restoreAccessibilitySignal(shell: PrivilegedShell): Boolean {
        val svcId = PREF_KEY_A11Y_SERVICES
        val enabledId = PREF_KEY_A11Y_ENABLED
        val origSvc = store.getOriginal(svcId)
        val origEnabled = store.getOriginal(enabledId)
        if (origSvc == null && origEnabled == null && !a11yPausedByHiding) {
            return true
        }
        var ok = true
        // Restore enabled_accessibility_services FIRST via safe merge so user services stay intact.
        if (origSvc != null) {
            val curSvcRes = shell.exec("settings get secure enabled_accessibility_services")
            val curSvcRaw = if (curSvcRes.ok) curSvcRes.stdout.trim() else ""
            val curTokens = parseA11yServices(curSvcRaw)
            val savedTokens = parseA11yServices(origSvc)
            val alreadyPresent = savedTokens.isNotEmpty() && savedTokens.all { it in curTokens }
            if (curSvcRes.ok && alreadyPresent) {
                store.clearOriginal(svcId)
                log("Anti-Deteksi: key usang $svcId dibersihkan (nilai sistem sudah sesuai)")
            } else {
                val merged = mergeA11yServices(curSvcRaw, origSvc)
                val escaped = merged.replace("'", "'\\''")
                val r1 = shell.exec("settings put secure enabled_accessibility_services '$escaped'")
                if (r1.ok && r1.exitCode == 0) {
                    store.clearOriginal(svcId)
                } else {
                    recordPutFailure(svcId, r1)
                    if (isWriteSecureSettingsDenied(r1)) return false
                    ok = false
                }
            }
        }
        if (origEnabled != null) {
            if (currentSettingMatches(shell, "secure", "accessibility_enabled", origEnabled)) {
                store.clearOriginal(enabledId)
                log("Anti-Deteksi: key usang $enabledId dibersihkan (nilai sistem sudah $origEnabled)")
            } else {
                val r2 = shell.exec("settings put secure accessibility_enabled $origEnabled")
                if (r2.ok && r2.exitCode == 0) {
                    store.clearOriginal(enabledId)
                } else {
                    recordPutFailure(enabledId, r2)
                    ok = false
                }
            }
        }
        if (ok) {
            setPausedFlag(false)
            stopA11yWatcher()
        }
        return ok
    }

    fun restoreAll(shell: PrivilegedShell = shellProvider(), force: Boolean = false): Boolean {
        if (!force && isWriteBlockedByCooldown()) {
            return false
        }
        var allOk = true
        for (signal in Signal.values()) {
            val ok = restoreSignal(signal, shell)
            if (!ok) allOk = false
        }
        if (allOk) {
            store.clearAll()
            restartedFor = null
            returnedFromTransient = false
            lastObservedPackage = null
            setPausedFlag(false)
            clearErrorOnSuccess()
            stopA11yWatcher()
            log("Anti-Deteksi: Pengaturan sistem dipulihkan kembali (allOk=true)")
        } else {
            val detail = if (lastHidingError.isNotEmpty()) ": $lastHidingError" else ""
            logWarn("Anti-Deteksi: Gagal memulihkan pengaturan sistem (allOk=false)$detail")
        }
        return allOk
    }

    /**
     * Memulihkan state A11y yang tertinggal di disk setelah proses APK mati atau HP restart.
     * Idempoten: bila tidak ada key A11y tersimpan, tidak menjalankan perintah shell.
     */
    fun recoverStaleHiddenStateOnStartup(
        shell: PrivilegedShell = shellProvider(),
        startWatcherIfStillProtected: Boolean = true
    ): Boolean {
        if (AgentAccessibilityService.userDisabled) return false
        if (!hasSavedA11yKeys()) {
            consecutiveRecoveryDumpFailures = 0
            return false
        }
        if (!shell.status().available) return false
        if (isWriteBlockedByCooldown()) return false

        val cfg = getConfig()
        val dump = shell.exec("dumpsys activity activities", 3_000L)
        val topPkg = if (dump.ok) ForegroundDumpParser.parseTopPackage(dump.stdout) else null
        if (!dump.ok || topPkg == null) {
            val fails = consecutiveRecoveryDumpFailures + 1
            consecutiveRecoveryDumpFailures = fails
            if (fails < MAX_CONSECUTIVE_DUMP_FAILURES) {
                log("Anti-Deteksi startup: dumpsys belum siap ($fails/$MAX_CONSECUTIVE_DUMP_FAILURES), tunda pemulihan")
                return false
            }
            consecutiveRecoveryDumpFailures = 0
            log("Anti-Deteksi startup: dumpsys gagal $fails kali, memulihkan state tanpa force cooldown")
            return restoreAll(shell, force = false)
        }
        consecutiveRecoveryDumpFailures = 0
        val topSignals = cfg.signalsFor(topPkg)
        if (topSignals != null && Signal.ACCESSIBILITY in topSignals) {
            setPausedFlag(true)
            if (startWatcherIfStillProtected) {
                startA11yWatcher(protectedPackage = topPkg, config = cfg)
            }
            log("Anti-Deteksi startup: masih di $topPkg, menjaga jeda A11y dengan ADB watcher")
            return false
        }
        return if (topSignals != null) {
            log("Anti-Deteksi startup: memulihkan A11y tersisa saat di $topPkg")
            restoreAccessibilitySignal(shell)
        } else {
            log("Anti-Deteksi startup: memulihkan state tersembunyi tersisa (top=$topPkg)")
            restoreAll(shell, force = false)
        }
    }

    fun recoverStaleHiddenStateOnStartupAsync(): Job? {
        if (AgentAccessibilityService.userDisabled || !hasSavedA11yKeys()) return null
        return scope.launch {
            reconcileMutex.withLock {
                recoverStaleHiddenStateOnStartup(shellProvider())
            }
        }
    }

    internal fun executeRestartCommands(
        packageName: String,
        component: String,
        shell: PrivilegedShell,
        sleepMs: (Long) -> Unit = { Thread.sleep(it) }
    ): Boolean {
        log("Anti-Deteksi: Memulai ulang $packageName agar membaca setting yang baru disembunyikan...")
        shell.exec("am force-stop --user 0 $packageName")
        sleepMs(200L)
        val res = shell.exec("am start --user 0 -n $component")
        val success = evaluateRestartResult(res)
        if (success) {
            log("Anti-Deteksi: $packageName berhasil di-restart dengan memori bersih ✓")
        } else {
            val reason = PrivilegedShell.formatFailureReason(res) ?: "exit_code_${res.exitCode}"
            logWarn("Anti-Deteksi: gagal restart $packageName ($reason)")
        }
        return success
    }

    fun restartForLaunch(packageName: String, shell: PrivilegedShell, context: Context): Boolean {
        return try {
            val intent = context.packageManager.getLaunchIntentForPackage(packageName) ?: return false
            val component = intent.component?.flattenToShortString() ?: return false
            executeRestartCommands(packageName, component, shell)
        } catch (t: Throwable) {
            logWarn("restartForLaunch error: ${t.message}")
            false
        }
    }

    internal fun shouldRestartForLaunch(
        packageName: String,
        anyHidden: Boolean,
        shellAvailable: Boolean,
        hasContext: Boolean
    ): Boolean {
        if (!anyHidden || !shellAvailable || !hasContext) return false
        if (restartedFor == packageName) return false
        if (returnedFromTransient) return false
        if (isAutomationLeaseActive()) return false
        if (packageName in AUTOMATION_TARGET_PACKAGES && isServerConnected()) {
            log("Anti-Deteksi: restartForLaunch dilewati untuk paket otomasi $packageName saat terhubung ke server")
            return false
        }
        return true
    }

    fun reconcile(
        currentPackage: String?,
        protectedPackages: Set<String> = DEFAULT_PROTECTED_PACKAGES,
        signalsToHide: Set<Signal> = DEFAULT_SIGNALS_TO_HIDE,
        shell: PrivilegedShell = shellProvider(),
        context: Context? = null
    ) {
        val rules = protectedPackages.associateWith { signalsToHide }
        reconcileWithConfig(
            currentPackage = currentPackage,
            config = HidingConfig(masterEnabled = true, rules = rules),
            shell = shell,
            context = context,
            startWatcherIfA11yHidden = true
        )
    }

    fun reconcileWithConfig(
        currentPackage: String?,
        config: HidingConfig = getConfig(),
        shell: PrivilegedShell = shellProvider(),
        context: Context? = null,
        startWatcherIfA11yHidden: Boolean = true,
        force: Boolean = false
    ): Boolean {
        if (!force && isWriteBlockedByCooldown()) {
            return false
        }
        if (currentPackage != null && isTransientSystemPackage(currentPackage)) {
            if (hasHiddenSignals() || restartedFor != null) returnedFromTransient = true
            return false
        }
        val cleanConfig = sanitizeConfig(config)
        val targetSignals = cleanConfig.signalsFor(currentPackage)
        if (currentPackage != null && targetSignals != null) {
            val hideNonA11y = targetSignals.filter { it != Signal.ACCESSIBILITY }
            var anyHidden = false
            var anyFailed = false
            for (sig in hideNonA11y) {
                if (hideSignal(sig, shell, targetPackage = currentPackage)) {
                    anyHidden = true
                } else {
                    anyFailed = true
                    if (isWriteBlockedByCooldown()) {
                        returnedFromTransient = false
                        return false
                    }
                }
            }
            val shouldHideA11y = Signal.ACCESSIBILITY in targetSignals
            if (shouldHideA11y) {
                val paused = hideSignal(Signal.ACCESSIBILITY, shell, targetPackage = currentPackage)
                if (paused) {
                    anyHidden = true
                    if (startWatcherIfA11yHidden) {
                        startA11yWatcher(protectedPackage = currentPackage, config = cleanConfig)
                    }
                } else {
                    anyFailed = true
                }
            }
            val comingFromTransient = returnedFromTransient
            returnedFromTransient = false
            if (!comingFromTransient && shouldRestartForLaunch(
                    packageName = currentPackage,
                    anyHidden = anyHidden,
                    shellAvailable = shell.status().available,
                    hasContext = context != null
                )
            ) {
                restartedFor = currentPackage
                restartCooldownUntilMs = clockMs() + 3_500L
                restartForLaunch(currentPackage, shell, context!!)
            }
            return !anyFailed
        } else {
            returnedFromTransient = false
            if (restartedFor != null && clockMs() < restartCooldownUntilMs) {
                return false
            }
            restartedFor = null
            if (hasHiddenSignals()) {
                if (!shell.status().available) return false
                return restoreAll(shell)
            }
            return true
        }
    }

    internal fun evaluateWatcherPoll(
        state: WatcherState,
        observedPackage: String?,
        dumpOk: Boolean,
        config: HidingConfig,
        nowMs: Long,
        maxDurationMs: Long = MAX_A11Y_HIDE_DURATION_MS,
        maxDumpFailures: Int = MAX_CONSECUTIVE_DUMP_FAILURES
    ): WatcherAction {
        val elapsed = nowMs - state.startedAtMs
        if (elapsed >= maxDurationMs) {
            return WatcherAction.Restore("timeout")
        }
        if (!dumpOk || observedPackage.isNullOrBlank()) {
            val fails = state.consecutiveDumpFailures + 1
            return if (fails >= maxDumpFailures) {
                WatcherAction.Restore("dumpsys_failed_$fails")
            } else {
                WatcherAction.Continue(state.copy(consecutiveDumpFailures = fails))
            }
        }
        if (observedPackage == state.protectedPackage || isTransientSystemPackage(observedPackage)) {
            return WatcherAction.Continue(state.copy(consecutiveDumpFailures = 0))
        }
        val nextSignals = sanitizeConfig(config).signalsFor(observedPackage)
        if (nextSignals != null && Signal.ACCESSIBILITY in nextSignals) {
            return WatcherAction.Continue(
                WatcherState(
                    protectedPackage = observedPackage,
                    startedAtMs = nowMs,
                    consecutiveDumpFailures = 0
                )
            )
        }
        return WatcherAction.Restore(observedPackage)
    }

    internal fun shouldRestoreAfterWatcherPoll(
        protectedPackage: String,
        observedPackage: String?,
        elapsedMs: Long,
        maxDurationMs: Long = MAX_A11Y_HIDE_DURATION_MS
    ): Boolean {
        val action = evaluateWatcherPoll(
            state = WatcherState(protectedPackage = protectedPackage, startedAtMs = 0L),
            observedPackage = observedPackage,
            dumpOk = !observedPackage.isNullOrBlank(),
            config = HidingConfig(masterEnabled = false),
            nowMs = elapsedMs,
            maxDurationMs = maxDurationMs,
            maxDumpFailures = Int.MAX_VALUE
        )
        return action is WatcherAction.Restore
    }

    private fun startA11yWatcher(protectedPackage: String, config: HidingConfig) {
        synchronized(watcherLock) {
            a11yWatcherJob?.cancel()
            var state = WatcherState(protectedPackage = protectedPackage, startedAtMs = clockMs())
            a11yWatcherJob = scope.launch {
                try {
                    while (isActive && a11yPausedByHiding) {
                        delay(WATCHER_POLL_MS)
                        val shell = shellProvider()
                        if (!shell.status().available) continue
                        val dump = shell.exec("dumpsys activity activities", 3_000L)
                        val topPkg = if (dump.ok) ForegroundDumpParser.parseTopPackage(dump.stdout) else null
                        when (val action = evaluateWatcherPoll(state, topPkg, dump.ok, config, clockMs())) {
                            is WatcherAction.Continue -> {
                                state = action.nextState
                            }
                            is WatcherAction.Restore -> {
                                log("Anti-Deteksi: keluar dari ${state.protectedPackage} (alasan: ${action.reason}), memulihkan Aksesibilitas...")
                                reconcileMutex.withLock {
                                    restoreAll(shell)
                                }
                                break
                            }
                        }
                    }
                } catch (_: Throwable) {
                }
            }
        }
    }

    fun stopA11yWatcher() {
        synchronized(watcherLock) {
            a11yWatcherJob?.cancel()
            a11yWatcherJob = null
        }
    }

    fun reconcileIfChanged(
        currentPackage: String?,
        protectedPackages: Set<String> = DEFAULT_PROTECTED_PACKAGES,
        signalsToHide: Set<Signal> = DEFAULT_SIGNALS_TO_HIDE,
        shell: PrivilegedShell = shellProvider(),
        context: Context? = null
    ): Boolean {
        if (currentPackage.isNullOrBlank()) return false
        if (currentPackage == lastObservedPackage && currentPackage !in protectedPackages && !hasHiddenSignals()) {
            return false
        }
        if (currentPackage == lastObservedPackage && currentPackage in protectedPackages) {
            return false
        }
        lastObservedPackage = currentPackage
        reconcile(currentPackage, protectedPackages, signalsToHide, shell, context)
        return true
    }

    internal fun reconcileAsyncJob(
        currentPackage: String?,
        context: Context? = null
    ): Job? {
        if (currentPackage.isNullOrBlank()) return null
        return scope.launch {
            reconcileMutex.withLock {
                val cfg = getConfig()
                val shell = shellProvider()
                if (!cfg.masterEnabled) {
                    if (hasHiddenSignals()) {
                        if (shell.status().available && restoreAll(shell)) {
                            lastObservedPackage = currentPackage
                        }
                    } else {
                        lastObservedPackage = currentPackage
                    }
                    return@withLock
                }
                if (isTransientSystemPackage(currentPackage)) {
                    if (hasHiddenSignals() || restartedFor != null) returnedFromTransient = true
                    return@withLock
                }
                val isProtected = cfg.signalsFor(currentPackage) != null
                if (currentPackage == lastObservedPackage && !isProtected && !hasHiddenSignals()) {
                    return@withLock
                }
                if (currentPackage == lastObservedPackage && isProtected && !isWriteBlockedByCooldown() && lastHidingError.isEmpty()) {
                    return@withLock
                }
                val applied = reconcileWithConfig(currentPackage, cfg, shell, context)
                if (applied) {
                    lastObservedPackage = currentPackage
                }
            }
        }
    }

    fun reconcileAsync(
        currentPackage: String?,
        context: Context? = null
    ) {
        reconcileAsyncJob(currentPackage, context)
    }

    class PrefsHidingStore(context: Context) : HidingStore {
        private val prefs: SharedPreferences =
            context.applicationContext.getSharedPreferences("hiding_originals", Context.MODE_PRIVATE)

        override fun saveOriginal(keyId: String, value: String) {
            if (!prefs.contains(keyId)) {
                prefs.edit().putString(keyId, value).apply()
            }
        }

        override fun getOriginal(keyId: String): String? = prefs.getString(keyId, null)

        override fun clearOriginal(keyId: String) {
            prefs.edit().remove(keyId).apply()
        }

        override fun getAllSavedKeys(): Set<String> = prefs.all.keys

        override fun clearAll() {
            prefs.edit().clear().apply()
        }
    }

    class PrefsHidingConfigStore(context: Context) : HidingConfigStore {
        private val prefs: SharedPreferences =
            context.applicationContext.getSharedPreferences("hiding_config", Context.MODE_PRIVATE)

        override fun load(defaultConfig: HidingConfig): HidingConfig {
            val raw = prefs.getString("config_json", null) ?: return defaultConfig
            return try {
                HidingConfig.fromJson(JSONObject(raw), defaultConfig.rules)
            } catch (_: Throwable) {
                defaultConfig
            }
        }

        override fun save(config: HidingConfig) {
            prefs.edit().putString("config_json", config.toJson().toString()).apply()
        }
    }
}
