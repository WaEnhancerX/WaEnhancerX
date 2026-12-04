package com.waenhancer.utils

import android.content.Context
import android.net.Uri
import android.os.Process
import com.waenhancer.xposed.utils.RootCommandRunner
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InputStream
import java.util.concurrent.TimeUnit
import java.util.zip.ZipEntry
import java.util.zip.ZipInputStream
import java.util.zip.ZipOutputStream

/**
 * Exports and restores the `shared_prefs` of a target WhatsApp-based app with root.
 *
 * Every declared target is a WhatsApp build, so they all keep the same kind of preference files
 * (appearance, chat settings, data-usage / auto-download, notifications, …). This lets a user back
 * up every setting from one install and drop it into another WhatsApp — a second clone, or a fresh
 * reinstall — without redoing all of it by hand.
 *
 * A backup is an ordinary ZIP (extension [ARCHIVE_EXTENSION]) holding a small [MANIFEST_ENTRY] and
 * the portable `.xml` under the source package's `shared_prefs`. The file is named after the source
 * package so a user can tell backups apart at a glance. Privacy choices, account/identity/registration
 * and backup/restore state are deliberately left out (see [isExcludedFile] / [isExcludedKey]) so a
 * restore carries settings without hijacking another install's account or privacy.
 *
 * Why root, and why a stage dir: a target's `shared_prefs` lives under `/data/data/<pkg>` which the
 * manager cannot read directly, and the files are routinely larger than the root command runner's
 * captured-output cap. So root copies the files into an app-owned cache directory (fixing owner and
 * SELinux context so the manager can read them) for export, and copies them back into the target's
 * `shared_prefs` for restore, matching the owner, mode and context of the target's own files.
 */
object TargetPrefsTransfer {

    const val ARCHIVE_EXTENSION = "waexprefs"

    private const val EXPORT_STAGE_DIR = "waex_target_prefs_export"
    private const val IMPORT_STAGE_DIR = "waex_target_prefs_import"
    private const val MANIFEST_ENTRY = "manifest.json"
    private const val PREFS_PREFIX = "shared_prefs/"
    private const val FORMAT_VERSION = 1

    private const val MAX_FILES = 1024
    private const val MAX_FILE_BYTES = 32L * 1024L * 1024L
    private const val MAX_TOTAL_BYTES = 128L * 1024L * 1024L

    private val SAFE_PREF_NAME = Regex("[A-Za-z0-9._-]{1,160}\\.xml")

    // What never travels between installs: privacy choices, account/identity/registration, and
    // backup/restore/migration state. These are either account-specific or would hijack another
    // number's identity/privacy, which defeats "carry my appearance/chat/data-usage settings over".
    //
    // Two layers, because WhatsApp mixes these into files that also hold wanted settings:
    //  1. Whole dedicated files (registration, credentials, keystore, backup, consent, …) are dropped.
    //  2. Matching KEYS are stripped from every kept file (e.g. privacy_* and registration_jid live
    //     inside com.whatsapp_preferences_light.xml alongside appearance and chat settings).
    private val EXCLUDED_FILE_SUBSTRINGS = listOf(
        "backup", "vault", "restore", "migration", "chat_transfer",
        "privacy", "consent", "disclosure", "opt_out",
        "registration", "register", "reg_prefs", "account", "credential",
        "keystore", "wacrypto", "grecaptcha", "linking", "linked", "companion",
        "trusted_device", "username", "multi_account", "workspace_link",
        "canonical_ent", "verifyphone", "auth", "defence",
        "firebase", ".appid", "messaging", "gcm"
    )

    private val EXCLUDED_KEY_SUBSTRINGS = listOf(
        "privacy", "read_receipt",
        "registration", "jid", "self_lid", "phoneid", "credential", "keystore", "username",
        "linked", "companion", "verifyphone", "gcm_token", "push_token",
        "backup", "restore", "migration"
    )
    private val EXCLUDED_KEY_EXACT = setOf("ph", "cc", "me", "lid", "new_jid")

