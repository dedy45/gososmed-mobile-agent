package com.gososmed.agent

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DeveloperOptionsGuideTest {

    @Test
    fun `detects HyperOS from ro_mi_os_version_name dynamically`() {
        val profile = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts(
                manufacturer = "Xiaomi",
                brand = "Redmi",
                model = "2312DRA50G",
                androidRelease = "15",
                sdkInt = 35,
                props = mapOf("ro.mi.os.version.name" to "OS2.0.1.0"),
            )
        )
        assertTrue(profile.skinName.contains("HyperOS"))
        assertTrue(profile.skinName.contains("OS2.0.1.0"))
        assertEquals("Versi OS", profile.targetRowName)
        assertTrue(profile.deviceLabel.contains("2312DRA50G"))
    }

    @Test
    fun `detects MIUI when miui prop present without HyperOS`() {
        val profile = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts(
                manufacturer = "Xiaomi",
                brand = "POCO",
                model = "2201116PG",
                androidRelease = "13",
                sdkInt = 33,
                props = mapOf("ro.miui.ui.version.name" to "V140"),
            )
        )
        assertTrue(profile.skinName.contains("MIUI"))
        assertTrue(profile.targetRowName.contains("MIUI"))
    }

    @Test
    fun `detects Samsung One UI, OPPO ColorOS, Realme UI, OnePlus OxygenOS, Vivo, Huawei, Honor, Transsion, and ASUS`() {
        val samsung = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("samsung", "samsung", "SM-S928B", "14", 34, mapOf("ro.build.version.oneui" to "60100"))
        )
        assertTrue(samsung.skinName.contains("One UI"))
        assertTrue(samsung.menuPath.contains("Informasi perangkat lunak"))

        val oppo = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("OPPO", "OPPO", "CPH2551", "14", 34, mapOf("ro.build.version.oplusrom" to "V14.0"))
        )
        assertTrue(oppo.skinName.contains("ColorOS"))
        assertTrue(oppo.menuPath.contains("Versi"))

        val realme = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("realme", "realme", "RMX3840", "14", 34)
        )
        assertTrue(realme.skinName.contains("Realme UI"))

        val oneplus = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("OnePlus", "OnePlus", "CPH2581", "14", 34)
        )
        assertTrue(oneplus.skinName.contains("OxygenOS"))

        val vivo = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("vivo", "iQOO", "I2301", "14", 34, mapOf("ro.vivo.os.version" to "14.0"))
        )
        assertTrue(vivo.skinName.contains("FuntouchOS"))

        val huawei = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("HUAWEI", "HUAWEI", "ALN-L29", "12", 31, mapOf("ro.build.version.emui" to "14.2"))
        )
        assertTrue(huawei.skinName.contains("EMUI"))

        val honor = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("HONOR", "HONOR", "BVL-N49", "14", 34, mapOf("ro.build.version.magic" to "8.0"))
        )
        assertTrue(honor.skinName.contains("MagicOS"))

        val infinix = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("INFINIX", "Infinix", "X6837", "14", 34)
        )
        assertTrue(infinix.skinName.contains("HiOS"))
        assertTrue(infinix.menuPath.contains("Ponsel saya"))

        val asus = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("asus", "asus", "AI2401", "14", 34)
        )
        assertTrue(asus.skinName.contains("ZenUI"))
    }

    @Test
    fun `generic fallback uses actual detected device facts without hardcoding Xiaomi`() {
        val pixel = DeveloperOptionsGuide.resolveProfile(
            DeveloperOptionsGuide.DeviceFacts("Google", "google", "Pixel 9", "15", 35, mapOf("ro.build.display.id" to "AP3A.241005.015"))
        )
        assertTrue(pixel.deviceLabel.contains("Google Pixel 9"))
        assertTrue(pixel.deviceLabel.contains("Android 15"))
        assertTrue(pixel.skinName.contains("AP3A.241005.015"))
        assertEquals("7–8×", pixel.tapCountText)
        assertTrue(!pixel.menuPath.contains("MIUI", ignoreCase = true))
        assertTrue(!pixel.postEnableLocation.contains("Xiaomi", ignoreCase = true))
    }
}
