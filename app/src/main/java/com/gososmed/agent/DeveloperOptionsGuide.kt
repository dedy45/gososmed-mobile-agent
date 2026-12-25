package com.gososmed.agent

import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.provider.Settings

/**
 * Dynamic OEM detector for guiding users to enable Developer Options via
 * About Phone > Build Number / OS Version without hardcoding a single vendor.
 *
 * Android forbids apps from toggling DEVELOPMENT_SETTINGS_ENABLED silently
 * without WRITE_SECURE_SETTINGS (ADB/root). This helper inspects live device
 * properties and opens the closest Settings screen for the detected device.
 */
object DeveloperOptionsGuide {

    data class DeviceFacts(
        val manufacturer: String,
        val brand: String,
        val model: String,
        val androidRelease: String,
        val sdkInt: Int,
        val props: Map<String, String> = emptyMap(),
    )

    data class DeveloperGuideProfile(
        val deviceLabel: String,
        val skinName: String,
        val menuPath: String,
        val targetRowName: String,
        val tapCountText: String,
        val postEnableLocation: String,
        val extraTip: String? = null,
    )

    private val PROBE_PROP_KEYS = listOf(
        "ro.mi.os.version.name",
        "ro.miui.ui.version.name",
        "ro.build.version.oneui",
        "ro.build.version.oplusrom",
        "ro.build.version.opporom",
        "ro.vivo.os.version",
        "ro.build.version.emui",
        "ro.build.version.magic",
        "ro.tranos.version",
        "ro.build.display.id",
    )

