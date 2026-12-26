plugins {
    id("com.android.application")
    id("org.jetbrains.kotlin.android")
}

android {
    namespace = "com.gososmed.agent"
    compileSdk = 34

    // P0-1 (Plan 07): signing material TIDAK lagi tinggal di repo. Keystore
    // lama (keystore/gososmed-release.jks, password pernah in-repo) PERNYAH
    // PUBLIK → dinyatakan MATI dan tidak dipakai lagi; APK lama tidak bisa
    // upgrade ke APK baru (signature beda) → uninstall-install ulang.
    // Release kini ditandatangani dari environment:
    //   GOSOSMED_KEYSTORE_FILE, GOSOSMED_STORE_PASSWORD,
    //   GOSOSMED_KEY_ALIAS,   GOSOSMED_KEY_PASSWORD
    // — diisi workflow release dari GitHub Secrets. Build lokal tanpa env
    // tersebut menghasilkan APK release TIDAK bertanda tangan (unsigned);
    // workflow menolaknya lewat `apksigner verify` sebelum rilis.
    signingConfigs {
        val envKsPath = System.getenv("GOSOSMED_KEYSTORE_FILE")
        val envStorePass = System.getenv("GOSOSMED_STORE_PASSWORD")
        val envKeyPass = System.getenv("GOSOSMED_KEY_PASSWORD")
        val envKeyAlias = System.getenv("GOSOSMED_KEY_ALIAS") ?: "gososmed"
        if (envKsPath != null && envStorePass != null && envKeyPass != null) {
            create("gososmed") {
                storeFile = file(envKsPath)
                storePassword = envStorePass
                keyAlias = envKeyAlias
                keyPassword = envKeyPass
            }
        }
    }

    defaultConfig {
        applicationId = "com.gososmed.agent"
        minSdk = 26
        targetSdk = 34
        // versionCode 77 = 1.2.25-dev.1 (DEV) — per-app hiding guardrails & A11y merge, PiP window filter, startup recovery, watcher state machine, a11y_paused_by_hiding telemetry, and shopee/x platform parity.
        versionCode = 77
        versionName = "1.2.25-dev.1"
        // Single source of truth untuk seluruh domain & paket TWA (Zero-Hardcode).
        // Override saat pindah domain/VPS cukup lewat env var (`GOSOSMED_BASE_DOMAIN` atau
        // per-endpoint `GOSOSMED_*`) atau `-Pgososmed.*` tanpa menyunting kode Kotlin/Manifest.
        fun cfg(prop: String, env: String, defaultValue: String): String =
            (project.findProperty(prop) as? String)?.trim()?.takeIf { it.isNotEmpty() }
                ?: System.getenv(env)?.trim()?.takeIf { it.isNotEmpty() }
                ?: defaultValue

        val baseDomain = cfg("gososmed.baseDomain", "GOSOSMED_BASE_DOMAIN", "bamsbung.id")
        val prodWsUrl = cfg("gososmed.prodWsUrl", "GOSOSMED_PROD_WS_URL", "wss://api.$baseDomain/v1/agent/ws")
        val devWsUrl = cfg("gososmed.devWsUrl", "GOSOSMED_DEV_WS_URL", "wss://dev-api.$baseDomain/v1/agent/ws")
        val prodDashboardUrl = cfg("gososmed.prodDashboardUrl", "GOSOSMED_PROD_DASHBOARD_URL", "https://app.$baseDomain/byod")
        val devDashboardUrl = cfg("gososmed.devDashboardUrl", "GOSOSMED_DEV_DASHBOARD_URL", "https://dev-app.$baseDomain/byod")
        val prodPairHost = cfg("gososmed.prodPairHost", "GOSOSMED_PROD_PAIR_HOST", "pair.$baseDomain")
        val devPairHost = cfg("gososmed.devPairHost", "GOSOSMED_DEV_PAIR_HOST", "dev-pair.$baseDomain")
        val prodTwaPackage = cfg("gososmed.prodTwaPackage", "GOSOSMED_PROD_TWA_PACKAGE", "id.bamsbung.app")
        val devTwaPackage = cfg("gososmed.devTwaPackage", "GOSOSMED_DEV_TWA_PACKAGE", "id.bamsbung.app.dev")

        fun q(s: String) = "\"${s.replace("\\", "\\\\").replace("\"", "\\\"")}\""
        buildConfigField("String", "PROD_WS_URL", q(prodWsUrl))
        buildConfigField("String", "DEV_WS_URL", q(devWsUrl))
        buildConfigField("String", "PROD_DASHBOARD_URL", q(prodDashboardUrl))
        buildConfigField("String", "DEV_DASHBOARD_URL", q(devDashboardUrl))
        buildConfigField("String", "PROD_PAIR_HOST", q(prodPairHost))
        buildConfigField("String", "DEV_PAIR_HOST", q(devPairHost))
        buildConfigField("String", "PROD_TWA_PACKAGE", q(prodTwaPackage))
        buildConfigField("String", "DEV_TWA_PACKAGE", q(devTwaPackage))
        // Pemilihan lingkungan dikendalikan dinamis oleh SharedPreferences dan toggle UI.
        buildConfigField("String", "DEFAULT_WS_URL", q(prodWsUrl))
        buildConfigField("String", "FALLBACK_WS_URL", q(devWsUrl))

        manifestPlaceholders["prodPairHost"] = prodPairHost
        manifestPlaceholders["devPairHost"] = devPairHost
        manifestPlaceholders["prodTwaPackage"] = prodTwaPackage
        manifestPlaceholders["devTwaPackage"] = devTwaPackage
    }

    buildTypes {
        debug {
            // AgentReceiver exported hanya di debug: `adb shell am broadcast`
            // dipakai untuk QA. Release tidak punya pemanggil eksternal sah.
            manifestPlaceholders["agentReceiverExported"] = "true"
        }
        release {
            isMinifyEnabled = false
            proguardFiles(
                getDefaultProguardFile("proguard-android-optimize.txt"),
                "proguard-rules.pro"
            )
            signingConfig = signingConfigs.findByName("gososmed")
            manifestPlaceholders["agentReceiverExported"] = "false"
        }
    }

    compileOptions {
        sourceCompatibility = JavaVersion.VERSION_17
        targetCompatibility = JavaVersion.VERSION_17
    }
    kotlinOptions {
        jvmTarget = "17"
    }
    buildFeatures {
        viewBinding = true
        buildConfig = true
    }
}

