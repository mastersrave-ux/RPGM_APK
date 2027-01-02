package com.ujang.rpgmkotlin

import android.content.Context
import androidx.documentfile.provider.DocumentFile

/**
 * SAF access layer for the selected RPG Maker project.
 *
 * It intentionally receives applicationContext and a URI provider, never an Activity,
 * so it can later be reused by a service-owned translation worker.
 */
internal class ProjectStorage(
    context: Context,
) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val maxTextBytes = 32 * 1024 * 1024

    fun root(): DocumentFile? {
        val saved = appContext.getSharedPreferences("project_folder", Context.MODE_PRIVATE)
            .getString("tree_uri", null) ?: return null
        val uri = runCatching { android.net.Uri.parse(saved) }.getOrNull() ?: return null
        return DocumentFile.fromTreeUri(appContext, uri)
    }

    fun findFile(name: String): DocumentFile? = root()?.findFile(name)

    /** Resolve RPG Maker folders in both project-root and www layouts. */
    fun gameFolder(name: String): DocumentFile? {
        val projectRoot = root() ?: return null
        return projectRoot.findFile("www")?.findFile(name) ?: projectRoot.findFile(name)
    }

    /** Read a SAF document with the same 32 MB safety limit used by project files. */
    fun readText(file: DocumentFile): String? {
        if (file.length() > maxTextBytes.toLong()) {
            diagnostic("[FILE] ${file.name} terlalu besar untuk dibaca (maksimal 32 MB).")
            return null
        }
        return try {
            val bytes = readLimited(file) ?: run {
                diagnostic("[FILE] ${file.name} tidak terbaca atau melebihi batas 32 MB.")
                return null
            }
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            diagnostic("[FILE] Gagal membaca ${file.name}: ${e.message}")
            null
        }
    }

    fun findOrCreateFolder(name: String): DocumentFile? {
        val projectRoot = root() ?: return null
        return projectRoot.findFile(name) ?: projectRoot.createDirectory(name)
    }

    fun readTextFile(name: String): String? {
        val file = findFile(name) ?: return null
        if (file.length() > maxTextBytes.toLong()) {
            diagnostic("[FILE] $name terlalu besar untuk dibaca (maksimal 32 MB).")
            return null
        }
        return try {
            val bytes = readLimited(file) ?: run {
                diagnostic("[FILE] $name tidak terbaca atau melebihi batas 32 MB.")
                return null
            }
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            diagnostic("[FILE] Gagal membaca $name: ${e.message}")
            null
        }
    }

    /** Append a diagnostic line without replacing earlier project logs. */
    fun appendTextFile(folder: DocumentFile?, name: String, content: String): Boolean {
        if (folder == null) return false
        return try {
            val file = folder.findFile(name) ?: folder.createFile("text/plain", name) ?: return false
            val bytes = content.toByteArray(Charsets.UTF_8)
            if (file.length() + bytes.size > maxTextBytes) {
                diagnostic("[LOG] $name mencapai batas 32 MB; baris baru hanya disimpan di log internal.")
                return false
            }
            resolver.openOutputStream(file.uri, "wa")?.use { out ->
                out.write(bytes)
                out.flush()
            } ?: return false
            true
        } catch (e: Exception) {
            diagnostic("[LOG] Gagal menambahkan ke $name: ${e.message}")
            false
        }
    }

    fun writeTextFile(folder: DocumentFile?, name: String, content: String): Boolean {
        if (folder == null) return false
        return try {
            // Gunakan staging + read-back + backup agar kegagalan tulis tidak
            // mengosongkan cache/progres yang sebelumnya masih valid.
            writeVerifiedReplace(folder, name, content.toByteArray(Charsets.UTF_8))
            true
        } catch (e: Exception) {
            diagnostic("[FILE] Gagal menulis/verifikasi $name: ${e.message}")
            false
        }
    }


    /**
     * Recover the newest SAF backup when a previous process died after moving
     * the original file aside but before installing the staged replacement.
     * A failed recovery is surfaced instead of silently starting from an empty file.
     */
    fun recoverBackup(folder: DocumentFile, name: String) {
        if (folder.findFile(name) != null) return
        val backups = folder.listFiles()
            .filter { it.name?.startsWith("$name.bak_") == true }
            .sortedByDescending { it.name.orEmpty() }
        if (backups.isEmpty()) return

        var lastFailure: String? = null
        for (backup in backups) {
            val backupName = backup.name ?: continue
            // Validasi isi sebelum rename agar backup rusak tidak berubah nama
            // menjadi file aktif dan menutupi kesempatan mencoba backup yang lebih lama.
            val backupBytes = try {
                readLimited(backup)
            } catch (e: Exception) {
                null
            }
            if (backupBytes == null) {
                lastFailure = "Backup $backupName tidak dapat dibaca atau melebihi batas 32 MB."
                diagnostic("[RECOVERY] $lastFailure Mencoba backup yang lebih lama.")
                continue
            }
            if (!backup.renameTo(name)) {
                lastFailure = "Backup $backupName gagal dipulihkan (rename ditolak provider SAF)."
                diagnostic("[RECOVERY] $lastFailure Mencoba backup yang lebih lama.")
                continue
            }
            val restored = folder.findFile(name)
            val restoredBytes = try {
                restored?.let { readLimited(it) }
            } catch (e: Exception) {
                null
            }
            if (restoredBytes != null && restoredBytes.contentEquals(backupBytes)) {
                diagnostic("[RECOVERY] Backup $backupName dipulihkan menjadi $name.")
                return
            }
            // Jika verifikasi pasca-rename gagal, pertahankan file itu sebagai backup
            // dan jangan menganggap target valid. Coba backup lebih lama jika ada.
            restored?.renameTo(backupName)
            lastFailure = "Verifikasi pemulihan backup $backupName gagal."
            diagnostic("[RECOVERY] $lastFailure Mencoba backup yang lebih lama.")
        }
        throw IllegalStateException(
            "Tidak ada backup valid untuk $name. $lastFailure File asli tidak akan dibuat ulang atau ditimpa."
        )
    }

    /**
     * Replace a JSON/output file with a verified staged copy. Keeps the previous
     * file as a backup until the new bytes have been read back successfully.
     */
    fun writeVerifiedReplace(folder: DocumentFile, name: String, bytes: ByteArray) {
        if (bytes.size > maxTextBytes) {
            throw IllegalStateException("Hasil $name melebihi batas aman 32 MB; file lama tidak diubah.")
        }
        recoverBackup(folder, name)
        val existing = folder.findFile(name)
        val suffix = System.currentTimeMillis().toString() + "_" + (0..9999).random().toString()
        val tempName = "$name.tmp_$suffix"
        val backupName = "$name.bak_$suffix"
        val temp = folder.createFile("application/octet-stream", tempName)
            ?: throw IllegalStateException("Tidak dapat membuat file sementara untuk $name.")
        var backup: DocumentFile? = null
        try {
            resolver.openOutputStream(temp.uri, "wt")?.use { it.write(bytes) }
                ?: throw IllegalStateException("Tidak dapat menulis file sementara $name.")
            val stagedFile = folder.findFile(tempName)
                ?: throw IllegalStateException("File sementara $name tidak ditemukan untuk verifikasi.")
            val staged = readLimited(stagedFile)
            if (staged == null || !staged.contentEquals(bytes)) {
                throw IllegalStateException("Verifikasi file sementara gagal: $name.")
            }
            if (existing != null) {
                if (!existing.renameTo(backupName)) {
                    throw IllegalStateException("Tidak dapat mengamankan file lama $name; file lama tetap dipertahankan.")
                }
                // Simpan referensi DocumentFile sebelum mencari ulang berdasarkan nama.
                // Jika provider SAF gagal mengindeks ulang nama backup, referensi ini
                // tetap dapat dipakai untuk mencoba memulihkan file lama.
                backup = existing
                if (folder.findFile(backupName) == null) {
                    throw IllegalStateException("File lama $name sudah diamankan tetapi backup tidak ditemukan; pemulihan akan dicoba.")
                }
            }
            if (!temp.renameTo(name)) {
                // Jangan memulihkan backup di sini. Blok catch di bawah adalah
                // satu-satunya tempat pemulihan agar file lama tidak dipindah
                // dua kali atau terhapus oleh percobaan pemulihan berulang.
                throw IllegalStateException("Tidak dapat memasang file baru $name.")
            }
            val installed = folder.findFile(name)
                ?: throw IllegalStateException("File hasil tidak ditemukan setelah pemasangan: $name.")
            val verified = readLimited(installed)
            if (verified == null || !verified.contentEquals(bytes)) {
                // Biarkan catch melakukan pembersihan dan pemulihan secara
                // terpusat, lalu memverifikasi isi backup setelah dipasang.
                throw IllegalStateException("Verifikasi hasil gagal: $name; pemulihan backup akan dicoba.")
            }
            backup?.delete()
        } catch (e: Exception) {
            // Do not assume that a provider's rename/delete succeeded. If the
            // active file is absent or does not match the staged bytes, restore
            // the retained original backup and verify the restored content.
            if (backup != null) {
                val active = folder.findFile(name)
                val activeBytes = try {
                    active?.let { readLimited(it) }
                } catch (_: Exception) {
                    null
                }
                if (activeBytes == null || !activeBytes.contentEquals(bytes)) {
                    if (active != null && !active.delete()) {
                        throw IllegalStateException(
                            "Pemasangan $name gagal dan file hasil yang rusak tidak dapat dibersihkan. " +
                                "Backup asli tetap dipertahankan sebagai $backupName.",
                            e
                        )
                    }
                    val backupBytes = try {
                        readLimited(backup)
                    } catch (_: Exception) {
                        null
                    }
                    if (backupBytes == null || !backup.renameTo(name)) {
                        throw IllegalStateException(
                            "Pemasangan $name gagal dan backup asli tidak berhasil dipulihkan. " +
                                "Backup tetap dipertahankan sebagai $backupName.",
                            e
                        )
                    }
                    val restored = folder.findFile(name)
                    val restoredBytes = try {
                        restored?.let { readLimited(it) }
                    } catch (_: Exception) {
                        null
                    }
                    if (restoredBytes == null || !restoredBytes.contentEquals(backupBytes)) {
                        throw IllegalStateException(
                            "Pemulihan $name tidak lolos verifikasi. Periksa backup $backupName.",
                            e
                        )
                    }
                    diagnostic("[RECOVERY] $name dipulihkan dan diverifikasi setelah kegagalan pemasangan.")
                }
            }
            throw e
        } finally {
            folder.findFile(tempName)?.delete()
        }
    }

    /**
     * Persist the checkpoint index using the same staged-write, read-back,
     * and backup recovery path as JSON/cache files. Never truncate the only
     * valid checkpoint index before the replacement has been verified.
     */
    fun writeCheckpointIndex(folder: DocumentFile, name: String, value: String): Boolean {
        return try {
            writeVerifiedReplace(folder, name, value.toByteArray(Charsets.UTF_8))
            true
        } catch (e: Exception) {
            diagnostic("[CHECKPOINT] Gagal menyimpan $name secara aman: ${e.message}")
            false
        }
    }

    private fun diagnostic(message: String) {
        runCatching {
            synchronized(ProjectStorage::class.java) {
                val file = java.io.File(appContext.filesDir, "RPGM_diagnostic_log.txt")
                java.io.FileOutputStream(file, true).use {
                    it.write((System.currentTimeMillis().toString() + " | " + message + "\n").toByteArray(Charsets.UTF_8))
                    it.flush()
                }
            }
        }
    }

    private fun readLimited(file: DocumentFile): ByteArray? {
        if (file.length() > maxTextBytes.toLong()) return null
        val input = resolver.openInputStream(file.uri) ?: return null
        val output = java.io.ByteArrayOutputStream()
        input.use { stream ->
            val buffer = ByteArray(8192)
            var total = 0
            while (true) {
                val count = stream.read(buffer)
                if (count < 0) break
                total += count
                if (total > maxTextBytes) return null
                output.write(buffer, 0, count)
            }
        }
        return output.toByteArray()
    }
}
