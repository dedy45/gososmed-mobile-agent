package com.gososmed.agent.hiding

import android.content.Context
import android.content.pm.ApplicationInfo
import android.text.Editable
import android.text.TextWatcher
import android.view.ViewGroup
import android.widget.CheckBox
import android.widget.EditText
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.gososmed.agent.privileged.PrivilegedShellHolder

/**
 * Dialog pengelolaan daftar aplikasi dan sinyal Anti-Deteksi per-app.
 * Disimpan persisten di [DynamicHidingManager] (`SharedPreferences("hiding_config")`).
 */
object HidingUiController {

    private data class AppEntry(
        val packageName: String,
        val label: String,
        val isSystem: Boolean,
    )

    fun showManagerDialog(context: Context, onChanged: () -> Unit = {}) {
        val manager = DynamicHidingManager.getInstance(context)
        val pm = context.packageManager
        val allApps = try {
            pm.getInstalledApplications(0)
                .filter { it.packageName != context.packageName }
                .map { app ->
                    AppEntry(
                        packageName = app.packageName,
                        label = try { pm.getApplicationLabel(app).toString().ifBlank { app.packageName } } catch (_: Throwable) { app.packageName },
                        isSystem = (app.flags and ApplicationInfo.FLAG_SYSTEM) != 0,
                    )
                }
                .distinctBy { it.packageName }
                .sortedWith(compareBy({ it.label.lowercase() }, { it.packageName }))
        } catch (_: Throwable) {
            emptyList()
        }

        val pad = (16 * context.resources.displayMetrics.density).toInt()
        val smallPad = (8 * context.resources.displayMetrics.density).toInt()

        val root = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(pad, smallPad, pad, smallPad)
        }

        val adbReady = PrivilegedShellHolder.get().status().available
        val notice = TextView(context).apply {
            textSize = 12f
            text = buildString {
                append(if (adbReady) "Status ADB: SIAP (shell_adb aktif)." else "Status ADB: BELUM AKTIF (Langkah 3 wajib agar penyembunyian berjalan).")
                if (manager.lastHidingError.isNotEmpty()) {
                    append("\nKendala: ${manager.lastHidingError}")
                }
                append("\nPilih aplikasi yang ingin disembunyikan sinyal debugnya saat dibuka.")
                append("\nCatatan: Fitur ini tidak menembus Play Integrity, deteksi root/bootloader, atau pemindaian nama paket.")
            }
        }
        root.addView(notice)

        val searchInput = EditText(context).apply {
            hint = "Cari nama aplikasi atau package..."
            isSingleLine = true
        }
        root.addView(searchInput)

        val showSystemCb = CheckBox(context).apply {
            text = "Tampilkan aplikasi sistem"
            isChecked = false
        }
        root.addView(showSystemCb)

