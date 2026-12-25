package com.gososmed.agent

/**
 * Kategori penempatan subsistem dalam Health Check.
 */
enum class HealthCategory {
    CORE,           // Subsistem inti automasi server (A11y, WS, Overlay, Baterai, Shell, Log)
    REMOTE_CONTROL  // Fitur tambahan yang berdiri sendiri untuk remote control via browser
}

/**
 * Model satu item status kesehatan subsistem untuk tab Diagnostik.
 *
 * Murni data + logika agregasi (tanpa Android API) sehingga bisa diuji di JVM.
 * Pengambilan status sebenarnya dilakukan di [MainActivity] lalu diumpankan
 * ke [HealthReport].
 *
 * @param isOptional jika true, item ini tidak dianggap kegagalan sistem inti
 *   (tidak menambah [errorCount] dan menampilkan tanda netral ⚪ bila nonaktif).
 * @param category kategori pengelompokan visual (CORE atau REMOTE_CONTROL).
 */
data class HealthItem(
    val name: String,
    val ok: Boolean,
    val detail: String,
    val isOptional: Boolean = false,
    val category: HealthCategory = HealthCategory.CORE
)

/**
 * Laporan kesehatan lengkap dengan pemisahan visual antara Core Automasi dan Fitur Remote Control.
 *
 * [errorLines] adalah entri log error/peringatan terakhir yang relevan untuk
 * pengguna — bukan dump logcat mentah.
 */
