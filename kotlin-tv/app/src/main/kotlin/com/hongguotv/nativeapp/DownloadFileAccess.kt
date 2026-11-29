// SPDX-License-Identifier: GPL-3.0-only
package com.hongguotv.nativeapp

import android.content.Context
import android.net.Uri
import androidx.documentfile.provider.DocumentFile
import org.json.JSONObject
import java.io.File
import java.io.IOException

/** Keep Chinese letters and numbers in exported folder and file names. */
internal fun safeDramaFolderName(title: String): String =
    title.replace(Regex("[^\\p{L}\\p{N}._ -]"), "_")
        .trim().take(48).ifBlank { "短劇" }

/** A merge input retains both the private, resumable copy and its SAF export fallback. */
internal fun encodeDownloadMergeInput(task: TvDownloadTask): String =
    JSONObject()
        .put("path", task.filePath)
        .put("uri", task.exportedUri)
        .put("title", task.seriesTitle)
        .put("episode", task.episodeNumber)
        .toString()

internal data class ResolvedMergeInput(
    val uri: Uri,
    val sizeBytes: Long,
    val displayName: String,
)

/**
 * Prefer the private, resumable MP4; fall back to the persisted SAF content URI when that
 * working copy has been removed or is no longer readable. Arbitrary external file paths are
 * never accepted by the background service.
 */
internal fun resolveDownloadMergeInput(context: Context, raw: String): ResolvedMergeInput {
    val descriptor = runCatching { JSONObject(raw) }.getOrNull()
    val privatePath = descriptor?.optString("path").orEmpty().ifBlank { raw }
    val exported = descriptor?.optString("uri").orEmpty()
    val title = descriptor?.optString("title").orEmpty()
    val episode = descriptor?.optInt("episode", 0) ?: 0
    val appRoot = context.filesDir.canonicalFile.path + File.separator

    if (privatePath.isNotBlank() && !privatePath.startsWith("content:")) {
        val file = runCatching { File(privatePath).canonicalFile }.getOrNull()
        if (file != null && file.path.startsWith(appRoot) && file.isFile && file.canRead()) {
            return ResolvedMergeInput(Uri.fromFile(file), file.length(), file.name)
        }
    }

    if (exported.isNotBlank()) {
        val uri = runCatching { Uri.parse(exported) }.getOrNull()
        if (uri != null && uri.scheme == "content") {
            val document = runCatching { DocumentFile.fromSingleUri(context, uri) }.getOrNull()
            if (document?.isFile == true && document.canRead()) {
                val opened = runCatching {
                    context.contentResolver.openFileDescriptor(uri, "r")?.use { true } ?: false
                }.getOrDefault(false)
                if (opened) {
                    return ResolvedMergeInput(
                        uri,
                        document.length().coerceAtLeast(0L),
                        document.name ?: "${safeDramaFolderName(title)}_第${episode}集.mp4",
                    )
                }
            }
        }
    }

    val episodeLabel = episode.takeIf { it > 0 }?.let { "第 ${it} 集" } ?: "已下載影片"
    throw IOException("$episodeLabel 找不到可讀取的 MP4；內部副本與所選資料夾副本都不可讀")
}

internal object DownloadExportFolders {
    private const val PREFS = "tv-download-export-folders"
    private const val KEY = "created-folder-names"

    private fun preferences(context: Context) =
        context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    @Synchronized
    fun remember(context: Context, folderName: String) {
        val names = preferences(context).getStringSet(KEY, emptySet()).orEmpty().toMutableSet()
        names += folderName
        preferences(context).edit().putStringSet(KEY, names).apply()
    }

    @Synchronized
    private fun forget(context: Context, folderName: String) {
        val names = preferences(context).getStringSet(KEY, emptySet()).orEmpty().toMutableSet()
        names -= folderName
        preferences(context).edit().putStringSet(KEY, names).apply()
    }

    fun deleteExportedFile(
        context: Context,
        treeUriText: String,
        exportedUriText: String,
        seriesTitle: String,
    ) {
        if (treeUriText.isBlank()) return
        val root = runCatching { DocumentFile.fromTreeUri(context, Uri.parse(treeUriText)) }.getOrNull()
            ?: return
        val fileUri = runCatching { Uri.parse(exportedUriText) }.getOrNull()
        val folders = root.listFiles().filter { it.isDirectory }
        val owningFolder = folders.firstOrNull { folder ->
            folder.listFiles().any { child ->
                fileUri != null && child.uri.toString() == fileUri.toString()
            }
        }
        if (fileUri != null) {
            runCatching { DocumentFile.fromSingleUri(context, fileUri)?.delete() }
        }
        val namedFolder = root.findFile(safeDramaFolderName(seriesTitle))
        listOfNotNull(owningFolder, namedFolder).distinctBy { it.uri.toString() }.forEach { folder ->
            if (folder.isDirectory && folder.listFiles().isEmpty()) {
                val name = folder.name.orEmpty()
                if (folder.delete()) forget(context, name)
            }
        }
    }

    /** Remove only empty folders that this app previously created in the selected SAF tree. */
    @Synchronized
    fun pruneEmpty(context: Context, treeUriText: String) {
        if (treeUriText.isBlank()) return
        val root = runCatching { DocumentFile.fromTreeUri(context, Uri.parse(treeUriText)) }.getOrNull()
            ?: return
        val names = preferences(context).getStringSet(KEY, emptySet()).orEmpty().toMutableSet()
        names.toList().forEach { name ->
            val folder = root.findFile(name)
            if (folder == null || (folder.isDirectory && folder.listFiles().isEmpty())) {
                if (folder == null || folder.delete()) names.remove(name)
            }
        }
        preferences(context).edit().putStringSet(KEY, names).apply()
    }
}
