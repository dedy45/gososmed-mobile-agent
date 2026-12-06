package com.gososmed.agent

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.media.MediaScannerConnection
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import com.gososmed.agent.privileged.PrivilegedShell
import com.gososmed.agent.privileged.PrivilegedShellHolder
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.FileInputStream
import java.io.FileOutputStream
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

/**
 * Native media staging and fail-closed cleanup for BYOD mobile publishing.
 *
 * Downloads media from [url] into a temporary cache file, verifies byte length
 * and SHA-256 digest, deduplicates against existing DCIM/Camera entries, then
 * promotes to shared storage via MediaStore (API 29+) or legacy DCIM/Camera
 * write with MediaScanner (API < 29).
 */
object MediaStager {

    private const val TAG = "GoAgent"
    private const val CONNECT_TIMEOUT_MS = 30_000
    private const val READ_TIMEOUT_MS = 30_000
    private const val BUFFER_SIZE = 64 * 1024
    private const val RESCAN_WAIT_MS = 1_500L

    internal val STAGED_PREFIXES = listOf("gosmed_", "gososmed_", "reel_", "staged_", "post_")

    internal val CANONICAL_SHELL_DIRS = listOf(
        "/sdcard/DCIM/Camera",
        "/sdcard/DCIM/GoSosmed",
        "/sdcard/Movies",
        "/sdcard/Download",
    )

    private val TRASHED_OR_PENDING_PREFIX = Regex("""^\.(trashed|pending)-\d+-""", RegexOption.IGNORE_CASE)

    internal data class ExistingMediaEntry(
        val id: Long,
        val uri: String,
        val displayName: String,
        val size: Long,
        val isPending: Boolean,
    )

    internal sealed class StagingPlan {
        data class Reuse(
            val keep: ExistingMediaEntry,
            val deleteEntries: List<ExistingMediaEntry>,
        ) : StagingPlan()

        data class InsertFresh(
            val deleteEntries: List<ExistingMediaEntry>,
        ) : StagingPlan()
    }

    /**
     * Canonical staged-file matcher shared by shell cleanup, MediaStore cleanup,
     * Java File sweep, and post-delete verification.
     *
     * Strips leading Android 11+ `.trashed-<ts>-` / `.pending-<ts>-` prefixes or
     * a single leading dot before checking [STAGED_PREFIXES], so personal user
     * media (`VID_*`, `IMG_*`, `Screenrecorder-*`, `showreel_*`) is never matched.
     */
    internal fun isStagedFilename(name: String): Boolean {
        val base = name.substringAfterLast('/').substringAfterLast('\\')
        if (base.isEmpty()) return false
        val stripped = when {
            TRASHED_OR_PENDING_PREFIX.containsMatchIn(base) ->
                TRASHED_OR_PENDING_PREFIX.replaceFirst(base, "")
            base.startsWith('.') -> base.drop(1)
            else -> base
        }
        val lower = stripped.lowercase()
        return STAGED_PREFIXES.any { lower.startsWith(it) }
    }

    internal fun sanitizeFilename(rawFilename: String): String {
        val base = rawFilename.substringAfterLast('/').substringAfterLast('\\').trim()
        return if (base.isEmpty() || base == "." || base == "..") {
            "staged_${System.currentTimeMillis()}.mp4"
        } else {
            base
        }
    }

    internal fun splitFilename(filename: String): Pair<String, String> {
        val dot = filename.lastIndexOf('.')
        return if (dot > 0 && dot < filename.length - 1) {
            filename.substring(0, dot) to filename.substring(dot + 1)
        } else {
            filename to ""
        }
    }

    internal fun duplicateVariantLikePattern(filename: String): String {
        val (base, ext) = splitFilename(filename)
        return if (ext.isNotEmpty()) "$base (%).$ext" else "$base (%)"
    }

    internal fun isDuplicateVariant(candidateName: String, targetFilename: String): Boolean {
        val (base, ext) = splitFilename(targetFilename)
        val escapedBase = Regex.escape(base)
        val pattern = if (ext.isNotEmpty()) {
            "^$escapedBase \\(\\d+\\)\\.${Regex.escape(ext)}$"
        } else {
            "^$escapedBase \\(\\d+\\)$"
        }
        return Regex(pattern, RegexOption.IGNORE_CASE).matches(candidateName)
    }