    internal fun isExcludedFile(name: String): Boolean {
        val lower = name.lowercase()
        return EXCLUDED_FILE_SUBSTRINGS.any { lower.contains(it) }
    }

    internal fun isExcludedKey(name: String): Boolean {
        val lower = name.lowercase()
        return lower in EXCLUDED_KEY_EXACT || EXCLUDED_KEY_SUBSTRINGS.any { lower.contains(it) }
    }

    private val json = Json { ignoreUnknownKeys = true; prettyPrint = true }

    /** Metadata stored alongside the preference files so an import can describe its source. */
    @Serializable
    data class Manifest(
        val format: Int,
        val sourcePackage: String,
        val sourceVersionName: String? = null,
        val createdAtEpochMs: Long,
        val files: List<String>
    )

    /** A finished export: the archive on disk, ready to be written to a user-chosen location. */
    data class ExportResult(val archive: File, val packageName: String, val fileCount: Int)

    /** A validated, unpacked backup ready to restore into a chosen target. */
    data class ImportPreview(
        val sourcePackage: String,
        val sourceVersionName: String?,
        val createdAtEpochMs: Long,
        val fileNames: List<String>,
        val stageDir: File
    )

    /** The default file name for a backup of [packageName]. */
    @JvmStatic
    fun suggestedFileName(packageName: String): String = "$packageName.$ARCHIVE_EXTENSION"

    /**
     * Copies every `.xml` under [packageName]'s `shared_prefs` into an app-owned stage with root, then
     * zips them with a [Manifest] into an archive in the cache. Throws [IOException] on any failure
     * so the caller can show the reason.
     */
    @JvmStatic
    fun export(context: Context, packageName: String, sourceVersionName: String?): ExportResult {
        require(DeclaredWhatsAppTargets.contains(packageName)) { "Not a WhatsApp target: $packageName" }
        val stage = File(context.cacheDir, EXPORT_STAGE_DIR)
        stage.deleteRecursively()
        if (!stage.mkdirs()) throw IOException("Could not create a staging folder")

        val sp = "/data/data/$packageName/shared_prefs"
        val stagePath = stage.absolutePath
        val uid = Process.myUid()

        // 1. Confirm root works and find how many prefs the source genuinely has, so an empty result
        //    is reported as "no settings" only when that is actually true — never as a cover for a
        //    staging/permission failure.
        val sourceCount = RootCommandRunner.runInGlobalMountNamespace(
            "ls -1 ${shellQuote(sp)}/*.xml 2>/dev/null | wc -l",
            TimeUnit.SECONDS.toMillis(15)
        )?.trim()?.toIntOrNull()
            ?: run { stage.deleteRecursively(); throw IOException("Could not get root access") }
        if (sourceCount == 0) {
            stage.deleteRecursively()
            throw IOException("This app has no saved settings yet. Open it once, set your preferences, then export.")
        }

        // 2. The stage dir was created by THIS app, so stat reports this app's exact SELinux context
        //    (app_data_file with its own MLS category). Root writes the copies as root with a bare
        //    level that the app cannot read; chowning them to this app and stamping them with the
        //    stage dir's own context makes them identical to the app's own files, hence readable.
        //    This copies a known-correct context verbatim — it does not rely on toybox chcon
        //    --reference (absent) or on restorecon re-deriving the category from the path (which is
        //    device-dependent and silently yields an uncategorized, unreadable label on some ROMs).
        val stageCtx = RootCommandRunner.runInGlobalMountNamespace("stat -c %C ${shellQuote(stagePath)}", TimeUnit.SECONDS.toMillis(10))
            ?.trim()?.takeIf { it.startsWith("u:") && it.contains("app_data_file") }
            ?: run { stage.deleteRecursively(); throw IOException("Could not read this app's storage context") }

        val script = buildString {
            append("cp -f ${shellQuote(sp)}/*.xml ${shellQuote(stagePath)}/ 2>/dev/null; ")
            append("chown $uid:$uid ${shellQuote(stagePath)}/*.xml 2>/dev/null; ")
            append("chmod 600 ${shellQuote(stagePath)}/*.xml 2>/dev/null; ")
            append("chcon ${shellQuote(stageCtx)} ${shellQuote(stagePath)}/*.xml 2>/dev/null; ")
            append("echo WAEX_EXPORT_DONE")
        }
        val out = RootCommandRunner.runInGlobalMountNamespace(script, TimeUnit.SECONDS.toMillis(60))
        if (out?.contains("WAEX_EXPORT_DONE") != true) {
            stage.deleteRecursively()
            throw IOException("Could not read this app's settings (root required)")
        }

        val staged = (stage.listFiles { file -> file.isFile && SAFE_PREF_NAME.matches(file.name) } ?: emptyArray())
        if (staged.isEmpty()) {
            stage.deleteRecursively()
            // Root saw sourceCount>0 but the app cannot: the copies could not be made readable here.
            throw IOException("Could not stage this app's settings ($sourceCount found but unreadable). Please report this device.")
        }
        // Drop whole account/backup/privacy files, then strip privacy/account/backup keys out of the
        // rest, so only portable settings (appearance, chats, data usage, auto-download, …) remain.
        val prefFiles = staged.filterNot { isExcludedFile(it.name) }
            .onEach { stripExcludedKeys(it) }
            .sortedBy { it.name }
        if (prefFiles.isEmpty()) {
            stage.deleteRecursively()
            throw IOException("This app has no portable settings to export.")
        }

        val manifest = Manifest(
            format = FORMAT_VERSION,
            sourcePackage = packageName,
            sourceVersionName = sourceVersionName,
            createdAtEpochMs = System.currentTimeMillis(),
            files = prefFiles.map { it.name }
        )
        val archive = File(context.cacheDir, suggestedFileName(packageName))
        archive.delete()
        try {
            ZipOutputStream(archive.outputStream().buffered()).use { zip ->
                zip.putNextEntry(ZipEntry(MANIFEST_ENTRY))
                zip.write(json.encodeToString(Manifest.serializer(), manifest).toByteArray(Charsets.UTF_8))
                zip.closeEntry()
                prefFiles.forEach { file ->
                    zip.putNextEntry(ZipEntry("$PREFS_PREFIX${file.name}"))
                    file.inputStream().buffered().use { it.copyTo(zip) }
                    zip.closeEntry()
                }
            }
        } catch (error: Exception) {
            archive.delete()
            throw IOException("Could not build the backup file", error)
        } finally {
            stage.deleteRecursively()
        }
        return ExportResult(archive, packageName, prefFiles.size)
    }