dependencies {
    implementation("androidx.core:core-ktx:1.13.1")
    implementation("androidx.appcompat:appcompat:1.7.0")
    implementation("com.google.android.material:material:1.12.0")
    implementation("androidx.activity:activity-ktx:1.9.2")
    // Chrome Custom Tabs untuk tombol "Buka Dasbor GoSosmed" (proses Chrome terpisah, tanpa WebView).
    implementation("androidx.browser:browser:1.8.0")
    // OkHttp for outbound WebSocket to the GoSosmed agenthub.
    implementation("com.squareup.okhttp3:okhttp:4.12.0")
    implementation("org.jetbrains.kotlinx:kotlinx-coroutines-android:1.8.1")
    // In-App Google QR Code Scanner (ML Kit / Play Services) untuk scan QR dasbor 1-tap.
    implementation("com.google.android.gms:play-services-code-scanner:16.1.0")
    // v0.9.0 TRANSPORT TIER 1 — ADB lokal (menggantikan Shizuku).
    // Dependency dev.rikka.shizuku:* sudah DIHAPUS TOTAL. Transport shell kini
    // klien ADB di dalam APK sendiri: pairing ke adbd lokal lewat Debug
    // nirkabel, tanpa aplikasi pihak ketiga.
    //
    // Koordinat diverifikasi langsung dari POM JitPack (bukan dari artikel):
    //   https://jitpack.io/com/github/MuntashirAkon/libadb-android/3.1.1/
    //   -> com.github.MuntashirAkon:libadb-android:3.1.1 (packaging aar)
    // Library ini Apache-2.0 (dari dual GPL-3.0-or-later OR Apache-2.0).
    // Ia SUDAH membawa bcprov-jdk15to18:1.81 dan spake2-android:2.2.1 sebagai
    // dependensi runtime.
    //
    // KOREKSI v0.9.8 — kalimat lama di sini berbunyi "jadi TLS/pairing tidak
    // perlu ditambah manual". ITU SALAH, dan kesalahan itulah yang membuat
    // pairing selalu gagal di HP pengguna dengan:
    //
    //   adb_pair_failed: java.lang.NoSuchMethodException:
    //     com.android.org.conscrypt.Conscrypt.exportKeyingMaterial
    //     [class javax.net.ssl.SSLSocket, class java.lang.String, class [B, int]
    //
    // Penelusuran ke sumber library (PairingConnectionCtx.java:157-179):
    //   if (SslUtils.isCustomConscrypt()) conscryptClass = Class.forName("org.conscrypt.Conscrypt");
    //   else                              conscryptClass = Class.forName("com.android.org.conscrypt.Conscrypt");
    //   conscryptClass.getMethod("exportKeyingMaterial", SSLSocket.class, String.class, byte[].class, int.class);
    //
    // `com.android.org.conscrypt.Conscrypt.exportKeyingMaterial` adalah API
    // TERSEMBUNYI (@UnsupportedAppUsage) yang TIDAK bisa direfleksikan oleh app
    // dengan targetSdk 34 — karena itu NoSuchMethodException, dan pairing mati
    // SEBELUM sempat mengirim kode. Bukan soal kode pairing yang salah.
    //
    // README libadb-android ("Adding Dependencies") mensyaratkan SALAH SATU dari
    // dua hal untuk pairing TLS di Android 9+, dan aplikasi ini tidak punya
    // keduanya:
    //   a) bypass API tersembunyi (org.lsposed.hiddenapibypass) — trik rapuh, atau
    //   b) Conscrypt versi sendiri — "the recommended choice" menurut README.
    // Kami memilih (b): tanpa trik tersembunyi, dan tidak akan patah saat Google
    // memperketat kebijakan API lagi.
    //
    // Efeknya: SslUtils.getSslContext() berhasil memuat "org.conscrypt.OpenSSLProvider",
    // menandai customConscrypt = true, sehingga PairingConnectionCtx memakai
    // `org.conscrypt.Conscrypt` (API PUBLIK milik library yang kita bawa) alih-alih
    // Conscrypt platform yang tersembunyi.
    //
    // Catatan ukuran: artefak ini membawa .so native untuk tiap ABI sehingga APK
    // bertambah besar. Itu konsekuensi yang diterima — pairing yang berfungsi jauh
    // lebih penting daripada APK yang ramping.
    implementation("org.conscrypt:conscrypt-android:2.5.3")
    implementation("com.github.MuntashirAkon:libadb-android:3.1.1")
    //
    // bcpkix dipakai HANYA untuk membuat sertifikat X.509 self-signed
    // (AdbKeyStore). Dipilih daripada `sun-security-android` yang dipakai
    // contoh resmi libadb, karena pilihan itu memerlukan `hiddenapibypass`
    // untuk menembus API tersembunyi Android — trik rapuh yang bisa patah di
    // Android berikutnya. Versi 1.81 DISAMAKAN dengan bcprov yang dibawa
    // libadb supaya tidak ada dua versi BouncyCastle di satu classpath.
    // Kunci eksak bcprov/bcutil/bcpkix 1.81 dengan exclude rentang dinamis [1.81,1.82)
    // di POM BouncyCastle agar Gradle tidak melakukan HEAD maven-metadata.xml di CI
    // yang memicu HTTP 429 Too Many Requests pada runner GitHub Actions.
    implementation("org.bouncycastle:bcprov-jdk15to18:1.81")
    implementation("org.bouncycastle:bcutil-jdk15to18:1.81") {
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
    }
    implementation("org.bouncycastle:bcpkix-jdk15to18:1.81") {
        exclude(group = "org.bouncycastle", module = "bcprov-jdk15to18")
        exclude(group = "org.bouncycastle", module = "bcutil-jdk15to18")
    }
    //
    // P1-1 (Plan 07): unit test JVM pertama (HierarchySerializer/AgentCommand
    // jalur service-null) — dijalankan CI step testDebugUnitTest.
    testImplementation("junit:junit:4.13.2")
    // org.json di android.jar adalah stub yang melempar "not mocked" di JVM
    // unit test; artifact asli menggantikan stub agar JSONObject bekerja.
    testImplementation("org.json:json:20240303")
}