    internal fun decideStagingAction(
        candidates: List<ExistingMediaEntry>,
        targetFilename: String,
        totalBytes: Long,
        expectedSha256: String,
        matchesContentHash: (ExistingMediaEntry) -> Boolean,
    ): StagingPlan {
        val relevant = candidates.filter {
            it.displayName.equals(targetFilename, ignoreCase = true) ||
                isDuplicateVariant(it.displayName, targetFilename)
        }
        val reusable = relevant.firstOrNull { candidate ->
            candidate.displayName.equals(targetFilename, ignoreCase = true) &&
                !candidate.isPending &&
                candidate.size == totalBytes &&
                (expectedSha256.isBlank() || matchesContentHash(candidate))
        }
        return if (reusable != null) {
            StagingPlan.Reuse(
                keep = reusable,
                deleteEntries = relevant.filter { it.id != reusable.id },
            )
        } else {
            StagingPlan.InsertFresh(deleteEntries = relevant)
        }
    }

    internal fun normalizeStoragePath(path: String): String {
        val trimmed = path.trim()
        return when {
            trimmed.startsWith("/storage/emulated/0/") -> "/sdcard/" + trimmed.removePrefix("/storage/emulated/0/")
            trimmed == "/storage/emulated/0" -> "/sdcard"
            else -> trimmed
        }
    }

    internal fun buildShellFindNamePredicate(): String {
        return STAGED_PREFIXES.joinToString(" -o ") { prefix ->
            """-name "${prefix}*" -o -name ".*${prefix}*""""
        }
    }

    internal fun buildShellCleanupCommand(dirs: List<String> = CANONICAL_SHELL_DIRS): String {
        val dirList = dirs.joinToString(" ")
        val predicate = buildShellFindNamePredicate()
        return """for d in $dirList; do if [ -d "${'$'}d" ]; then find "${'$'}d" -maxdepth 1 -type f \( $predicate \) -exec rm -f {} +; fi; done"""
    }

    internal fun buildShellListCommand(dirs: List<String> = CANONICAL_SHELL_DIRS): String {
        val dirList = dirs.joinToString(" ")
        val predicate = buildShellFindNamePredicate()
        return """for d in $dirList; do if [ -d "${'$'}d" ]; then find "${'$'}d" -maxdepth 1 -type f \( $predicate \) -print; fi; done"""
    }

    internal fun buildMediaStoreSelection(displayNameColumn: String, includeGoSosmedDir: Boolean): String {
        val clauses = mutableListOf<String>()
        for (prefix in STAGED_PREFIXES) {
            clauses.add("$displayNameColumn LIKE '${prefix}%'")
            clauses.add("$displayNameColumn LIKE '.trashed%${prefix}%'")
            clauses.add("$displayNameColumn LIKE '.pending%${prefix}%'")
            clauses.add("$displayNameColumn LIKE '.${prefix}%'")
        }
        if (includeGoSosmedDir) {
            clauses.add("${MediaStore.MediaColumns.RELATIVE_PATH} LIKE 'DCIM/GoSosmed%'")
        }
        return clauses.joinToString(" OR ")
    }

    internal fun buildCleanupResult(
        deletedVideos: Int,
        deletedImages: Int,
        deletedPhysicalFiles: Int,
        remainingFiles: List<String>,
        shellAvailable: Boolean,
        shellError: String,
        errors: List<String>,
    ): JSONObject {
        val remainingCount = remainingFiles.size
        val isClean = remainingCount == 0
        val totalDeleted = maxOf(deletedPhysicalFiles, deletedVideos + deletedImages)
        val message = if (isClean) {
            "Terverifikasi bersih: $totalDeleted file dihapus, 0 file tersisa."
        } else {
            "$remainingCount file staging masih tersisa di storage (shell_available=$shellAvailable)."
        }

        return JSONObject().apply {
            put("ok", isClean)
            put("deleted_mediastore_videos", deletedVideos)
            put("deleted_mediastore_images", deletedImages)
            put("deleted_physical_files", deletedPhysicalFiles)
            put("remaining_count", remainingCount)
            put("remaining_files", JSONArray(remainingFiles))
            put("shell_available", shellAvailable)
            put("shell_error", shellError)
            put("errors", JSONArray(errors))
            put("message", message)
            if (!isClean) {
                val sample = remainingFiles.take(5).joinToString(", ")
                val reasonSuffix = when {
                    shellError.isNotBlank() -> " shell_error=$shellError"
                    errors.isNotEmpty() -> " errors=${errors.take(3).joinToString("; ")}"
                    else -> ""
                }
                put(
                    "error",
                    "$remainingCount file masih tersisa di storage (shell_available=$shellAvailable): $sample$reasonSuffix"
                )
            }
        }
    }