    /** Copies the finished [archive] to the user-chosen [destination] document. */
    @JvmStatic
    fun writeTo(context: Context, archive: File, destination: Uri) {
        val output = context.contentResolver.openOutputStream(destination)
            ?: throw IOException("Could not open the chosen location for writing")
        output.use { sink -> archive.inputStream().buffered().use { it.copyTo(sink) } }
    }

    /**
     * Copies a picked backup [uri] into the cache, validates its manifest and unpacks its preference
     * files (zip-slip safe, flat names only) into an app-owned import stage. Throws [IOException] if
     * it is not a valid WAEX preferences backup.
     */
    @JvmStatic
    fun stageImport(context: Context, uri: Uri): ImportPreview {
        val stage = File(context.cacheDir, IMPORT_STAGE_DIR)
        stage.deleteRecursively()
        if (!stage.mkdirs()) throw IOException("Could not create a staging folder")

        var manifest: Manifest? = null
        val extracted = mutableListOf<String>()
        var total = 0L
        try {
            val input = context.contentResolver.openInputStream(uri)
                ?: throw IOException("Could not open the selected file")
            ZipInputStream(input.buffered()).use { zip ->
                while (true) {
                    val entry = zip.nextEntry ?: break
                    if (entry.isDirectory) { zip.closeEntry(); continue }
                    when {
                        entry.name == MANIFEST_ENTRY -> {
                            val text = zip.readBoundedBytes(MAX_FILE_BYTES).toString(Charsets.UTF_8)
                            manifest = runCatching { json.decodeFromString(Manifest.serializer(), text) }
                                .getOrElse { throw IOException("The backup's manifest is damaged") }
                        }
                        entry.name.startsWith(PREFS_PREFIX) -> {
                            val name = entry.name.substringAfter(PREFS_PREFIX)
                            // Reject path traversal and nested paths: only flat, safe .xml names.
                            if (name.contains('/') || name.contains('\\') || !SAFE_PREF_NAME.matches(name)) {
                                throw IOException("The backup contains an unexpected file: ${entry.name}")
                            }
                            if (extracted.size >= MAX_FILES) throw IOException("The backup has too many files")
                            val bytes = zip.readBoundedBytes(MAX_FILE_BYTES)
                            total += bytes.size
                            if (total > MAX_TOTAL_BYTES) throw IOException("The backup is too large")
                            File(stage, name).writeBytes(bytes)
                            extracted += name
                        }
                    }
                    zip.closeEntry()
                }
            }
        } catch (error: Exception) {
            stage.deleteRecursively()
            throw if (error is IOException) error else IOException("This is not a valid WAEX settings backup", error)
        }

        val resolved = manifest
        if (resolved == null || resolved.format > FORMAT_VERSION || extracted.isEmpty()) {
            stage.deleteRecursively()
            throw IOException("This is not a valid WAEX settings backup")
        }
        return ImportPreview(
            sourcePackage = resolved.sourcePackage,
            sourceVersionName = resolved.sourceVersionName,
            createdAtEpochMs = resolved.createdAtEpochMs,
            fileNames = extracted.sorted(),
            stageDir = stage
        )
    }