data class HealthReport(
    val items: List<HealthItem>,
    val errorLines: List<String>
) {
    val coreItems: List<HealthItem> get() = items.filter { it.category == HealthCategory.CORE }
    val remoteControlItems: List<HealthItem> get() = items.filter { it.category == HealthCategory.REMOTE_CONTROL }
    val coreMandatoryItems: List<HealthItem> get() = coreItems.filter { !it.isOptional }

    /** Hanya menghitung error pada item inti yang wajib aktif. */
    val errorCount: Int get() = coreMandatoryItems.count { !it.ok }

    /** Ringkasan satu baris komponen inti, mis. "5/5 OK — semua subsistem inti sehat". */
    fun summary(): String = when {
        coreMandatoryItems.isEmpty() -> "Belum ada pemeriksaan"
        errorCount == 0 -> "✅ ${coreMandatoryItems.size}/${coreMandatoryItems.size} OK — semua subsistem inti sehat"
        else -> "⚠️ ${coreMandatoryItems.size - errorCount}/${coreMandatoryItems.size} OK — $errorCount perlu perhatian"
    }

    /** Baris per subsistem dengan pemisahan visual jelas antara Core Automasi dan Fitur Opsional. */
    fun rowsText(): String = buildString {
        // 1. Core Automasi Server
        coreItems.forEach { item ->
            val mark = when {
                item.ok -> "✅"
                item.isOptional -> "⚪"
                else -> "❌"
            }
            val pad = item.name.padEnd(17)
            appendLine("$mark $pad: ${item.detail}")
        }

        // 2. Garis Pemisah & Fitur Opsional Remote Control
        if (remoteControlItems.isNotEmpty()) {
            appendLine()
            appendLine("─── FITUR OPSIONAL (REMOTE CONTROL) ───")
            remoteControlItems.forEach { item ->
                val mark = when {
                    item.ok -> "✅"
                    item.isOptional -> "⚪"
                    else -> "❌"
                }
                val pad = item.name.padEnd(17)
                appendLine("$mark $pad: ${item.detail}")
            }
        }
    }.trimEnd()

    /** Blok log error untuk ditampilkan; kosong = pesan ramah. */
    fun errorsText(): String =
        if (errorLines.isEmpty()) "Tidak ada error." else errorLines.joinToString("\n")

    /** Laporan teks lengkap untuk tombol "Salin Laporan". */
    fun fullText(): String = buildString {
        appendLine("GoSosmed Agent — Health Check")
        appendLine(summary())
        appendLine()
        appendLine(rowsText())
        appendLine()
        appendLine("LOG ERROR TERAKHIR")
        appendLine(errorsText())
    }

    data class HealthInputs(
        val a11yAlive: Boolean,
        val a11yReady: Boolean,
        val a11yEnabled: Boolean,
        val wsConnected: Boolean,
        val overlayOk: Boolean,
        val batteryFree: Boolean,
        val notifGranted: Boolean,
        val adbAvailable: Boolean,
        val adbConnected: Boolean,
        val adbPaired: Boolean,
        val adbUid: Int,
        val adbPort: Int,
        val phantomDisabled: Boolean,
        val imeRegistered: Boolean,
        val localServerRunning: Boolean,
        val localServerPinActive: Boolean,
        val localServerClients: Int,
        val localServerTriggeredRemotely: Boolean,
        val captureAlive: Boolean,
        val errorLines: List<String>,
        val devOptionsEnabled: Boolean? = null
    )

    companion object {
        fun fromInputs(inputs: HealthInputs): HealthReport {
            val isAdbTrulyConnected = inputs.adbAvailable && inputs.adbConnected && inputs.adbUid >= 0
            val items = listOf(
                HealthItem(
                    name = "Aksesibilitas",
                    ok = inputs.a11yAlive && inputs.a11yReady,
                    detail = when {
                        !inputs.a11yAlive && !inputs.a11yEnabled -> "belum aktif"
                        !inputs.a11yAlive -> "layanan terhenti (OS restart)"
                        inputs.a11yReady -> "aktif & siap"
                        else -> "aktif, layar belum terbaca"
                    },
                    isOptional = false,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "WebSocket Server",
                    ok = inputs.wsConnected,
                    detail = if (inputs.wsConnected) "tersambung" else "terputus",
                    isOptional = false,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "Izin Overlay",
                    ok = inputs.overlayOk,
                    detail = if (inputs.overlayOk) "diberikan" else "belum diberikan",
                    isOptional = false,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "Optimasi Baterai",
                    ok = inputs.batteryFree,
                    detail = if (inputs.batteryFree) "tanpa batasan ✓" else "dibatasi sistem",
                    isOptional = false,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "Izin Notifikasi",
                    ok = inputs.notifGranted,
                    detail = if (inputs.notifGranted) "diizinkan ✓" else "belum diizinkan",
                    isOptional = false,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "Anti-Deteksi",
                    ok = isAdbTrulyConnected,
                    detail = if (isAdbTrulyConnected) {
                        "siap (via ADB uid ${inputs.adbUid})"
                    } else {
                        "nonaktif (butuh ADB Wireless)"
                    },
                    isOptional = true,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "Phantom Guard",
                    ok = isAdbTrulyConnected && inputs.phantomDisabled,
                    detail = when {
                        !isAdbTrulyConnected -> "nonaktif (butuh ADB Wireless)"
                        inputs.phantomDisabled -> "aktif (anti-kill)"
                        else -> "standar"
                    },
                    isOptional = true,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "ADB Wireless",
                    ok = isAdbTrulyConnected,
                    detail = when {
                        isAdbTrulyConnected -> "aktif (uid ${inputs.adbUid}, port ${if (inputs.adbPort > 0) inputs.adbPort else "lokal"})"
                        inputs.devOptionsEnabled == false -> "terputus (Opsi Pengembang mati)"
                        inputs.adbPaired -> "terputus (cek Debug nirkabel)"
                        else -> "belum dipasangkan (wajib otonom)"
                    },
                    isOptional = true,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "Keyboard Virtual",
                    ok = inputs.imeRegistered,
                    detail = if (inputs.imeRegistered) "aktif & terdaftar (Maestro-parity) ✓" else "belum diaktifkan (opsional)",
                    isOptional = true,
                    category = HealthCategory.CORE
                ),
                HealthItem(
                    name = "Server Lokal",
                    ok = inputs.localServerRunning,
                    detail = if (inputs.localServerRunning) {
                        val origin = if (inputs.localServerTriggeredRemotely) "dipicu remote" else "manual"
                        val pinStr = if (inputs.localServerPinActive) "aktif" else "nonaktif"
                        "port 8765 aktif ($origin, ${inputs.localServerClients} klien, PIN $pinStr)"
                    } else {
                        "nonaktif (port 8765 tertutup)"
                    },
                    isOptional = true,
                    category = HealthCategory.REMOTE_CONTROL
                ),
                HealthItem(
                    name = "Capture Layar",
                    ok = inputs.captureAlive,
                    detail = if (inputs.captureAlive) "streaming aktif" else "nonaktif (switch off)",
                    isOptional = true,
                    category = HealthCategory.REMOTE_CONTROL
                )
            )
            return HealthReport(items, inputs.errorLines)
        }
    }
}
