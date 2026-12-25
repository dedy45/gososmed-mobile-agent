package com.gososmed.agent.hiding

import com.gososmed.agent.privileged.PrivilegedShell
import com.gososmed.agent.privileged.ShellResult
import com.gososmed.agent.privileged.ShellStatus
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class DynamicHidingManagerTest {

    private class MockShell : PrivilegedShell {
        val executedCommands = mutableListOf<String>()
        var denySecureSettingsWrite: Boolean = false
        val currentSettings = mutableMapOf<String, String>(
            "global/development_settings_enabled" to "1",
            "global/adb_enabled" to "1",
            "global/adb_wifi_enabled" to "1",
            "secure/accessibility_enabled" to "1",
            "secure/enabled_accessibility_services" to "com.gososmed.agent/com.gososmed.agent.AgentAccessibilityService"
        )

        override fun status() = ShellStatus(available = true, paired = true, connected = true, uid = 2000, error = "")

        override fun exec(command: String, timeoutMs: Long): ShellResult {
            executedCommands.add(command)
            val trimmed = command.trim()
            if (trimmed.startsWith("settings get ")) {
                val parts = trimmed.substring("settings get ".length).split(" ")
                val key = "${parts[0]}/${parts[1]}"
                val value = currentSettings[key] ?: "null"
                return ShellResult(ok = true, exitCode = 0, stdout = value, stderr = "")
            } else if (trimmed.startsWith("settings put ")) {
                if (denySecureSettingsWrite) {
                    return ShellResult(
                        ok = false,
                        exitCode = 255,
                        stdout = "java.lang.SecurityException: Permission denial, must have one of: [android.permission.WRITE_SECURE_SETTINGS]",
                        stderr = "",
                        failure = null,
                    )
                }
                val parts = trimmed.substring("settings put ".length).split(" ", limit = 3)
                val key = "${parts[0]}/${parts[1]}"
                val rawValue = if (parts.size > 2) parts[2] else ""
                val value = if (rawValue.length >= 2 && rawValue.startsWith("'") && rawValue.endsWith("'")) {
                    rawValue.substring(1, rawValue.length - 1).replace("'\\''", "'")
                } else {
                    rawValue
                }
                currentSettings[key] = value
                return ShellResult(ok = true, exitCode = 0, stdout = "", stderr = "")
            } else if (trimmed.startsWith("settings delete ")) {
                val parts = trimmed.substring("settings delete ".length).split(" ")
                val key = "${parts[0]}/${parts[1]}"
                currentSettings.remove(key)
                return ShellResult(ok = true, exitCode = 0, stdout = "", stderr = "")
            }
            return ShellResult(ok = true, exitCode = 0, stdout = "", stderr = "")
        }
    }

    @Test
    fun `Signal definitions cover critical anti-detection keys`() {
        val devKeys = Signal.DEVELOPER_OPTIONS.keys
        assertEquals(1, devKeys.size)
        assertEquals("global/development_settings_enabled", devKeys[0].id)
        assertEquals("0", devKeys[0].hiddenValue)

        val usbKeys = Signal.USB_DEBUGGING.keys
        assertEquals("global/adb_enabled", usbKeys[0].id)
        assertEquals("0", usbKeys[0].hiddenValue)

        val wifiKeys = Signal.WIRELESS_DEBUGGING.keys
        assertEquals(1, wifiKeys.size)
        assertEquals("global/adb_wifi_enabled", wifiKeys[0].id)
        assertEquals("0", wifiKeys[0].hiddenValue)
    }

    @Test
    fun `hideSignal saves original value and writes hidden value`() {
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        val ok = manager.hideSignal(Signal.DEVELOPER_OPTIONS, mockShell)
        assertTrue(ok)

        // Verifikasi nilai asli disimpan di store
        assertEquals("1", store.getOriginal("global/development_settings_enabled"))

        // Verifikasi nilai baru yang tertulis di sistem adalah "0"
        assertEquals("0", mockShell.currentSettings["global/development_settings_enabled"])
    }

    @Test
    fun `restoreSignal puts back original value and clears store`() {
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        // 1. Hide
        manager.hideSignal(Signal.DEVELOPER_OPTIONS, mockShell)
        assertEquals("0", mockShell.currentSettings["global/development_settings_enabled"])

        // 2. Restore
        val ok = manager.restoreSignal(Signal.DEVELOPER_OPTIONS, mockShell)
        assertTrue(ok)

        // Verifikasi nilai asli kembali ke "1"
        assertEquals("1", mockShell.currentSettings["global/development_settings_enabled"])

        // Verifikasi store dibersihkan
        assertNull(store.getOriginal("global/development_settings_enabled"))
    }

    @Test
    fun `reconcile manages hiding when entering and leaving protected packages`() {
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        val protectedApps = setOf("com.bank.secure", "com.zhiliaoapp.musically")

        // 1. Jika semua 3 sinyal diminta eksplisit, semua disembunyikan & dipulihkan
        val allSignals = setOf(Signal.DEVELOPER_OPTIONS, Signal.USB_DEBUGGING, Signal.WIRELESS_DEBUGGING)
        manager.reconcile("com.bank.secure", protectedApps, signalsToHide = allSignals, shell = mockShell)
        assertEquals("0", mockShell.currentSettings["global/development_settings_enabled"])
        assertEquals("0", mockShell.currentSettings["global/adb_enabled"])
        assertEquals("0", mockShell.currentSettings["global/adb_wifi_enabled"])
        assertEquals(3, store.getAllSavedKeys().size)

        // 2. User kembali ke Home launcher -> sinyal otomatis dipulihkan
        manager.reconcile("com.miui.home", protectedApps, signalsToHide = allSignals, shell = mockShell)
        assertEquals("1", mockShell.currentSettings["global/development_settings_enabled"])
        assertEquals("1", mockShell.currentSettings["global/adb_enabled"])
        assertEquals("1", mockShell.currentSettings["global/adb_wifi_enabled"])
        assertTrue(store.getAllSavedKeys().isEmpty())
    }

    @Test
    fun `default reconcile does not toggle WIRELESS_DEBUGGING to avoid killing active ADB session`() {
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        val protectedApps = setOf("com.bank.secure")
        manager.reconcile("com.bank.secure", protectedApps, shell = mockShell)

        assertEquals("0", mockShell.currentSettings["global/development_settings_enabled"])
        assertEquals("0", mockShell.currentSettings["global/adb_enabled"])
        assertEquals("1", mockShell.currentSettings["global/adb_wifi_enabled"])
        assertEquals(2, store.getAllSavedKeys().size)
        assertFalse(Signal.WIRELESS_DEBUGGING in DynamicHidingManager.DEFAULT_SIGNALS_TO_HIDE)
    }

    @Test
    fun `reconcileIfChanged deduplicates repeated window events for same package`() {
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        val protectedApps = setOf("com.bank.secure")
        assertTrue(manager.reconcileIfChanged("com.instagram.android", protectedApps, shell = mockShell))
        assertFalse(manager.reconcileIfChanged("com.instagram.android", protectedApps, shell = mockShell))
        assertTrue(mockShell.executedCommands.isEmpty())
    }

    @Test
    fun `HidingConfig serializes per-app rules and respects masterEnabled toggle`() {
        val cfg = HidingConfig(
            masterEnabled = true,
            rules = mapOf(
                "com.bank.a" to setOf(Signal.DEVELOPER_OPTIONS),
                "com.bank.b" to setOf(Signal.DEVELOPER_OPTIONS, Signal.ACCESSIBILITY),
            ),
        )
        val restored = HidingConfig.fromJson(cfg.toJson(), fallbackRules = emptyMap())
        assertTrue(restored.masterEnabled)
        assertEquals(setOf(Signal.DEVELOPER_OPTIONS), restored.signalsFor("com.bank.a"))
        assertEquals(setOf(Signal.DEVELOPER_OPTIONS, Signal.ACCESSIBILITY), restored.signalsFor("com.bank.b"))
        assertNull(restored.signalsFor("com.other.app"))

        val disabled = restored.copy(masterEnabled = false)
        assertNull(disabled.signalsFor("com.bank.a"))
    }

    @Test
    fun `Signal ACCESSIBILITY hides safely and restores enabled_accessibility_services before accessibility_enabled`() {
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        assertTrue(manager.hideSignal(Signal.ACCESSIBILITY, mockShell, targetPackage = "com.bank.secure"))
        assertTrue(manager.a11yPausedByHiding)
        assertEquals("", mockShell.currentSettings["secure/enabled_accessibility_services"])
        assertEquals("0", mockShell.currentSettings["secure/accessibility_enabled"])

        mockShell.executedCommands.clear()
        assertTrue(manager.restoreSignal(Signal.ACCESSIBILITY, mockShell))
        assertFalse(manager.a11yPausedByHiding)
        assertEquals(
            "com.gososmed.agent/com.gososmed.agent.AgentAccessibilityService",
            mockShell.currentSettings["secure/enabled_accessibility_services"],
        )
        assertEquals("1", mockShell.currentSettings["secure/accessibility_enabled"])

        val putSvcIdx = mockShell.executedCommands.indexOfFirst { it.contains("put secure enabled_accessibility_services") }
        val putEnIdx = mockShell.executedCommands.indexOfFirst { it.contains("put secure accessibility_enabled") }
        assertTrue("enabled_accessibility_services must be restored before accessibility_enabled", putSvcIdx in 0 until putEnIdx)
    }

    @Test
    fun `ForegroundDumpParser extracts resumed package across Android dumpsys formats`() {
        val api35 = "    topResumedActivity=ActivityRecord{27386600 u0 com.android.settings/.Settings\$MyDeviceInfoActivity t72}"
        assertEquals("com.android.settings", ForegroundDumpParser.parseTopPackage(api35))

        val older = "  mResumedActivity: ActivityRecord{abc123 u0 com.bca.mybca/.MainActivity t15}"
        assertEquals("com.bca.mybca", ForegroundDumpParser.parseTopPackage(older))

        assertNull(ForegroundDumpParser.parseTopPackage("no activity here"))
    }

    @Test
    fun `shouldRestoreAfterWatcherPoll ignores protected app and transient system windows`() {
        val manager = DynamicHidingManager()
        assertFalse(manager.shouldRestoreAfterWatcherPoll("com.bank.secure", "com.bank.secure", elapsedMs = 1_000L))
        assertFalse(manager.shouldRestoreAfterWatcherPoll("com.bank.secure", "com.android.systemui", elapsedMs = 1_000L))
        assertFalse(manager.shouldRestoreAfterWatcherPoll("com.bank.secure", null, elapsedMs = 1_000L))
        assertTrue(manager.shouldRestoreAfterWatcherPoll("com.bank.secure", "com.android.launcher3", elapsedMs = 1_000L))
        assertTrue(manager.shouldRestoreAfterWatcherPoll("com.bank.secure", "com.bank.secure", elapsedMs = DynamicHidingManager.MAX_A11Y_HIDE_DURATION_MS))
    }

    @Test
    fun `reconcileWithConfig applies distinct signals per app and skips when masterEnabled is false`() {
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val cfgStore = MemoryHidingConfigStore(
            HidingConfig(
                masterEnabled = true,
                rules = mapOf(
                    "com.app.devonly" to setOf(Signal.DEVELOPER_OPTIONS),
                ),
            )
        )
        val manager = DynamicHidingManager(store = store, configStore = cfgStore, shellProvider = { mockShell })

        manager.reconcileWithConfig("com.app.devonly", shell = mockShell, startWatcherIfA11yHidden = false)
        assertEquals("0", mockShell.currentSettings["global/development_settings_enabled"])
        assertEquals("1", mockShell.currentSettings["global/adb_enabled"])

        manager.saveConfig(cfgStore.load(DynamicHidingManager.defaultConfig()).copy(masterEnabled = false), shell = mockShell)
        assertEquals("1", mockShell.currentSettings["global/development_settings_enabled"])
        assertFalse(manager.hasHiddenSignals())
    }

    @Test
    fun `hideSignal denied by WRITE_SECURE_SETTINGS does not poison store and applies cooldown`() {
        var nowMs = 1_000L
        val mockShell = MockShell().apply { denySecureSettingsWrite = true }
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(
            store = store,
            shellProvider = { mockShell },
            clockMs = { nowMs },
        )

        assertFalse(manager.hideSignal(Signal.DEVELOPER_OPTIONS, mockShell, targetPackage = "com.bca"))
        assertTrue(store.getAllSavedKeys().isEmpty())
        assertTrue(manager.lastHidingError.contains("WRITE_SECURE_SETTINGS"))
        assertTrue(manager.isWriteBlockedByCooldown())

        val callsAfterDeny = mockShell.executedCommands.size
        manager.reconcileWithConfig("com.bca", shell = mockShell, startWatcherIfA11yHidden = false)
        assertEquals(callsAfterDeny, mockShell.executedCommands.size)

        nowMs += DynamicHidingManager.WRITE_DENIED_COOLDOWN_MS
        assertFalse(manager.isWriteBlockedByCooldown())
    }

    @Test
    fun `hideSignal ACCESSIBILITY denied by WRITE_SECURE_SETTINGS leaves store clean and a11y unpaused`() {
        val mockShell = MockShell().apply { denySecureSettingsWrite = true }
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        assertFalse(manager.hideSignal(Signal.ACCESSIBILITY, mockShell, targetPackage = "com.bca"))
        assertFalse(manager.a11yPausedByHiding)
        assertTrue(store.getAllSavedKeys().isEmpty())
        assertTrue(manager.lastHidingError.contains("WRITE_SECURE_SETTINGS"))
    }

    @Test
    fun `restoreAll self-heals stale poisoned keys when current setting already matches original`() {
        val mockShell = MockShell().apply { denySecureSettingsWrite = true }
        val store = MemoryHidingStore()
        store.saveOriginal("global/development_settings_enabled", "1")
        store.saveOriginal("global/adb_enabled", "1")
        store.saveOriginal("secure/enabled_accessibility_services", "com.gososmed.agent/com.gososmed.agent.AgentAccessibilityService")
        store.saveOriginal("secure/accessibility_enabled", "1")
        val manager = DynamicHidingManager(store = store, shellProvider = { mockShell })

        assertTrue(manager.restoreAll(mockShell))
        assertTrue(store.getAllSavedKeys().isEmpty())
        assertFalse(manager.hasHiddenSignals())
        assertEquals("", manager.lastHidingError)
        assertFalse(mockShell.executedCommands.any { it.startsWith("settings put ") })
    }

    @Test
    fun `restoreAll backs off when modified setting fails WRITE_SECURE_SETTINGS and force bypasses cooldown`() {
        var nowMs = 5_000L
        val mockShell = MockShell()
        val store = MemoryHidingStore()
        val manager = DynamicHidingManager(
            store = store,
            shellProvider = { mockShell },
            clockMs = { nowMs },
        )

        assertTrue(manager.hideSignal(Signal.DEVELOPER_OPTIONS, mockShell))
        mockShell.denySecureSettingsWrite = true
        mockShell.executedCommands.clear()

        assertFalse(manager.restoreAll(mockShell))
        assertTrue(manager.hasHiddenSignals())
        assertTrue(manager.lastHidingError.contains("WRITE_SECURE_SETTINGS"))
        assertTrue(manager.isWriteBlockedByCooldown())

        val callsAfterFail = mockShell.executedCommands.size
        assertFalse(manager.restoreAll(mockShell, force = false))
        assertEquals(callsAfterFail, mockShell.executedCommands.size)

        mockShell.denySecureSettingsWrite = false
        assertTrue(manager.restoreAll(mockShell, force = true))
        assertFalse(manager.hasHiddenSignals())
        assertEquals("1", mockShell.currentSettings["global/development_settings_enabled"])
        assertEquals("", manager.lastHidingError)
        assertFalse(manager.isWriteBlockedByCooldown())
    }
}