    fun resolveProfile(facts: DeviceFacts): DeveloperGuideProfile {
        val mfr = facts.manufacturer.trim()
        val mfrLower = mfr.lowercase()
        val brandLower = facts.brand.trim().lowercase()
        val model = facts.model.trim()
        val release = facts.androidRelease.trim().ifEmpty { "API ${facts.sdkInt}" }
        val deviceLabel = listOf(mfr, model)
            .filter { it.isNotEmpty() }
            .distinctBy { it.lowercase() }
            .joinToString(" ")
            .ifEmpty { "Android" } + " • Android $release (API ${facts.sdkInt})"

        fun prop(key: String): String = facts.props[key]?.trim().orEmpty()

        val hyperOsVer = prop("ro.mi.os.version.name")
        val miuiVer = prop("ro.miui.ui.version.name")
        val oneUiVer = prop("ro.build.version.oneui")
        val oplusVer = prop("ro.build.version.oplusrom").ifEmpty { prop("ro.build.version.opporom") }
        val vivoVer = prop("ro.vivo.os.version")
        val emuiVer = prop("ro.build.version.emui")
        val magicVer = prop("ro.build.version.magic")
        val transsionVer = prop("ro.tranos.version")

        return when {
            hyperOsVer.isNotEmpty() || (isXiaomiFamily(mfrLower, brandLower) && miuiVer.startsWith("V816", true)) -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (hyperOsVer.isNotEmpty()) "HyperOS ($hyperOsVer)" else "HyperOS",
                    menuPath = "Setelan > Tentang telepon",
                    targetRowName = "Versi OS",
                    tapCountText = "7×",
                    postEnableLocation = "Setelan > Setelan tambahan > Opsi pengembang",
                    extraTip = "Setelah Opsi pengembang aktif, nyalakan Debug nirkabel serta Debugging USB (Setelan keamanan) bila diminta.",
                )
            }
            miuiVer.isNotEmpty() || isXiaomiFamily(mfrLower, brandLower) -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (miuiVer.isNotEmpty()) "MIUI ($miuiVer)" else "MIUI / HyperOS",
                    menuPath = "Setelan > Tentang telepon",
                    targetRowName = "Versi MIUI / Versi OS",
                    tapCountText = "7×",
                    postEnableLocation = "Setelan > Setelan tambahan > Opsi pengembang",
                    extraTip = "Jika diminta PIN/pola kunci layar, konfirmasi lalu aktifkan Debug nirkabel dan Debugging USB (Setelan keamanan).",
                )
            }
            oneUiVer.isNotEmpty() || mfrLower.contains("samsung") || brandLower.contains("samsung") -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (oneUiVer.isNotEmpty()) "One UI ($oneUiVer)" else "One UI",
                    menuPath = "Pengaturan > Tentang ponsel > Informasi perangkat lunak",
                    targetRowName = "Nomor versi (Build number)",
                    tapCountText = "7×",
                    postEnableLocation = "Pengaturan > Pilihan pengembang (paling bawah)",
                    extraTip = "Masukkan PIN, pola, atau sidik jari kunci layar jika diminta sistem.",
                )
            }
            oplusVer.isNotEmpty() || mfrLower.contains("oppo") || mfrLower.contains("oneplus") ||
                brandLower.contains("oppo") || brandLower.contains("realme") || brandLower.contains("oneplus") -> {
                val skin = when {
                    brandLower.contains("realme") -> "Realme UI"
                    brandLower.contains("oneplus") || mfrLower.contains("oneplus") -> "OxygenOS"
                    else -> "ColorOS"
                }
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (oplusVer.isNotEmpty()) "$skin ($oplusVer)" else skin,
                    menuPath = "Pengaturan > Tentang perangkat > Versi",
                    targetRowName = "Nomor kompilasi / Nomor versi",
                    tapCountText = "7×",
                    postEnableLocation = "Pengaturan > Pengaturan tambahan / Sistem > Opsi pengembang",
                    extraTip = "Pada beberapa versi ColorOS, aktifkan juga 'Matikan pemantauan izin' bila diminta saat otomasi.",
                )
            }
            vivoVer.isNotEmpty() || mfrLower.contains("vivo") || brandLower.contains("vivo") || brandLower.contains("iqoo") -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (vivoVer.isNotEmpty()) "FuntouchOS / OriginOS ($vivoVer)" else "FuntouchOS / OriginOS",
                    menuPath = "Pengaturan > Tentang ponsel > Informasi perangkat lunak",
                    targetRowName = "Nomor versi (Build number)",
                    tapCountText = "7×",
                    postEnableLocation = "Pengaturan > Sistem > Opsi developer",
                )
            }
            magicVer.isNotEmpty() || brandLower.contains("honor") || mfrLower.contains("honor") -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (magicVer.isNotEmpty()) "MagicOS ($magicVer)" else "MagicOS",
                    menuPath = "Pengaturan > Tentang ponsel",
                    targetRowName = "Nomor build (Build number)",
                    tapCountText = "7×",
                    postEnableLocation = "Pengaturan > Sistem & pembaruan > Opsi pengembang",
                )
            }
            emuiVer.isNotEmpty() || mfrLower.contains("huawei") || brandLower.contains("huawei") -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (emuiVer.isNotEmpty()) "EMUI ($emuiVer)" else "EMUI",
                    menuPath = "Pengaturan > Tentang ponsel",
                    targetRowName = "Nomor build (Build number)",
                    tapCountText = "7×",
                    postEnableLocation = "Pengaturan > Sistem & pembaruan > Opsi pengembang",
                )
            }
            transsionVer.isNotEmpty() || brandLower.contains("infinix") || brandLower.contains("tecno") ||
                brandLower.contains("itel") || mfrLower.contains("transsion") -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = if (transsionVer.isNotEmpty()) "HiOS / XOS ($transsionVer)" else "HiOS / XOS",
                    menuPath = "Pengaturan > Ponsel saya (My Phone)",
                    targetRowName = "Nomor bentukan (Build number)",
                    tapCountText = "7×",
                    postEnableLocation = "Pengaturan > Sistem > Opsi pengembang",
                )
            }
            mfrLower.contains("asus") || brandLower.contains("asus") -> {
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = "ZenUI / ROG UI",
                    menuPath = "Setelan > Tentang ponsel > Informasi perangkat lunak",
                    targetRowName = "Nomor bentukan (Build number)",
                    tapCountText = "7×",
                    postEnableLocation = "Setelan > Sistem > Opsi developer",
                )
            }
            else -> {
                val buildId = prop("ro.build.display.id")
                val genericSkin = if (buildId.isNotEmpty()) "Android ($buildId)" else "Android"
                DeveloperGuideProfile(
                    deviceLabel = deviceLabel,
                    skinName = genericSkin,
                    menuPath = "Setelan > Tentang ponsel (gulir ke bawah)",
                    targetRowName = "Nomor build (Build number)",
                    tapCountText = "7–8×",
                    postEnableLocation = "Setelan > Sistem > Opsi developer",
                    extraTip = "Masukkan PIN/pola jika diminta, lalu nyalakan Debug nirkabel di dalam Opsi developer.",
                )
            }
        }
    }

    private fun isXiaomiFamily(mfrLower: String, brandLower: String): Boolean =
        mfrLower.contains("xiaomi") || brandLower.contains("redmi") || brandLower.contains("poco")

    fun detectCurrentDevice(): DeveloperGuideProfile {
        val props = buildMap {
            for (key in PROBE_PROP_KEYS) {
                val value = readSystemProp(key)
                if (value.isNotEmpty()) put(key, value)
            }
        }
        return resolveProfile(
            DeviceFacts(
                manufacturer = Build.MANUFACTURER.orEmpty(),
                brand = Build.BRAND.orEmpty(),
                model = Build.MODEL.orEmpty(),
                androidRelease = Build.VERSION.RELEASE.orEmpty(),
                sdkInt = Build.VERSION.SDK_INT,
                props = props,
            )
        )
    }

    fun isDeveloperOptionsEnabled(context: Context): Boolean = try {
        Settings.Global.getInt(
            context.contentResolver,
            Settings.Global.DEVELOPMENT_SETTINGS_ENABLED,
            0,
        ) == 1
    } catch (_: Throwable) {
        false
    }

    fun openAboutPhoneForBuildNumber(context: Context): Boolean {
        val candidates = listOf(
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).apply {
                putExtra(":settings:fragment_args_key", "build_number")
                putExtra(":settings:show_fragment_args", Bundle().apply {
                    putString(":settings:fragment_args_key", "build_number")
                })
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            Intent(Settings.ACTION_DEVICE_INFO_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
            Intent(Settings.ACTION_SETTINGS).apply {
                flags = Intent.FLAG_ACTIVITY_NEW_TASK
            },
        )
        for (intent in candidates) {
            try {
                context.startActivity(intent)
                return true
            } catch (_: Throwable) {
            }
        }
        return false
    }

    private fun readSystemProp(key: String): String {
        try {
            val cls = Class.forName("android.os.SystemProperties")
            val get = cls.getMethod("get", String::class.java, String::class.java)
            val result = (get.invoke(null, key, "") as? String)?.trim().orEmpty()
            if (result.isNotEmpty()) return result
        } catch (_: Throwable) {
        }
        return try {
            val proc = ProcessBuilder("getprop", key).redirectErrorStream(true).start()
            val out = proc.inputStream.bufferedReader().readText().trim()
            proc.waitFor()
            out
        } catch (_: Throwable) {
            ""
        }
    }
}