    /**
     * Force-stops [targetPackage] and copies the staged preference files into its `shared_prefs`
     * with root, matching the owner, mode and SELinux context of the target's own files. Returns
     * null on success, otherwise a short failure message.
     */
    @JvmStatic
    fun restore(context: Context, stageDir: File, targetPackage: String): String? {
        if (!DeclaredWhatsAppTargets.contains(targetPackage)) return "Not a WhatsApp target"
        // Exports are already filtered, but never restore an account/backup/privacy file even if an
        // older or hand-made archive contains one.
        val files = (stageDir.listFiles { file -> file.isFile && SAFE_PREF_NAME.matches(file.name) } ?: emptyArray())
            .filterNot { isExcludedFile(it.name) }
            .sortedBy { it.name }
        if (files.isEmpty()) return "No preferences to restore"

        val dataDir = "/data/data/$targetPackage"
        val sharedPrefs = "$dataDir/shared_prefs"

        val owner = RootCommandRunner.runInGlobalMountNamespace("stat -c %u:%g ${shellQuote(dataDir)}", TimeUnit.SECONDS.toMillis(10))
            ?.trim()
            ?.takeIf { Regex("\\d+:\\d+").matches(it) }
            ?: return "Could not get root access, or $targetPackage is not installed"

        // The target's own data dir carries the exact SELinux context (app_data_file + the target's
        // MLS category) its prefs must have. Stamp that verbatim onto each restored file so it matches
        // the target's own files and the target can read it; fall back to restorecon if the context
        // could not be read. Each file is copied as root, then chowned to the target and relabelled.
        val targetCtx = RootCommandRunner.runInGlobalMountNamespace("stat -c %C ${shellQuote(dataDir)}", TimeUnit.SECONDS.toMillis(10))
            ?.trim()?.takeIf { it.startsWith("u:") && it.contains("app_data_file") }
        fun relabel(path: String): String =
            if (targetCtx != null) "chcon ${shellQuote(targetCtx)} $path 2>/dev/null; "
            else "restorecon $path 2>/dev/null; "

        val script = buildString {
            append("am force-stop ${shellQuote(targetPackage)} 2>/dev/null; ")
            append("mkdir -p ${shellQuote(sharedPrefs)} 2>/dev/null; ")
            // A dir freshly created by root is root-owned with the wrong context; make it look like
            // the app's own shared_prefs so the target can read it. A no-op when it already existed.
            append("chown $owner ${shellQuote(sharedPrefs)} 2>/dev/null; ")
            append("chmod 771 ${shellQuote(sharedPrefs)} 2>/dev/null; ")
            append(relabel(shellQuote(sharedPrefs)))
            files.forEach { file ->
                val dst = shellQuote("$sharedPrefs/${file.name}")
                append("cp -f ${shellQuote(file.absolutePath)} $dst 2>/dev/null && ")
                append("chown $owner $dst 2>/dev/null; ")
                append("chmod 660 $dst 2>/dev/null; ")
                append(relabel(dst))
            }
            append("echo WAEX_RESTORE_DONE")
        }
        val out = RootCommandRunner.runInGlobalMountNamespace(script, TimeUnit.SECONDS.toMillis(90))
        return when {
            out == null || !out.contains("WAEX_RESTORE_DONE") -> "Restore failed (root required)"
            else -> null
        }
    }