    fun stageMedia(
        context: Context,
        url: String,
        filename: String,
        expectedSha256: String,
        expectedBytes: Long,
    ): JSONObject {
        val safeFilename = sanitizeFilename(filename)
        val tmpFile = File(context.cacheDir, "stage_${System.currentTimeMillis()}_$safeFilename")
        val digest = MessageDigest.getInstance("SHA-256")
        var totalBytes = 0L

        try {
            var connection = openConnection(url)

            var redirects = 0
            while (true) {
                connection.connect()
                val code = connection.responseCode
                if (code in 300..399) {
                    val location = connection.getHeaderField("Location")
                        ?: return err("redirect with no Location header (HTTP $code)")
                    val nextUrl = URL(connection.url, location).toString()
                    connection.disconnect()
                    if (++redirects > 10) return err("too many redirects")
                    connection = openConnection(nextUrl)
                    continue
                }
                if (code !in 200..299) {
                    connection.disconnect()
                    return err("HTTP $code from server")
                }
                break
            }

            FileOutputStream(tmpFile).use { fos ->
                connection.inputStream.use { input ->
                    val buf = ByteArray(BUFFER_SIZE)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        fos.write(buf, 0, n)
                        digest.update(buf, 0, n)
                        totalBytes += n
                    }
                }
            }
            connection.disconnect()
        } catch (e: Exception) {
            tmpFile.delete()
            return err("download failed: ${e.message}")
        }

        if (expectedBytes > 0L && totalBytes != expectedBytes) {
            tmpFile.delete()
            return err("byte length mismatch")
        }

        val computedHex = digest.digest().joinToString("") { "%02x".format(it) }
        if (expectedSha256.isNotBlank() && computedHex != expectedSha256.lowercase()) {
            tmpFile.delete()
            return err("sha256 mismatch")
        }