        val listContainer = LinearLayout(context).apply {
            orientation = LinearLayout.VERTICAL
        }
        val scrollView = ScrollView(context).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                (360 * context.resources.displayMetrics.density).toInt(),
            )
            addView(listContainer)
        }
        root.addView(scrollView)

        fun renderList() {
            val cfg = manager.getConfig()
            val query = searchInput.text?.toString()?.trim()?.lowercase().orEmpty()
            val showSys = showSystemCb.isChecked
            listContainer.removeAllViews()

            val knownConfigured = cfg.rules.keys
            val installedMap = allApps.associateBy { it.packageName }
            val syntheticEntries = knownConfigured
                .filter { it !in installedMap }
                .map { AppEntry(it, "$it (belum terpasang)", isSystem = false) }

            val merged = (allApps + syntheticEntries)
                .filter { entry ->
                    val visibleByType = showSys || !entry.isSystem || entry.packageName in knownConfigured
                    val matchesQuery = query.isEmpty() ||
                        entry.label.lowercase().contains(query) ||
                        entry.packageName.lowercase().contains(query)
                    visibleByType && matchesQuery
                }
                .sortedWith(
                    compareByDescending<AppEntry> { it.packageName in cfg.rules }
                        .thenBy { it.label.lowercase() }
                )

            if (merged.isEmpty()) {
                listContainer.addView(TextView(context).apply {
                    text = "Tidak ada aplikasi yang cocok."
                    setPadding(0, smallPad, 0, smallPad)
                })
                return
            }

            for (entry in merged) {
                val activeSignals = cfg.rules[entry.packageName].orEmpty()
                val row = LinearLayout(context).apply {
                    orientation = LinearLayout.VERTICAL
                    setPadding(0, smallPad, 0, smallPad)
                    isClickable = true
                    isFocusable = true
                    setOnClickListener {
                        showPerAppSignalsDialog(context, manager, entry) {
                            renderList()
                            onChanged()
                        }
                    }
                }
                val title = TextView(context).apply {
                    text = if (activeSignals.isNotEmpty()) "✓ ${entry.label}" else entry.label
                    textSize = 14f
                    setTypeface(typeface, if (activeSignals.isNotEmpty()) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
                }
                val sub = TextView(context).apply {
                    textSize = 11f
                    alpha = 0.78f
                    text = if (activeSignals.isEmpty()) {
                        "${entry.packageName}\nNonaktif (ketuk untuk atur)"
                    } else {
                        val labels = activeSignals.sortedBy { it.ordinal }.joinToString(", ") { signalShortLabel(it) }
                        "${entry.packageName}\nAktif: $labels"
                    }
                }
                row.addView(title)
                row.addView(sub)
                listContainer.addView(row)
            }
        }

        searchInput.addTextChangedListener(object : TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
            override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}
            override fun afterTextChanged(s: Editable?) {
                renderList()
            }
        })
        showSystemCb.setOnCheckedChangeListener { _, _ -> renderList() }

        renderList()

        MaterialAlertDialogBuilder(context)
            .setTitle("Anti-Deteksi Per-App")
            .setView(root)
            .setPositiveButton("Selesai") { _, _ -> onChanged() }
            .setNeutralButton("Reset Default") { _, _ ->
                manager.saveConfig(DynamicHidingManager.defaultConfig())
                Toast.makeText(context, "Daftar default dipulihkan", Toast.LENGTH_SHORT).show()
                onChanged()
            }
            .show()
    }

    private fun showPerAppSignalsDialog(
        context: Context,
        manager: DynamicHidingManager,
        entry: AppEntry,
        onSaved: () -> Unit,
    ) {
        val signals = arrayOf(
            Signal.DEVELOPER_OPTIONS,
            Signal.USB_DEBUGGING,
            Signal.WIRELESS_DEBUGGING,
            Signal.ACCESSIBILITY,
        )
        val labels = arrayOf(
            "Opsi Pengembang (development_settings_enabled)",
            "USB Debugging (adb_enabled)",
            "Wireless Debugging (berisiko memutus sesi ADB)",
            "Aksesibilitas (dijeda sementara, pulih otomatis via ADB watcher)",
        )
        val cfg = manager.getConfig()
        val current = cfg.rules[entry.packageName].orEmpty()
        val checked = BooleanArray(signals.size) { signals[it] in current }

        MaterialAlertDialogBuilder(context)
            .setTitle("${entry.label}\n${entry.packageName}")
            .setMultiChoiceItems(labels, checked) { _, which, isChecked ->
                checked[which] = isChecked
            }
            .setPositiveButton("Simpan") { _, _ ->
                val selected = linkedSetOf<Signal>()
                for (i in signals.indices) {
                    if (checked[i]) selected.add(signals[i])
                }
                val newRules = cfg.rules.toMutableMap()
                if (selected.isEmpty()) {
                    newRules.remove(entry.packageName)
                } else {
                    newRules[entry.packageName] = selected
                }
                manager.saveConfig(cfg.copy(rules = newRules))
                onSaved()
            }
            .setNegativeButton("Batal", null)
            .show()
    }

    private fun signalShortLabel(signal: Signal): String = when (signal) {
        Signal.DEVELOPER_OPTIONS -> "Dev"
        Signal.USB_DEBUGGING -> "USB Debug"
        Signal.WIRELESS_DEBUGGING -> "Wireless Debug"
        Signal.ACCESSIBILITY -> "A11y"
    }
}
