package io.github.brownkemosabe.dynamoscrobble

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.provider.DocumentsContract
import android.util.Log
import java.io.File
import java.io.FileInputStream
import java.util.Locale

object PowerampPathResolver {
    private const val TAG = "PowerampPathResolver"

    fun readTags(context: Context, rawPath: String): AudioTags? {
        if (rawPath.isBlank()) return null
        val cleaned = rawPath.trim().removePrefix("file://")
        val ext = cleaned.substringAfterLast('.', "").lowercase(Locale.US)

        if (cleaned.startsWith("content://")) {
            return readFromUri(context, Uri.parse(cleaned), ext)
        }

        for (candidate in directFileCandidates(cleaned)) {
            if (candidate.exists() && candidate.canRead()) {
                try {
                    val tags = AudioTagReader.readFromFile(candidate)
                    if (tags != null) return tags
                } catch (e: Exception) {
                    Log.w(TAG, "Direct file read failed for ${candidate.path}: ${e.message}")
                }
            }
        }

        val docIds = safDocumentIdCandidates(cleaned)
        val perms = context.contentResolver.persistedUriPermissions
        for (perm in perms) {
            if (!perm.isReadPermission) continue
            val treeUri = perm.uri
            val treeDocId = runCatching { DocumentsContract.getTreeDocumentId(treeUri) }.getOrNull()
            for (docId in docIds) {
                if (treeDocId != null && !docIdStartsWithTree(docId, treeDocId)) {
                    continue
                }
                val fileUri = runCatching {
                    DocumentsContract.buildDocumentUriUsingTree(treeUri, docId)
                }.getOrNull() ?: continue
                val tags = readFromUri(context, fileUri, ext)
                if (tags != null) return tags
            }
        }

        return null
    }

    private fun readFromUri(context: Context, uri: Uri, ext: String): AudioTags? {
        return try {
            val pfd = context.contentResolver.openFileDescriptor(uri, "r") ?: return null
            // AutoCloseInputStream takes ownership and closes pfd cleanly once without double-close
            ParcelFileDescriptor.AutoCloseInputStream(pfd).use { stream ->
                (stream as? FileInputStream)?.channel?.let { ch ->
                    AudioTagReader.readFromChannel(ch, ext)
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "URI read failed for $uri: ${e.message}")
            null
        }
    }

    internal fun directFileCandidates(rawPath: String): List<File> {
        val trimmed = rawPath.trim().removePrefix("file://")
        val out = mutableListOf<File>()
        if (trimmed.startsWith("/")) {
            out.add(File(trimmed))
        } else {
            val sep = if (trimmed.contains(':') && !trimmed.contains('/')) ':' else '/'
            val idx = trimmed.indexOf(sep)
            if (idx > 0) {
                val vol = trimmed.substring(0, idx)
                val rest = trimmed.substring(idx + 1).trimStart('/')
                if (vol.equals("primary", ignoreCase = true)) {
                    out.add(File("/storage/emulated/0/$rest"))
                    out.add(File("/sdcard/$rest"))
                } else {
                    out.add(File("/storage/$vol/$rest"))
                }
            }
        }
        return out
    }

    internal fun safDocumentIdCandidates(rawPath: String): List<String> {
        val trimmed = rawPath.trim().removePrefix("file://")
        val out = LinkedHashSet<String>()
        when {
            trimmed.startsWith("/storage/emulated/0/") -> {
                out.add("primary:" + trimmed.removePrefix("/storage/emulated/0/"))
            }
            trimmed.startsWith("/sdcard/") -> {
                out.add("primary:" + trimmed.removePrefix("/sdcard/"))
            }
            trimmed.startsWith("/storage/") -> {
                val sub = trimmed.removePrefix("/storage/")
                val slash = sub.indexOf('/')
                if (slash > 0) {
                    out.add(sub.substring(0, slash) + ":" + sub.substring(slash + 1))
                }
            }
            trimmed.contains(':') && !trimmed.startsWith("/") -> {
                out.add(trimmed)
            }
            trimmed.contains('/') && !trimmed.startsWith("/") -> {
                val slash = trimmed.indexOf('/')
                out.add(trimmed.substring(0, slash) + ":" + trimmed.substring(slash + 1))
            }
        }
        return out.toList()
    }

    private fun docIdStartsWithTree(docId: String, treeDocId: String): Boolean {
        if (docId == treeDocId) return true
        if (treeDocId.endsWith(":")) {
            return docId.startsWith(treeDocId)
        }
        return docId.startsWith("$treeDocId/")
    }
}