    /** Deletes everything staged by [export] and [stageImport]. */
    @JvmStatic
    fun cleanup(context: Context) {
        File(context.cacheDir, EXPORT_STAGE_DIR).deleteRecursively()
        File(context.cacheDir, IMPORT_STAGE_DIR).deleteRecursively()
        context.cacheDir.listFiles { file -> file.isFile && file.name.endsWith(".$ARCHIVE_EXTENSION") }
            ?.forEach { it.delete() }
    }

    private fun InputStream.readBoundedBytes(limit: Long): ByteArray {
        val buffer = ByteArrayOutputStream()
        val chunk = ByteArray(64 * 1024)
        var total = 0L
        while (true) {
            val read = read(chunk)
            if (read < 0) break
            total += read
            if (total > limit) throw IOException("A file in the backup is too large")
            buffer.write(chunk, 0, read)
        }
        return buffer.toByteArray()
    }

    // Opening tag of a SharedPreferences entry: <int ...>, <string ...>, <set ...>, <boolean .../> …
    private val ENTRY_TAG = Regex("<([A-Za-z][A-Za-z0-9-]*)\\b([^>]*)>")
    private val NAME_ATTR = Regex("\\bname=\"([^\"]*)\"")

    /**
     * Rewrites a SharedPreferences XML in place, removing every `<map>` entry whose `name` matches
     * [isExcludedKey] so privacy/account/backup keys that share a file with portable settings do not
     * travel. Works on the raw text and removes only the matched elements — every other byte is kept
     * verbatim. This matters: parsing into a DOM and re-serializing rewrites emoji/astral characters
     * as surrogate numeric references, which is invalid XML that WhatsApp's parser would reject. A
     * failure leaves the file untouched (best effort); file-level exclusion is the primary guard.
     */
    private fun stripExcludedKeys(file: File) {
        try {
            val xml = file.readText(Charsets.UTF_8)
            val out = StringBuilder(xml.length)
            var pos = 0
            while (true) {
                val match = ENTRY_TAG.find(xml, pos) ?: break
                val tag = match.groupValues[1]
                val attrs = match.groupValues[2]
                val name = NAME_ATTR.find(attrs)?.groupValues?.get(1)
                if (name == null || !isExcludedKey(name)) {
                    out.append(xml, pos, match.range.last + 1)
                    pos = match.range.last + 1
                    continue
                }
                // Excluded: keep the text before the tag, drop the whole element (self-closing, or up
                // to its matching close tag), then swallow trailing indentation/newline on that line.
                out.append(xml, pos, match.range.first)
                pos = if (attrs.trimEnd().endsWith("/")) {
                    match.range.last + 1
                } else {
                    val close = xml.indexOf("</$tag>", match.range.last + 1)
                    if (close < 0) match.range.last + 1 else close + tag.length + 3
                }
                while (pos < xml.length && (xml[pos] == ' ' || xml[pos] == '\t')) pos++
                if (pos < xml.length && xml[pos] == '\n') pos++
            }
            out.append(xml, pos, xml.length)
            val result = out.toString()
            if (result != xml) file.writeText(result, Charsets.UTF_8)
        } catch (_: Exception) {
            // Leave the file as copied; its portable keys are still worth exporting.
        }
    }

    private fun shellQuote(value: String): String = "'" + value.replace("'", "'\"'\"'") + "'"
}
