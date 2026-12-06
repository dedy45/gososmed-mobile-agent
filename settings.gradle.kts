pluginManagement {
    repositories {
        google()
        // Mirror resmi Google Cloud untuk Maven Central agar runner GitHub Actions
        // tidak terkena HTTP 429 Too Many Requests dari repo.maven.apache.org.
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        gradlePluginPortal()
    }
}
dependencyResolutionManagement {
    repositoriesMode.set(RepositoriesMode.FAIL_ON_PROJECT_REPOS)
    repositories {
        google()
        maven { url = uri("https://maven-central.storage-download.googleapis.com/maven2/") }
        mavenCentral()
        // v0.9.0 — transport ADB lokal memakai `libadb-android`, yang hanya
        // diterbitkan lewat JitPack (TIDAK ada di Maven Central; terverifikasi:
        // kueri `libadb` mengembalikan numFound=0). WAJIB di sini, bukan di
        // app/build.gradle.kts, karena proyek memakai
        // RepositoriesMode.FAIL_ON_PROJECT_REPOS.
        // Bukti: docs/F0-LIBRARY-VALIDATION.md
        maven { url = uri("https://jitpack.io") }
    }
}
rootProject.name = "gososmed-mobile-agent"
include(":app")
