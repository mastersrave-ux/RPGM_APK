package com.ujang.rpgmkotlin

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile

/**
 * SAF access layer for the selected RPG Maker project.
 *
 * It intentionally receives applicationContext and a URI provider, never an Activity,
 * so it can later be reused by a service-owned translation worker.
 */
internal class ProjectStorage(
    context: Context,
    private val rootUri: () -> Uri?,
    private val logger: (String) -> Unit
) {
    private val appContext = context.applicationContext
    private val resolver = appContext.contentResolver
    private val maxTextBytes = 32 * 1024 * 1024

    fun root(): DocumentFile? {
        val uri = rootUri() ?: return null
        return DocumentFile.fromTreeUri(appContext, uri)
    }

    fun findFile(name: String): DocumentFile? = root()?.findFile(name)

    fun findOrCreateFolder(name: String): DocumentFile? {
        val projectRoot = root() ?: return null
        return projectRoot.findFile(name) ?: projectRoot.createDirectory(name)
    }

    fun readTextFile(name: String): String? {
        val file = findFile(name) ?: return null
        if (file.length() > maxTextBytes.toLong()) {
            logger("[FILE] $name terlalu besar untuk dibaca (maksimal 32 MB).")
            return null
        }
        return try {
            val bytes = readLimited(file) ?: run {
                logger("[FILE] $name tidak terbaca atau melebihi batas 32 MB.")
                return null
            }
            String(bytes, Charsets.UTF_8)
        } catch (e: Exception) {
            logger("[FILE] Gagal membaca $name: ${e.message}")
            null
        }
    }

    fun writeTextFile(folder: DocumentFile?, name: String, content: String): Boolean {
        if (folder == null) return false
        return try {
            val file = folder.findFile(name) ?: folder.createFile("text/plain", name) ?: return false
            val bytes = content.toByteArray(Charsets.UTF_8)
            val written = resolver.openOutputStream(file.uri, "wt")?.use { out ->
                out.write(bytes)
                out.flush()
                true
            } ?: false
            if (!written) return false
            val verified = readLimited(file)
            verified != null && verified.contentEquals(bytes)
        } catch (e: Exception) {
            logger("[FILE] Gagal menulis/verifikasi $name: ${e.message}")
            false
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