        return try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                stageViaMediaStore(context, tmpFile, safeFilename, totalBytes, computedHex)
            } else {
                stageViaLegacy(context, tmpFile, safeFilename, totalBytes, computedHex)
            }
        } finally {
            tmpFile.delete()
        }
    }

    private fun openConnection(rawUrl: String): HttpURLConnection {
        val conn = URL(rawUrl).openConnection() as HttpURLConnection
        conn.connectTimeout = CONNECT_TIMEOUT_MS
        conn.readTimeout = READ_TIMEOUT_MS
        conn.instanceFollowRedirects = false
        conn.setRequestProperty("User-Agent", "GoSosmed-MediaStager/1.0")
        return conn
    }

    private fun resolveCollectionAndMime(filename: String): Pair<Uri, String> {
        return when (filename.substringAfterLast('.', "").lowercase()) {
            "jpg", "jpeg" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/jpeg"
            "png" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/png"
            "webp" -> MediaStore.Images.Media.EXTERNAL_CONTENT_URI to "image/webp"
            "mov" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/quicktime"
            "mkv" -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/x-matroska"
            else -> MediaStore.Video.Media.EXTERNAL_CONTENT_URI to "video/mp4"
        }
    }

    private fun computeStreamSha256(input: InputStream): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val buf = ByteArray(BUFFER_SIZE)
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            digest.update(buf, 0, n)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun queryExistingCameraEntries(
        context: Context,
        collectionUri: Uri,
        filename: String,
    ): List<ExistingMediaEntry> {
        val resolver = context.contentResolver
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.SIZE,
            MediaStore.MediaColumns.IS_PENDING,
        )
        val selection =
            "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE 'DCIM/Camera%' AND " +
                "(${MediaStore.MediaColumns.DISPLAY_NAME} = ? OR ${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?)"
        val selectionArgs = arrayOf(filename, duplicateVariantLikePattern(filename))

        val cursor = try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putStringArray(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION_ARGS, selectionArgs)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                }
                resolver.query(collectionUri, projection, queryArgs, null)
            } else {
                resolver.query(collectionUri, projection, selection, selectionArgs, null)
            }
        } catch (t: Throwable) {
            Log.w(TAG, "stageViaMediaStore: pre-staging query failed: ${t.message}")
            null
        } ?: return emptyList()

        val results = mutableListOf<ExistingMediaEntry>()
        cursor.use { c ->
            val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
            val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
            val sizeCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)
            val pendingCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.IS_PENDING)
            while (c.moveToNext()) {
                val id = c.getLong(idCol)
                val uri = ContentUris.withAppendedId(collectionUri, id).toString()
                results.add(
                    ExistingMediaEntry(
                        id = id,
                        uri = uri,
                        displayName = c.getString(nameCol) ?: "",
                        size = c.getLong(sizeCol),
                        isPending = c.getInt(pendingCol) != 0,
                    )
                )
            }
        }
        return results
    }

    private fun deleteExistingEntry(context: Context, entry: ExistingMediaEntry) {
        val resolver = context.contentResolver
        try {
            resolver.delete(Uri.parse(entry.uri), null, null)
        } catch (t: Throwable) {
            Log.w(TAG, "stageViaMediaStore: delete ${entry.displayName} via resolver failed: ${t.message}")
            val shell = PrivilegedShellHolder.get()
            if (shell.status().available && entry.displayName.isNotBlank()) {
                val escaped = entry.displayName.replace("'", "'\\''")
                shell.exec("rm -f '/sdcard/DCIM/Camera/$escaped'", 3_000L)
            }
        }
    }

    private fun stageViaMediaStore(
        context: Context,
        src: File,
        filename: String,
        totalBytes: Long,
        computedHex: String,
    ): JSONObject {
        val resolver = context.contentResolver
        val (collectionUri, mimeType) = resolveCollectionAndMime(filename)

        val candidates = queryExistingCameraEntries(context, collectionUri, filename)
        val plan = decideStagingAction(
            candidates = candidates,
            targetFilename = filename,
            totalBytes = totalBytes,
            expectedSha256 = computedHex,
            matchesContentHash = { entry ->
                try {
                    resolver.openInputStream(Uri.parse(entry.uri))?.use { stream ->
                        computeStreamSha256(stream) == computedHex
                    } == true
                } catch (_: Throwable) {
                    false
                }
            },
        )

        when (plan) {
            is StagingPlan.Reuse -> {
                for (dup in plan.deleteEntries) {
                    deleteExistingEntry(context, dup)
                }
                Log.i(TAG, "stageViaMediaStore: reused identical media ${plan.keep.displayName} (${plan.keep.uri})")
                return ok(plan.keep.uri, plan.keep.uri, totalBytes, computedHex)
            }
            is StagingPlan.InsertFresh -> {
                for (old in plan.deleteEntries) {
                    deleteExistingEntry(context, old)
                }
            }
        }

        val cv = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, filename)
            put(MediaStore.MediaColumns.MIME_TYPE, mimeType)
            put(MediaStore.MediaColumns.RELATIVE_PATH, "DCIM/Camera/")
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val contentUri: Uri = resolver.insert(collectionUri, cv)
            ?: return err("MediaStore.insert returned null")

        try {
            resolver.openOutputStream(contentUri)?.use { out ->
                FileInputStream(src).use { it.copyTo(out, BUFFER_SIZE) }
            } ?: return run {
                resolver.delete(contentUri, null, null)
                err("openOutputStream returned null for $contentUri")
            }
        } catch (e: Exception) {
            resolver.delete(contentUri, null, null)
            return err("write to MediaStore stream failed: ${e.message}")
        }

        val clearPending = ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }
        resolver.update(contentUri, clearPending, null, null)

        return ok(contentUri.toString(), contentUri.toString(), totalBytes, computedHex)
    }

    private fun stageViaLegacy(
        context: Context,
        src: File,
        filename: String,
        totalBytes: Long,
        computedHex: String,
    ): JSONObject {
        val dcimCamera = File(
            Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM),
            "Camera",
        )
        dcimCamera.mkdirs()

        dcimCamera.listFiles { f -> isDuplicateVariant(f.name, filename) }?.forEach { dup ->
            dup.delete()
        }

        val (_, mimeType) = resolveCollectionAndMime(filename)
        val target = File(dcimCamera, filename)

        val alreadyIdentical = target.exists() && target.length() == totalBytes && try {
            FileInputStream(target).use { computeStreamSha256(it) == computedHex }
        } catch (_: Throwable) {
            false
        }

        if (!alreadyIdentical) {
            try {
                FileInputStream(src).use { input ->
                    FileOutputStream(target, false).use { output ->
                        input.copyTo(output, BUFFER_SIZE)
                    }
                }
            } catch (e: Exception) {
                target.delete()
                return err("legacy file copy failed: ${e.message}")
            }
        }

        MediaScannerConnection.scanFile(
            context,
            arrayOf(target.absolutePath),
            arrayOf(mimeType),
            null,
        )

        return ok("file://${target.absolutePath}", target.absolutePath, totalBytes, computedHex)
    }

    private fun ok(uri: String, path: String, bytes: Long, sha256: String): JSONObject =
        JSONObject()
            .put("ok", true)
            .put(
                "result",
                JSONObject()
                    .put("uri", uri)
                    .put("path", path)
                    .put("bytes", bytes)
                    .put("sha256", sha256),
            )

    private fun err(message: String): JSONObject =
        JSONObject().put("ok", false).put("error", message)

    private fun canonicalJavaDirs(): List<File> = listOf(
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "Camera"),
        File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DCIM), "GoSosmed"),
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MOVIES),
        Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
    )

    private fun listStagedFilesViaShell(
        shell: PrivilegedShell,
        errors: MutableList<String>,
    ): Pair<Boolean, Set<String>> {
        val res = try {
            shell.exec(buildShellListCommand(), 5_000L)
        } catch (t: Throwable) {
            errors.add("shell_list_exception: ${t.javaClass.simpleName}: ${t.message}")
            return false to emptySet()
        }
        if (!res.ok) {
            val detail = res.failure ?: res.stderr.ifBlank { "exit_code=${res.exitCode}" }
            errors.add("shell_list_failed: $detail")
            return false to emptySet()
        }
        val paths = linkedSetOf<String>()
        for (line in res.stdout.lineSequence()) {
            val trimmed = line.trim()
            if (trimmed.isNotEmpty() && isStagedFilename(trimmed)) {
                paths.add(normalizeStoragePath(trimmed))
            }
        }
        return true to paths
    }

    private fun deleteMediaStoreCollection(
        context: Context,
        collectionUri: Uri,
        label: String,
        errors: MutableList<String>,
    ): Int {
        val resolver = context.contentResolver
        val selection = buildMediaStoreSelection(
            displayNameColumn = MediaStore.MediaColumns.DISPLAY_NAME,
            includeGoSosmedDir = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
        )

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            var deleted = 0
            val queryArgs = Bundle().apply {
                putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
            }
            val idsToDelete = mutableListOf<Pair<Long, String>>()
            try {
                resolver.query(
                    collectionUri,
                    arrayOf(MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME),
                    queryArgs,
                    null,
                )?.use { cursor ->
                    val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                    val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                    while (cursor.moveToNext()) {
                        idsToDelete.add(cursor.getLong(idCol) to (cursor.getString(nameCol) ?: ""))
                    }
                }
            } catch (t: Throwable) {
                errors.add("mediastore_${label}_query_failed: ${t.javaClass.simpleName}: ${t.message}")
                return 0
            }

            for ((id, name) in idsToDelete) {
                val itemUri = ContentUris.withAppendedId(collectionUri, id)
                try {
                    deleted += resolver.delete(itemUri, null, null)
                } catch (t: Throwable) {
                    errors.add("mediastore_${label}_delete_failed($name): ${t.javaClass.simpleName}: ${t.message}")
                }
            }
            return deleted
        }

        return try {
            resolver.delete(collectionUri, selection, null)
        } catch (t: Throwable) {
            errors.add("mediastore_${label}_delete_failed: ${t.javaClass.simpleName}: ${t.message}")
            0
        }
    }

    private fun queryRemainingMediaStoreEntries(
        context: Context,
        collectionUri: Uri,
        label: String,
        errors: MutableList<String>,
    ): List<String> {
        val resolver = context.contentResolver
        val selection = buildMediaStoreSelection(
            displayNameColumn = MediaStore.MediaColumns.DISPLAY_NAME,
            includeGoSosmedDir = Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q,
        )
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
        )
        val remaining = mutableListOf<String>()
        try {
            val cursor = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val queryArgs = Bundle().apply {
                    putString(android.content.ContentResolver.QUERY_ARG_SQL_SELECTION, selection)
                    putInt(MediaStore.QUERY_ARG_MATCH_PENDING, MediaStore.MATCH_INCLUDE)
                    putInt(MediaStore.QUERY_ARG_MATCH_TRASHED, MediaStore.MATCH_INCLUDE)
                }
                resolver.query(collectionUri, projection, queryArgs, null)
            } else {
                resolver.query(collectionUri, projection, selection, null, null)
            }
            cursor?.use { c ->
                val idCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = c.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val dataCol = c.getColumnIndex(MediaStore.MediaColumns.DATA)
                while (c.moveToNext()) {
                    val id = c.getLong(idCol)
                    val name = c.getString(nameCol) ?: ""
                    val dataPath = if (dataCol >= 0) c.getString(dataCol) else null
                    if (!dataPath.isNullOrBlank()) {
                        remaining.add(normalizeStoragePath(dataPath))
                    } else {
                        remaining.add("mediastore:$label:$id:$name")
                    }
                }
            }
        } catch (t: Throwable) {
            errors.add("mediastore_${label}_verify_failed: ${t.javaClass.simpleName}: ${t.message}")
        }
        return remaining
    }

    /**
     * Menghapus seluruh file media sementara hasil staging GoSosmed
     * (`gosmed_*`, `gososmed_*`, `reel_*`, `staged_*`, `post_*`, termasuk
     * varian `.trashed-*` / `.pending-*` dan direktori `DCIM/GoSosmed`).
     *
     * Kontrak fail-closed: `ok` hanya `true` jika verifikasi pasca-hapus
     * membuktikan `remaining_count == 0`.
     */
    fun cleanStagedMedia(
        context: Context,
        shell: PrivilegedShell = PrivilegedShellHolder.get(),
    ): JSONObject {
        var deletedVideos = 0
        var deletedImages = 0
        var deletedPhysicalFiles = 0
        var shellError = ""
        val errors = mutableListOf<String>()
        val pathsToRescan = linkedSetOf<String>()

        val shellAvailable = shell.status().available
        var preShellFiles: Set<String> = emptySet()

        // 1. PrivilegedShell cleanup (UID 2000) when available.
        if (shellAvailable) {
            val (_, listed) = listStagedFilesViaShell(shell, errors)
            preShellFiles = listed
            pathsToRescan.addAll(listed)
            try {
                val res = shell.exec(buildShellCleanupCommand(), 5_000L)
                Log.i(TAG, "cleanStagedMedia: shell rm ok=${res.ok} exit=${res.exitCode} failure=${res.failure}")
                if (!res.ok) {
                    shellError = res.failure ?: res.stderr.ifBlank { "exit_code=${res.exitCode}" }
                    errors.add("shell_rm_failed: $shellError")
                }
            } catch (t: Throwable) {
                shellError = "${t.javaClass.simpleName}: ${t.message}"
                errors.add("shell_rm_exception: $shellError")
                Log.w(TAG, "cleanStagedMedia: shell exec failed: $shellError")
            }
        }

        // 2. MediaStore Video & Images cleanup (including pending & trashed on API 30+).
        deletedVideos = deleteMediaStoreCollection(
            context,
            MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
            "video",
            errors,
        )
        deletedImages = deleteMediaStoreCollection(
            context,
            MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
            "image",
            errors,
        )

        // 3. Java File fallback across canonical directories.
        val javaDirs = canonicalJavaDirs()
        for (dir in javaDirs) {
            if (dir.exists() && dir.isDirectory) {
                val matches = dir.listFiles { file -> file.isFile && isStagedFilename(file.name) }
                matches?.forEach { f ->
                    pathsToRescan.add(f.absolutePath)
                    if (f.delete()) {
                        deletedPhysicalFiles++
                    } else if (f.exists()) {
                        errors.add("file_delete_failed: ${normalizeStoragePath(f.absolutePath)}")
                    }
                }
            }
        }

        // 4. Refresh MediaScanner synchronously (bounded wait) so MediaStore drops deleted files.
        if (pathsToRescan.isNotEmpty()) {
            val targets = pathsToRescan.toTypedArray()
            val latch = CountDownLatch(targets.size)
            try {
                MediaScannerConnection.scanFile(context, targets, null) { _, _ ->
                    latch.countDown()
                }
                latch.await(RESCAN_WAIT_MS, TimeUnit.MILLISECONDS)
            } catch (t: Throwable) {
                errors.add("media_scanner_failed: ${t.javaClass.simpleName}: ${t.message}")
            }
        }
        if (shell.status().available) {
            try {
                for (dir in CANONICAL_SHELL_DIRS) {
                    shell.exec(
                        "if [ -d $dir ]; then am broadcast -a android.intent.action.MEDIA_SCANNER_SCAN_FILE -d file://$dir; fi",
                        2_000L,
                    )
                }
            } catch (_: Throwable) {
            }
        }

        // 5. Post-delete fail-closed verification across shell, File API, and MediaStore.
        val remainingFiles = linkedSetOf<String>()
        if (shell.status().available) {
            val (listOk, postShellFiles) = listStagedFilesViaShell(shell, errors)
            if (listOk) {
                remainingFiles.addAll(postShellFiles)
                deletedPhysicalFiles += (preShellFiles - postShellFiles).size
            }
        }

        for (dir in javaDirs) {
            if (dir.exists() && dir.isDirectory) {
                val leftovers = dir.listFiles { file -> file.isFile && isStagedFilename(file.name) }
                leftovers?.forEach { f ->
                    remainingFiles.add(normalizeStoragePath(f.absolutePath))
                }
            }
        }

        remainingFiles.addAll(
            queryRemainingMediaStoreEntries(
                context,
                MediaStore.Video.Media.EXTERNAL_CONTENT_URI,
                "video",
                errors,
            )
        )
        remainingFiles.addAll(
            queryRemainingMediaStoreEntries(
                context,
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                "image",
                errors,
            )
        )

        return buildCleanupResult(
            deletedVideos = deletedVideos,
            deletedImages = deletedImages,
            deletedPhysicalFiles = deletedPhysicalFiles,
            remainingFiles = remainingFiles.toList().sorted(),
            shellAvailable = shellAvailable,
            shellError = shellError,
            errors = errors.distinct(),
        )
    }

    fun scanMedia(context: Context, path: String, timeoutMs: Long = 5000L): JSONObject {
        val latch = CountDownLatch(1)
        var scannedUri: Uri? = null
        var finalPath: String = path

        val mimeType = when (path.substringAfterLast('.', "").lowercase()) {
            "mp4" -> "video/mp4"
            "mov" -> "video/quicktime"
            "mkv" -> "video/x-matroska"
            "jpg", "jpeg" -> "image/jpeg"
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> null
        }
        val mimeTypes = if (mimeType != null) arrayOf(mimeType) else arrayOf("video/mp4", "image/jpeg", "image/png")

        try {
            MediaScannerConnection.scanFile(
                context,
                arrayOf(path),
                mimeTypes,
            ) { p, uri ->
                Log.i(TAG, "Media scanned: $p -> URI: $uri")
                if (p != null) finalPath = p
                scannedUri = uri
                latch.countDown()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "MediaScannerConnection.scanFile failed: ${t.message}", t)
            latch.countDown()
        }

        val completed = latch.await(timeoutMs, TimeUnit.MILLISECONDS)
        val uriStr = scannedUri?.toString() ?: ""
        val ok = completed && uriStr.isNotEmpty()

        return JSONObject().apply {
            put("ok", ok)
            put(
                "result",
                JSONObject().apply {
                    put("ok", ok)
                    put("path", finalPath)
                    put("uri", uriStr)
                    if (!ok) {
                        put("reason", if (!completed) "scan_timeout" else "empty_uri")
                    }
                },
            )
            if (!ok) {
                put("error", if (!completed) "scanMedia timed out after ${timeoutMs}ms" else "scanMedia returned empty URI")
            }
        }
    }
}
